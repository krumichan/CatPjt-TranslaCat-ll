package jp.co.translacat.languagelearning.features.speaking.execution

import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingEligibility
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingMetricState
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingPolicy
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingPracticeMode
import jp.co.translacat.languagelearning.shared.ai.*
import jp.co.translacat.languagelearning.shared.schema.PydanticSchemaFailure
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

internal class SpeakingEvaluationExecution(
    model: ModelExecutionPort,
    clock: Clock = Clock.systemUTC(),
    nanoTime: () -> Long = System::nanoTime,
    sessionOwnerCheck: suspend (String) -> Boolean = { true },
) {
    private val execution = SpeakingResultModelExecution("evaluation", model, clock, nanoTime, sessionOwnerCheck)
    suspend fun evaluate(request: JsonObject, deadlineUtc: Instant? = null): JsonObject =
        execution.execute(request, deadlineUtc)
}

internal class SpeakingCoachingExecution(
    model: ModelExecutionPort,
    clock: Clock = Clock.systemUTC(),
    nanoTime: () -> Long = System::nanoTime,
    sessionOwnerCheck: suspend (String) -> Boolean = { true },
) {
    private val execution = SpeakingResultModelExecution("coaching", model, clock, nanoTime, sessionOwnerCheck)
    suspend fun coach(request: JsonObject, deadlineUtc: Instant? = null): JsonObject =
        execution.execute(request, deadlineUtc)
}

private class SpeakingResultModelExecution(
    private val kind: String,
    private val model: ModelExecutionPort,
    private val clock: Clock,
    private val nanoTime: () -> Long,
    sessionOwnerCheck: suspend (String) -> Boolean,
) {
    private val cache = SpeakingExecutionCache(nanoTime, sessionOwnerCheck = sessionOwnerCheck)
    private val responseJson = Json { encodeDefaults = true }
    private val task = if (kind == "evaluation") "LANGUAGE_LEARNING_SPEAKING_EVALUATION"
    else "LANGUAGE_LEARNING_SPEAKING_SESSION_COACHING"
    private val promptVersion = if (kind == "evaluation") SpeakingPolicy.EVALUATION_PROMPT_VERSION
    else "speaking-session-coaching-prompt-v1"
    private val version = if (kind == "evaluation") SpeakingPolicy.EVALUATION_VERSION
    else "speaking-session-coaching-schema-v1"

    /** 점수 평가 또는 코칭 요청을 검증해 실행한다. 같은 정책과 원본의 성공 결과를 재사용해도 응답의 요청 ID는 현재 요청을 사용한다. */
    suspend fun execute(raw: JsonObject, deadlineUtc: Instant?): JsonObject {
        val request = SpeakingEvaluationContract.request(kind, raw)
        if (kind == "coaching" && request.string("resultPolicyVersion") != "free-session-coaching-v1")
            throw SpeakingStageFailure("INVALID_RESPONSE_SCHEMA", "EVALUATION", false)
        if (kind == "evaluation" && request.integer("manualRetryAttempt") > 1)
            throw SpeakingStageFailure("MANUAL_RETRY_LIMIT_EXCEEDED", "EVALUATION", false)

        // 기존 성공 캐시 키를 보존한다. 실패는 저장하지 않고 재조회 응답의 requestId만 갱신한다.
        val key = if (kind == "evaluation") listOf("sessionId", "evaluationScope", "evaluationPolicyVersion")
        else listOf("sessionId", "resultPolicyVersion", "sourceSnapshotHash")
        val deadline = minOf(deadlineUtc ?: Instant.MAX, clock.instant().plusSeconds(180))
        val (response, _) = cache.execute(key.joinToString(":") { request.string(it) }, request.string("sessionId")) {
            once(request, deadline)
        }
        return JsonObject(response + ("requestId" to request.getValue("requestId")))
    }

    /** 전사 근거를 확인한 뒤 모델을 실행해 평가 또는 코칭 결과를 반환한다. 근거가 부족하면 호출 없이 그 상태를 반환한다. */
    private suspend fun once(request: JsonObject, deadline: Instant): JsonObject {
        val eligibility = if (kind == "evaluation") eligibility(request) else null
        if (eligibility != null && !eligibility.eligibleBeforeAi)
            return evaluationResponse(request, eligibility, null, null)
        if (kind == "coaching" && request.objects("userTurns").none(SpeakingEvaluationContract::usable))
            return coachingResponse(
                request,
                buildJsonObject {
                    put("contentStatus", "NO_USABLE_EVIDENCE")
                    put("limitationReasons", strings(listOf("NO_USABLE_LEARNER_TRANSCRIPT")))
                    put("items", JsonArray(emptyList()))
                },
                null,
            )

        // 사전 판정이 허용한 요청만 기존 MINI/60초/최대3회로 실행한다.
        val started = nanoTime()
        val prompt = SpeakingEvaluationPrompt.build(kind, request)
        val schema = SpeakingEvaluationContract.providerSchema(kind, request)
        val (result, payload) = speakingStageRetry(2, "EVALUATION", deadline, clock) {
            val result = try {
                model.execute(
                    ModelExecutionCommand(
                        traceId = request.string("requestId"),
                        instructions = SpeakingEvaluationContract.instructions(kind),
                        messages = listOf(ModelMessage("user", prompt)), tier = ModelTier.MINI,
                        maxOutputTokens = if (kind == "evaluation") 8192 else 4096,
                        deadlineUtc = minOf(deadline, clock.instant().plusSeconds(60)),
                        responseSchema = schema, schemaName = task, strict = false, taskName = task,
                    ),
                )
            } catch (failure: ModelExecutionFailure) {
                throw speakingProviderFailure(failure, "EVALUATION", "EVALUATION_FAILED")
            }

            // 구조·증거·평가 가능 축 검증의 실패는 원본처럼 재시도 가능한 업무 실패로 보존한다.
            val payload = try {
                SpeakingEvaluationContract.payload(kind, request, result.output)
            } catch (_: PydanticSchemaFailure) {
                throw SpeakingStageFailure("INVALID_RESPONSE_SCHEMA", "EVALUATION", true)
            } catch (_: IllegalArgumentException) {
                throw SpeakingStageFailure("INVALID_RESPONSE_SCHEMA", "EVALUATION", true)
            }
            result to payload
        }

        // 검증 가능한 응답을 얻은 후에만 실제 모델 사용량을 붙여 사전검사 결과에는 호출이 기록되지 않게 한다.
        val usage = buildJsonObject {
            put("latencyMs", ((nanoTime() - started) / 1_000_000).coerceAtLeast(0))
            put("inputTokens", result.inputTokens); put("outputTokens", result.outputTokens)
            put("audioSeconds", 0.0); put("ttsCharacters", 0); put("ttsAudioSeconds", 0.0)
            put("provider", result.provider); put("model", result.model)
            put("promptVersion", promptVersion); put("evaluationVersion", version)
        }
        return if (kind == "evaluation") evaluationResponse(request, checkNotNull(eligibility), payload, usage)
        else coachingResponse(request, payload, usage)
    }

    private fun eligibility(request: JsonObject): SpeakingEligibility {
        val readAloud = SpeakingEvaluationContract.mode(request) == SpeakingPracticeMode.READ_ALOUD
        val problem = request.string("evaluationScope") == "READ_ALOUD_PROBLEM"
        return SpeakingPolicy.eligibility(
            request.objects("userTurns").map(SpeakingEvaluationContract::turn),
            requiredUserTurns = if (problem) 2 else if (readAloud) 10 else 5,
            requiredSpeechSeconds = if (problem || readAloud) 0.0 else 60.0,
        )
    }

    /** 서버 가중치와 신뢰도 기준으로 점수형 응답을 만든다. 점수를 뒷받침할 수 없으면 점수와 프로필 신호를 비운다. */
    private fun evaluationResponse(
        request: JsonObject, eligibility: SpeakingEligibility,
        payload: JsonObject?, stageUsage: JsonObject?,
    ): JsonObject {
        // 전체 confidence와 원본 가중치를 적용하되 점수가 없는 평가를 완료 점수로 표시하지 않는다.
        val confidence = payload?.number("evaluationConfidence")
        val metrics = payload?.let(SpeakingEvaluationContract::metricValues).orEmpty()
        val overall = if (confidence != null && confidence >= .7) SpeakingPolicy.overall(metrics) else null
        val evaluated = overall != null
        val axes = metrics.filter { it.state == SpeakingMetricState.EVALUATED }.map { it.type }
        return buildJsonObject {
            put("requestId", request.getValue("requestId")); put("sessionId", request.getValue("sessionId"))
            put("status", if (evaluated) "EVALUATED" else "INSUFFICIENT_EVIDENCE")
            put("overallScore", overall); put("evaluationConfidence", confidence)
            listOf("metrics", "strengths", "improvements", "recommendedExpressions", "pronunciationPractice").forEach {
                put(it, payload?.getValue(it) ?: JsonArray(emptyList()))
            }
            put("profileSignals", if (evaluated) payload!!.getValue("profileSignals") else JsonArray(emptyList()))
            put("eligibility", responseJson.encodeToJsonElement(SpeakingEligibility.serializer(), eligibility))
            put("evaluationVersion", version); put("scoringPolicyVersion", SpeakingPolicy.SCORING_VERSION)
            put("promptVersion", promptVersion); put("usage", usage(stageUsage))
            put("evaluatedAxes", strings(axes.map { it.name }))
            put(
                "evaluationCoverage",
                kotlin.math.round(axes.sumOf { SpeakingPolicy.weights.getValue(it) } * 10000) / 10000,
            )
            put("evidencePolicyVersion", SpeakingPolicy.EVIDENCE_VERSION); put(
            "evidenceSource", SpeakingPolicy.EVIDENCE_SOURCE,
        )
        }
    }

    /** 검증된 코칭 항목을 저장 발화와 결합해 응답으로 만든다. 발화 버전·지문은 모델 결과 대신 원래 요청에서 가져온다. */
    private fun coachingResponse(request: JsonObject, payload: JsonObject, stageUsage: JsonObject?): JsonObject {
        val turns =
            request.objects("userTurns").filter(SpeakingEvaluationContract::usable).associateBy { it.string("turnId") }

        // 사용 가능한 발화를 먼저 확정한 다음 각 발화가 답한 상대 질문을 연결한다.
        val references = SpeakingEvaluationContract.references(request)
        return buildJsonObject {
            put("requestId", request.getValue("requestId")); put("sessionId", request.getValue("sessionId"))
            put("resultKind", "SESSION_COACHING"); put("resultPolicyVersion", request.getValue("resultPolicyVersion"))
            put("schemaVersion", version); put("sourceSnapshotHash", request.getValue("sourceSnapshotHash"))
            put("contentStatus", payload.getValue("contentStatus")); put(
            "limitationReasons", payload.getValue("limitationReasons"),
        )

            // 인용·revision·원본 전사 hash는 모델 출력에서 받지 않고 검증된 불변 요청에서 결합한다.
            put(
                "items",
                JsonArray(
                    payload.objects("items").map { item ->
                        val turn = turns.getValue(item.string("turnId"))
                        buildJsonObject {
                            put("observationId", item.getValue("observationId")); put("kind", item.getValue("kind"))
                            put(
                                "evidence",
                                buildJsonObject {
                                    put("turnId", turn.getValue("turnId")); put("turnIndex", turn.getValue("turnIndex"))
                                    put("recordingRevision", turn.getValue("recordingRevision"))
                                    put("transcriptExcerpt", item.getValue("sourceExcerpt"))
                                    put(
                                        "transcriptHash",
                                        MessageDigest.getInstance("SHA-256")
                                            .digest(turn.string("transcript").toByteArray(Charsets.UTF_8))
                                            .joinToString("") { "%02x".format(it) },
                                    )
                                    put("referenceAssistantTurnId", references[turn.string("turnId")])
                                    put("assistanceUsage", turn.getValue("assistanceUsage"))
                                    put("sourceProvenance", "AUTOMATIC_SPEECH_RECOGNITION"); put(
                                    "verbatimAccuracyVerified", false,
                                )
                                },
                            )
                            put("message", item.getValue("message")); put(
                            "suggestedExpression", item.getValue("suggestedExpression"),
                        )
                            put("suggestionIsLearnerEvidence", false)
                        }
                    },
                ),
            )
            put("promptVersion", promptVersion); put("usage", usage(stageUsage))
        }
    }

    private fun usage(stageUsage: JsonObject?): JsonObject = buildJsonObject {
        put("stt", JsonNull); put("conversation", JsonNull); put("tts", JsonNull)
        put("evaluation", if (kind == "evaluation") stageUsage ?: JsonNull else JsonNull)
        if (kind == "coaching" && stageUsage != null) put("coaching", stageUsage)
    }
}
