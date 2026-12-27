package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningDuration
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningDurationDemand
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningProtocolFailure
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.shared.ai.ListeningTtsOwner
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import jp.co.translacat.languagelearning.shared.ai.QWEN_LISTENING_TIMEOUT_SECONDS
import jp.co.translacat.languagelearning.shared.ai.SpeechExecutionPort
import jp.co.translacat.languagelearning.shared.ai.SpeechSynthesisCommand
import jp.co.translacat.languagelearning.shared.ai.SpeechSynthesisResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.*
import kotlin.math.roundToInt

/** 생성·TTS 외부 실행과 사용자 잠금 commit을 분리하는 영속 작업자다. */
internal class ListeningGenerationWorker(
    private val work: ListeningUnitOfWork,
    private val settings: SettingsServiceOperations,
    private val generation: ListeningGenerationExecution,
    private val speech: SpeechExecutionPort,
    private val clock: Clock = Clock.systemUTC(),
    private val budget: ListeningExecutionBudget = ListeningExecutionBudget(clock),
    private val publication: AutoPracticePublication? = null,
    private val privateAudioCache: PrivateListeningAudioCache? = null,
) {
    /** 생성 또는 TTS 작업을 임대해 수행한다. 다른 작업자가 확보했으면 반환하며, 취소를 전달하고 실패는 저장 정책에 따라 기록한다. */
    suspend fun process(pending: ListeningJob) {
        require(pending.type in setOf("GENERATE", "TTS"))
        // 작업 종류를 확인한 후 사용자 쓰기 경계에서 임대를 얻어 같은 작업을 동시에 시작하지 않는다.
        val claim = work.write(pending.userId) {
            claim(pending.userId, pending.id, UUID.randomUUID().toString(), nowUtc.plusMinutes(5))
        } ?: return

        // 확보한 작업에만 현재 정책과 임대 연장을 연결한다.
        val policy = settings.listeningPolicy()
        val lease = ListeningLease.start(work, claim)
        try {
            // 네트워크 실행 동안 DB transaction을 보유하지 않고 기존 300초 상위 예산을 적용한다.
            val deadline = clock.instant().plusSeconds(300)
            if (claim.type == "GENERATE") generate(claim, policy, deadline) else synthesize(claim, policy, deadline)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ModelExecutionFailure) {
            recordFailure(
                claim, policy, failure.code, failure.retryable, Duration.ofSeconds(failure.retryAfterSeconds ?: 1),
            )
        } catch (failure: ListeningProtocolFailure) {
            recordFailure(claim, policy, failure.code, false, Duration.ZERO)
        } catch (_: Exception) {
            // 원문·Provider 응답을 기록하지 않고 예기치 않은 업무 오류도 영속 실패로 분리한다.
            recordFailure(claim, policy, "LISTENING_SYSTEM_FAILURE", false, Duration.ZERO)
        } finally {
            lease.close()
        }
    }

    /** 논리 슬롯 하나의 문항을 생성한다. 임대·대체 후보가 그대로인 경우에만 결과와 후속 음성 작업을 저장한다. */
    private suspend fun generate(claim: ListeningJob, policy: ListeningPolicy, deadline: java.time.Instant) {
        val request = work.read {
            val set = checkNotNull(set(claim.userId, claim.aggregateId))
            val itemRequest = scheduledItemRequest(set.request, checkNotNull(claim.payload.int("logicalItemIndex")))
            val replacementId = claim.payload.long("replacementForItemId")
            val previous = replacementId?.let { id -> set.items.single { it.id == id } }
            val correction = claim.payload["durationCorrection"] as? JsonObject
            if (correction != null) {
                check(
                    previous != null && previous.status == "NOT_EVALUABLE" && previous.audioId == null &&
                        previous.content.int("qualityCorrectionCount") == 1 &&
                        previous.content["sourceText"] == correction["previousSourceText"] && correction.int(
                        "qualityCorrectionCount",
                    ) == 1,
                )
            }
            check(set.items.size + 1 <= policy.hardItemLimit)

            // 교체 대상은 제외하고 최근 사용 이력과 현재 세트를 더해 후보의 중복을 판단할 문맥을 준비한다.
            val recent = sets(claim.userId).filter { it.learningLanguage == set.learningLanguage }
                .flatMap { it.items.asReversed() }.filter { it.id != previous?.id }.take(200)
            val historyContext = fingerprints.context(claim.userId, set.learningLanguage, nowUtc)
            val current = set.items.filter { it.id != previous?.id }.take(40).map { item -> history(item) }
            val oldHash = previous?.content?.get("contentHash")
            val diversity = JsonObject(
                historyContext + mapOf(
                    "currentSession" to JsonArray(current),
                    "sameFeatureRecent" to JsonArray(
                        historyContext.getValue("sameFeatureRecent").jsonArray.filter {
                            correction == null || it.jsonObject["contentHash"] != oldHash
                        },
                    ),
                    "exactContentHashes90d" to JsonArray(
                        historyContext.getValue("exactContentHashes90d").jsonArray.filter {
                            correction == null || it != oldHash
                        },
                    ),
                ),
            )
            val demand = ListeningDuration.demand(
                JsonObject(
                    itemRequest + ("constraints" to buildJsonObject {
                        put("audioSecondsMin", 1.0)
                        put("audioSecondsMax", policy.referenceAudioMaxSeconds.toDouble())
                    }),
                ),
            )
            JsonObject(
                itemRequest + buildJsonObject {
                    put("requestId", "ll-listening-generation-${claim.id}")
                    put("idempotencyKey", claim.key)
                    put("manualRetryAttempt", claim.payload.int("manualRetryAttempt") ?: 0)
                    put(
                        "constraints",
                        buildJsonObject {
                            put("audioSecondsMin", demand.minimum)
                            put("audioSecondsMax", demand.maximum)
                            put(
                                "recentContentHashes",
                                JsonArray(recent.map { it.content.getValue("contentHash") }.distinct()),
                            )
                            put(
                                "recentSimilaritySummaries",
                                JsonArray(recent.map { it.content.getValue("similarityKey") }.distinct()),
                            )
                        },
                    )
                    put("policyVersion", policy.profilePolicyVersion)
                    put("modelConfigVersion", policy.modelConfigVersion)
                    put("diversityContext", diversity)
                    put("durationCorrection", correction ?: JsonNull)
                },
            )
        }

        // 읽기 경계에서 고정한 요청으로 외부 생성을 실행한다. 늦은 응답의 채택 여부는 아래 쓰기 경계가 정한다.
        val generated = generation.generate(request, deadline).single()

        // claim fence를 먼저 확인한 같은 commit에서 새 문항·fingerprint·후속 작업을 저장한다.
        work.write(claim.userId) {
            if (!finish(claim)) return@write
            val set = checkNotNull(set(claim.userId, claim.aggregateId))
            val index = checkNotNull(claim.payload.int("logicalItemIndex"))
            val replacement = claim.payload.long("replacementForItemId")?.let { id -> set.items.single { it.id == id } }
            if (replacement == null && set.items.any { it.index == index }) {
                nextMissing(set)
                return@write
            }
            if (replacement != null && (replacement.status != "NOT_EVALUABLE" || replacement.audioId != null)) return@write
            val reserved = if (replacement != null) missingCount(set) else 0
            check(set.items.size + reserved < policy.hardItemLimit)
            val id = allocateId()
            check(
                fingerprints.register(
                    claim.userId, id, set.learningLanguage, generated.getValue("sourceText").jsonPrimitive.content,
                    generated.getValue("diversityMetadata").jsonObject, nowUtc,
                ),
            ) { "LISTENING_DUPLICATE_CONTENT" }
            val item = ListeningItemState(
                id, index, generated, replacementSequence = claim.payload.int("replacementSequence") ?: 0,
            )
            val items = set.items.map { if (it.id == replacement?.id) it.copy(status = "REPLACED") else it } + item
            val updated = updateSet(refresh(set.copy(items = items)))
            enqueue(claim.userId, set.id, "TTS", "listening:item:$id:tts:0", buildJsonObject { put("itemId", id) })
            if (replacement == null) nextMissing(updated)
        }
    }

    /** 예약 세트에서 해당 슬롯의 난이도와 복잡도 범위를 반영한다. 예약 난이도가 없는 기존 요청은 그대로 반환한다. */
    private fun scheduledItemRequest(saved: JsonObject, index: Int): JsonObject {
        val difficulties = saved["scheduledDifficulties"] as? JsonArray ?: return saved
        val difficulty = difficulties[index - 1].jsonPrimitive.content
        val complexity = saved.getValue("languageComplexity").jsonObject
        val base = complexity.getValue("baseComplexityBand").jsonPrimitive.int
        val delta = when (difficulty) {
            "EASY" -> -1
            "CHALLENGE" -> 1
            else -> 0
        }
        val context = saved.getValue("setContext").jsonObject
        val user = saved.getValue("userContext").jsonObject
        return JsonObject((saved - "scheduledDifficulties" - "autoPracticeJobId") + mapOf(
            "setContext" to JsonObject(context + ("difficulty" to JsonPrimitive(difficulty))),
            "userContext" to JsonObject(user + ("level" to JsonPrimitive(difficulty))),
            "languageComplexity" to JsonObject(complexity +
                ("targetComplexityBand" to JsonPrimitive((base + delta).coerceIn(1, 5)))),
        ))
    }

    /** 저장된 문항과 보이스로 음원을 합성한다. 현재 문항과 임대가 일치해야 음원을 등록하며 길이 실패는 평가 불가로 기록한다. */
    private suspend fun synthesize(claim: ListeningJob, policy: ListeningPolicy, deadline: java.time.Instant) {
        val snapshot = work.read { checkNotNull(set(claim.userId, claim.aggregateId)) }
        val item = snapshot.items.single { it.id == claim.payload.long("itemId") }
        if (item.status != "TTS_PENDING" || item.audioId != null) {
            work.write(claim.userId) { finish(claim) }
            return
        }

        // 이전 세트의 음성 작업을 재시도할 때도 세트 생성 시 고정한 음성을 사용한다.
        val referenceVoice = snapshot.request.getValue("referenceVoice").jsonObject
        val voiceId = referenceVoice.getValue("voiceKey").jsonPrimitive.content
        val useListeningPreset = when (referenceVoice.getValue("version").jsonPrimitive.content) {
            ListeningVoice.VERSION -> {
                check(ListeningVoice.fromId(voiceId) != null)
                true
            }
            "openai-speech-v1" -> {
                check(voiceId in setOf("marin", "cedar"))
                false
            }
            else -> error("Unknown listening voice version")
        }
        val owner = claim.createdAt?.let {
            ListeningTtsOwner(claim.userId, claim.id, it.toInstant(java.time.ZoneOffset.UTC))
        }
        val command = SpeechSynthesisCommand(
            item.content.getValue("sourceText").jsonPrimitive.content, voiceId, snapshot.learningLanguage,
            "NORMAL", deadline, "ll-listening-tts-${claim.id}", useListeningPreset, owner,
        )
        val cache = privateAudioCache
        val key = cache?.identify(command)
        val reservation = if (owner != null && key != null) cache?.reserve(claim, owner, key) else null
        if (reservation == PrivateListeningCacheDecision.Wait) {
            work.write(claim.userId) { defer(claim, 2) }
            return
        }
        val lease = (reservation as? PrivateListeningCacheDecision.Synthesize)?.lease
        val reuse = reservation as? PrivateListeningCacheDecision.Reuse
        val saved = reuse?.let { decision -> work.read { audio(claim.userId, decision.audioId) } }
        val wave = saved?.bytes
        if (reuse != null && wave == null) {
            work.write(claim.userId) { defer(claim, 2) }
            return
        }

        // 재사용할 WAV가 있으면 합성을 시작하지 않는다. 인수한 합성만 기존 원장의 난수 핸들을 되찾는다.
        val audio = if (wave != null) {
            SpeechSynthesisResult(wave, checkNotNull(saved).contentType, "common-tts", checkNotNull(key).profile, null)
        } else {
            synthesizeAudio(claim, policy, command, lease) ?: return
        }

        // 전송이 끝난 음원의 크기와 길이를 먼저 판정하고 저장 구역에서 실패 여부를 현재 문항에 적용한다.
        if (audio.audioBytes.size > policy.maxAudioFileBytes) throw ListeningProtocolFailure("AUDIO_TOO_LARGE")
        val seconds = ListeningDuration.measuredSeconds(audio.audioBytes, audio.contentType)
        val demandJson = item.content.getValue("durationDemand").jsonObject
        val demand = ListeningDurationDemand(
            demandJson.getValue("minSeconds").jsonPrimitive.double,
            demandJson.getValue("maxSeconds").jsonPrimitive.double,
        )
        val durationFailure = when {
            seconds < demand.minimum -> "AUDIO_TOO_SHORT";
            seconds > demand.maximum -> "AUDIO_TOO_LONG";
            else -> null
        }

        // 현재 문항과 캐시 임대를 함께 대조한다. 늦은 결과는 기존 음성을 바꾸지 않는다.
        val cacheable = lease != null && audio.provider == "common-tts" && audio.model == lease.key.profile
        work.write(claim.userId) {
            if ((reuse != null && !checkNotNull(cache).canReuse(claim.userId, reuse, nowUtc)) ||
                (lease != null && !checkNotNull(cache).canPublish(lease, nowUtc))) {
                defer(claim, 2)
                return@write
            }
            if (!finish(claim)) return@write
            val current = checkNotNull(set(claim.userId, snapshot.id))
            val latest = current.items.single { it.id == item.id }
            if (latest.status != "TTS_PENDING" || latest.audioId != null || latest.content != item.content || latest.ttsRetries != item.ttsRetries) return@write
            if (durationFailure != null) {
                val canCorrect = latest.replacementSequence == 0 && latest.content.int("qualityCorrectionCount") == 0 &&
                    seconds.isFinite() && seconds > 0 && current.items.size + missingCount(
                    current,
                ) < policy.hardItemLimit
                val failed = latest.copy(
                    status = "NOT_EVALUABLE", errorCode = durationFailure,
                    audioDurationMs = (seconds * 1000).roundToInt(),
                    content = if (canCorrect) JsonObject(
                        latest.content + ("qualityCorrectionCount" to JsonPrimitive(1)),
                    ) else latest.content,
                )
                updateSet(
                    refresh(
                        current.copy(
                            items = current.items.map { if (it.id == latest.id) failed else it },
                            generationFailure = if (canCorrect) current.generationFailure else durationFailure,
                        ),
                    ),
                )
                if (canCorrect) enqueueReplacement(
                    current, failed,
                    ListeningDuration.correctionPayload(latest.content.getValue("sourceText"), failed.audioDurationMs, durationFailure),
                )
                return@write
            }
            val retention = nowUtc.plusDays(policy.referenceAudioRetentionDays.toLong())
            val audioId = if (reuse != null) {
                val known = checkNotNull(saved)
                if (known.retentionUntil < retention) extendAudio(claim.userId, known.id, retention)
                checkNotNull(cache).retainReuse(claim.userId, reuse, retention)
                known.id
            } else {
                val id = allocateId()
                insertAudio(
                    ListeningAudioState(
                        id, claim.userId, item.id, latest.ttsRetries.toLong(), audio.contentType,
                        MessageDigest.getInstance("SHA-256").digest(audio.audioBytes)
                            .joinToString("") { "%02x".format(it) },
                        audio.audioBytes, retention, null,
                    ),
                )
                if (cacheable) checkNotNull(cache).publish(checkNotNull(lease), id, retention)
                id
            }
            val ready = latest.copy(
                status = "READY", audioId = audioId, audioDurationMs = (seconds * 1000).roundToInt(), errorCode = null,
            )
            updateSet(refresh(current.copy(items = current.items.map { if (it.id == latest.id) ready else it })))
            current.request.autoPracticeReference()?.let { publication?.markPlayable(current.userId, it) }
        }
        if (lease != null && (!cacheable || durationFailure != null)) checkNotNull(cache).releaseTerminal(lease)
    }

    /** 매 합성 전에 임대의 번호를 확인한다. 전송이 불명확한 경우 같은 핸들을 후속 작업에 남긴다. */
    private suspend fun synthesizeAudio(
        claim: ListeningJob, policy: ListeningPolicy, command: SpeechSynthesisCommand, lease: PrivateListeningAudioLease?,
    ): SpeechSynthesisResult? {
        val timeoutSeconds = if (command.useListeningPreset) QWEN_LISTENING_TIMEOUT_SECONDS else 30L
        for (attempt in 0..policy.automaticRetryLimit) {
            if (lease != null && !checkNotNull(privateAudioCache).renew(lease)) {
                work.write(claim.userId) { defer(claim, 2) }
                return null
            }
            try {
                return budget.call(command.deadlineUtc, timeoutSeconds) { callDeadline ->
                    speech.synthesize(command.copy(
                        deadlineUtc = callDeadline, listeningTtsOwner = lease?.owner ?: command.listeningTtsOwner,
                    ))
                }
            } catch (failure: ModelExecutionFailure) {
                if (lease != null && failure.code in setOf(
                        "SPEECH_PROVIDER_FAILED", "PRIVATE_TTS_RESOLVED_EXPIRED", "PRIVATE_TTS_RESOLVED_MISSING",
                    )) {
                    checkNotNull(privateAudioCache).releaseTerminal(lease)
                }
                if (!failure.retryable || attempt >= policy.automaticRetryLimit || clock.instant() >= command.deadlineUtc) throw failure
            }
        }
        error("Listening synthesis loop ended without a result")
    }

    /** 확보한 작업의 실패를 저장한다. 자동 재시도가 소진되면 작업 유형과 실패 원인에 따라 집계·후속 생성 상태를 갱신한다. */
    private suspend fun recordFailure(
        claim: ListeningJob, policy: ListeningPolicy, code: String, retryable: Boolean, retryAfter: Duration,
    ) {
        work.write(claim.userId) {
            if (fail(
                    claim, code, retryable, policy.automaticRetryLimit, retryAfter,
                ) != ListeningJobFailure.EXHAUSTED
            ) return@write
            val set = checkNotNull(set(claim.userId, claim.aggregateId))
            if (claim.type == "GENERATE") {
                updateSet(refresh(set.copy(generationFailure = code)))
                return@write
            }

            // 음성 단계는 여전히 대기 중인 문항만 평가 불가로 바꿔 이미 채택된 문항을 보존한다.
            val item = set.items.single { it.id == claim.payload.long("itemId") }
            if (item.status != "TTS_PENDING") return@write
            val failed = item.copy(status = "NOT_EVALUABLE", errorCode = code)

            // 원문과 무관한 음성 의존 장애에서는 문항을 바꿔도 같은 실패가 반복될 수 있어 대체 생성을 하지 않는다.
            val sourceIndependent = code in setOf("PROVIDER_RATE_LIMITED", "PROVIDER_UNAVAILABLE", "PROVIDER_TIMEOUT")
            val canReplace =
                !sourceIndependent && item.replacementSequence < 1 && item.content.int("qualityCorrectionCount") == 0 &&
                    set.items.size + missingCount(set) < policy.hardItemLimit
            updateSet(
                refresh(
                    set.copy(
                        items = set.items.map { if (it.id == item.id) failed else it },
                        generationFailure = if (canReplace) set.generationFailure else code,
                    ),
                ),
            )
            if (canReplace) enqueueReplacement(set, failed, null)
        }
    }

    /** 목표 범위에서 번호가 가장 이른 미배정 논리 슬롯을 기존 요청 키로 예약한다. 모든 슬롯이 배정됐으면 반환한다. */
    private fun ListeningTransaction.nextMissing(set: ListeningSetState) {
        val missing = (1..set.targetItemCount).firstOrNull { index -> set.items.none { it.index == index } } ?: return
        enqueue(
            set.userId, set.id, "GENERATE", "listening:set:${set.id}:generate:item:$missing:manual:0",
            buildJsonObject {
                put("logicalItemIndex", missing)
                put("manualRetryAttempt", 0)
                put("replacementSequence", 0)
            },
        )
    }

    /** 길이 보정과 일반 음성 대체 요청을 다른 키로 예약한다. 교체 대상 ID와 다음 교체 번호를 작업 본문에 보존한다. */
    private fun ListeningTransaction.enqueueReplacement(
        set: ListeningSetState, item: ListeningItemState, correction: JsonObject?,
    ) {
        val key = if (correction != null) "listening:set:${set.id}:duration-correction:${item.index}"
        else "listening:set:${set.id}:replace:${item.index}:${item.replacementSequence + 1}:tts-manual:${item.ttsRetries}"

        // 키로 목적을 확정한 뒤 원본을 찾는 ID와 다음 상태를 워커에 전달한다.
        enqueue(
            set.userId, set.id, "GENERATE", key,
            buildJsonObject {
                put("replacementForItemId", item.id)
                put("logicalItemIndex", item.index)
                put("replacementSequence", item.replacementSequence + 1)
                put("manualRetryAttempt", 0)
                put("durationCorrection", correction ?: JsonNull)
            },
        )
    }

    private fun missingCount(set: ListeningSetState) =
        (1..set.targetItemCount).count { index -> set.items.none { it.index == index } }

    private fun history(item: ListeningItemState): JsonObject = JsonObject(
        item.content.getValue("diversityMetadata").jsonObject + buildJsonObject {
            put("sourceType", "LISTENING")
            put("content", item.content.getValue("sourceText"))
            put("contentHash", item.content.getValue("contentHash"))
            put("ageDays", 0)
        },
    )

    /** 재생 가능 슬롯과 대기 상태를 집계해 세트를 갱신한다. 완료 세트를 그대로 유지하고 목표를 채운 경우 실패 표시를 지운다. */
    private fun refresh(set: ListeningSetState): ListeningSetState {
        if (set.status == "COMPLETED") return set
        val ready = set.items.filter { it.status == "READY" }.map { it.index }.distinct().size
        val pending = set.items.any { it.status == "TTS_PENDING" }

        // 교체본이나 재시도로 슬롯이 겹쳐도 각 논리 번호가 한 번만 완성 수에 포함된다.
        val status = when {
            ready >= set.targetItemCount -> "READY"
            ready > 0 || pending || set.generationFailure != null && set.items.isNotEmpty() -> "PARTIAL"
            set.generationFailure != null -> "FAILED"
            else -> "GENERATING"
        }
        return set.copy(status = status, generationFailure = if (status == "READY") null else set.generationFailure)
    }

    private fun JsonObject.int(name: String) = (this[name] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(name: String) = (this[name] as? JsonPrimitive)?.longOrNull
}
