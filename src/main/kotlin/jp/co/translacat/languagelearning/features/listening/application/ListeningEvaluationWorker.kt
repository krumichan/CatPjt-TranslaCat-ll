package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningComprehension
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningDictation
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningProtocolFailure
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.*

internal class ListeningEvaluationWorker(
    private val work: ListeningUnitOfWork,
    private val settings: SettingsServiceOperations,
    private val semantic: ListeningEvaluationExecution,
    private val repeat: ListeningRepeatExecution,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** 평가 작업의 임대를 얻어 과제에 결과나 실패를 기록한다.
     * 다른 작업자가 선점했거나 답변이 바뀌면 결과를 쓰지 않는다. 취소는 호출자에게 전파한다.
     */
    suspend fun process(pending: ListeningJob) {
        require(pending.type == "EVALUATE")
        val claim = work.write(pending.userId) {
            claim(pending.userId, pending.id, UUID.randomUUID().toString(), nowUtc.plusMinutes(5))
        } ?: return

        // 선점에 성공한 작업에만 임대 갱신을 붙이고, 해당 작업의 재시도 정책을 읽는다.
        val policy = settings.listeningPolicy()
        val lease = ListeningLease.start(work, claim)
        try {
            // 모델 실행 전에 작업이 가리키는 답변과 음성을 함께 읽어 평가 기준을 고정한다.
            val snapshot = work.read {
                val session = checkNotNull(session(claim.userId, claim.aggregateId))
                val attempt = session.attempts.single { it.id == claim.payload.number("attemptId") }
                val response = attempt.tasks.single { it.id == claim.payload.number("responseId") }
                val set = checkNotNull(set(claim.userId, session.setId))
                val item = set.items.single { it.id == attempt.itemId }
                Snapshot(set, attempt, response, item, response.audioId?.let { audio(claim.userId, it)?.bytes })
            }
            if (snapshot.response.status != "EVALUATING" || snapshot.response.revision != claim.payload.number(
                    "revision",
                )
            ) {
                work.write(claim.userId) { finish(claim) }
                return
            }

            // 외부 실행은 잠금 밖에서 수행하며 source/답변 revision을 함께 고정한다.
            val result = evaluate(claim, snapshot, policy, clock.instant().plusSeconds(300))

            // 잠금을 다시 얻은 뒤 임대와 답변을 재검증해야 늦은 결과가 변경된 시도를 덮어쓰지 않는다.
            work.write(claim.userId) {
                if (!finish(claim)) return@write
                val session = checkNotNull(session(claim.userId, claim.aggregateId))
                val attempt = session.attempts.single { it.id == snapshot.attempt.id }
                val response = attempt.tasks.single { it.id == snapshot.response.id }
                if (response.status != "EVALUATING" ||
                    response.revision != snapshot.response.revision ||
                    response.manualRetries != snapshot.response.manualRetries ||
                    response.answerText != snapshot.response.answerText ||
                    response.audioId != snapshot.response.audioId
                ) return@write
                val changed = response.copy(
                    status = if (result.evaluable) "EVALUATED" else "NOT_EVALUABLE",
                    evaluation = result, evaluationHistory = response.evaluationHistory + result,
                    evaluationRecords = response.evaluationRecords + ListeningEvaluationRecord(
                        allocateId(), nowUtc.toString(), result,
                    ),
                    evaluatedAt = nowUtc.toString(), evaluationErrorCode = null,
                )
                ListeningProfiles.record(this, snapshot.set, attempt, response, result, policy.profilePolicyVersion)
                val updated = session.copy(
                    attempts = session.attempts.map { old ->
                        if (old.id != attempt.id) old else old.copy(
                            tasks = old.tasks.map { if (it.id == changed.id) changed else it },
                        )
                    },
                )
                updateSession(ListeningAttemptFinalizer.finalize(this, updated, attempt.id))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ModelExecutionFailure) {
            failure(claim, policy, failure.code, failure.retryable, Duration.ofSeconds(failure.retryAfterSeconds ?: 1))
        } catch (failure: ListeningProtocolFailure) {
            failure(claim, policy, failure.code, false, Duration.ZERO)
        } catch (_: Exception) {
            failure(claim, policy, "AI_EVALUATION_FAILED", false, Duration.ZERO)
        } finally {
            lease.close()
        }
    }

    /** 저장 시점의 과제·답변으로 평가기를 선택한다. 외부 모델을 쓰는 과제에는 같은 절대 마감 시간을 전달한다. */
    private suspend fun evaluate(
        claim: ListeningJob, snapshot: Snapshot, policy: ListeningPolicy, deadline: Instant,
    ): ListeningTaskResult {
        val (set, attempt, response, item, audio) = snapshot
        val source = item.content.getValue("sourceText").jsonPrimitive.content
        val context =
            ListeningEvaluationContext(attempt.purpose == "OFFICIAL", attempt.answerRevealed, response.assistanceUsage)
        return when (response.taskType) {
            ListeningTaskType.DICTATION -> ListeningDictation.evaluate(
                source, checkNotNull(response.answerText), set.learningLanguage, context = context,
            )

            ListeningTaskType.COMPREHENSION -> {
                val options = item.content.getValue("options").jsonArray.map { it.jsonObject }
                val mapped = options.associate {
                    it.getValue("key").jsonPrimitive.content to it.getValue(
                        "text",
                    ).jsonPrimitive.content
                }
                if (mapped.size != options.size) throw ListeningProtocolFailure()
                ListeningComprehension.evaluate(
                    mapped, checkNotNull(response.answerText),
                    item.content.getValue("correctOptionKey").jsonPrimitive.content, set.originLanguage, context,
                )
            }

            ListeningTaskType.REPEAT_AFTER_AUDIO -> repeat.evaluate(
                checkNotNull(audio), source,
                item.audioDurationMs?.div(1000.0) ?: item.content.getValue(
                    "estimatedAudioSeconds",
                ).jsonPrimitive.double,
                set.learningLanguage, item.content.strings("keyMeaningUnits"), "ll-listening-evaluation-${claim.id}",
                deadline, context,
            )

            // 외부 평가 요청에는 고정된 답변과 재시도 번호를 함께 보내 같은 제출을 추적한다.
            ListeningTaskType.INTERPRETATION, ListeningTaskType.SUMMARY -> {
                val request = buildJsonObject {
                    put("requestId", "ll-listening-evaluation-${claim.id}")
                    put("idempotencyKey", claim.key)
                    put("itemId", item.id)
                    put("attemptId", attempt.id)
                    put("evaluationPurpose", attempt.purpose)
                    put("answerRevealed", attempt.answerRevealed)
                    put(
                        "assistanceUsage",
                        JsonArray(
                            response.assistanceUsage.map { usage ->
                                buildJsonObject {
                                    put("type", usage.type); put(
                                    "count", usage.count,
                                )
                                }
                            },
                        ),
                    )
                    put("policyVersion", policy.profilePolicyVersion)
                    put("modelConfigVersion", policy.modelConfigVersion)
                    put("manualRetryAttempt", response.manualRetries)
                    put("sourceText", source)
                    put("answer", checkNotNull(response.answerText))
                    put("originLanguage", set.originLanguage)
                    put("learningLanguage", set.learningLanguage)
                    if (response.taskType == ListeningTaskType.INTERPRETATION) {
                        put("referenceMeanings", item.content.getValue("referenceMeanings"))
                        put("keyMeaningUnits", item.content.getValue("keyMeaningUnits"))
                    } else put("summaryKeyPoints", item.content.getValue("summaryKeyPoints"))
                }
                semantic.evaluate(response.taskType, request, context, deadline)
            }
        }
    }

    /** 살아 있는 작업에만 실패 기록을 반영한다. 재시도 여유가 사라진 시도는 같은 트랜잭션에서 확정한다. */
    private suspend fun failure(
        claim: ListeningJob, policy: ListeningPolicy, code: String, retryable: Boolean, retryAfter: Duration,
    ) {
        work.write(claim.userId) {
            val decision = fail(claim, code, retryable, policy.automaticRetryLimit, retryAfter)
            if (decision == ListeningJobFailure.STALE) return@write

            // 과제는 실패한 작업의 응답 리비전과 아직 일치할 때만 실패 코드나 상태를 바꾼다.
            val session = checkNotNull(session(claim.userId, claim.aggregateId))
            val attemptId = claim.payload.number("attemptId")
            val responseId = claim.payload.number("responseId")
            val attempt = session.attempts.single { it.id == attemptId }
            val updated = session.copy(
                attempts = session.attempts.map { old ->
                    if (old.id != attempt.id) old else old.copy(
                        tasks = old.tasks.map { response ->
                            if (response.id != responseId || response.revision != claim.payload.number(
                                    "revision",
                                ) || response.status != "EVALUATING"
                            ) response
                            else response.copy(
                                status = if (decision == ListeningJobFailure.EXHAUSTED) "EVALUATION_FAILED" else response.status,
                                evaluationErrorCode = code,
                            )
                        },
                    )
                },
            )
            // 기술 실패도 terminal 조건에서 완료되지만 기존 Progress 정책상 학습 실적으로 세지 않는다.
            updateSession(
                if (decision == ListeningJobFailure.EXHAUSTED) ListeningAttemptFinalizer.finalize(
                    this, updated, attempt.id,
                ) else updated,
            )
        }
    }

    private data class Snapshot(
        val set: ListeningSetState, val attempt: ListeningAttemptState,
        val response: ListeningResponseState, val item: ListeningItemState, val audio: ByteArray?,
    )

    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
    private fun JsonObject.strings(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
}
