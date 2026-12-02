package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningSetState
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningDuration
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneOffset

internal class ListeningGenerationService(
    private val work: ListeningUnitOfWork, private val settings: SettingsServiceOperations,
    private val publication: AutoPracticePublication? = null,
) {
    /** 비어 있는 문항이나 음성 길이 검증에서 탈락한 문항만 같은 세트에 다시 준비한다. */
    suspend fun retryGeneration(userId: Long, setId: Long): ListeningSetState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val set = set(userId, setId) ?: missing()
            requireOpen(set)
            if (hasActiveJob(userId, setId, "GENERATE")) return@write set
            if (set.status !in setOf("FAILED", "PARTIAL") || set.generationFailure == null) invalid()
            val missing = (1..set.targetItemCount).firstOrNull { index -> set.items.none { it.index == index } }
            val replacement = if (missing == null) set.items.firstOrNull { item ->
                item.status == "NOT_EVALUABLE" && item.audioId == null &&
                    item.errorCode in setOf("AUDIO_TOO_SHORT", "AUDIO_TOO_LONG")
            } else null
            val index = missing ?: replacement?.index ?: invalid()
            if (replacement != null && set.items.size >= policy.hardItemLimit) invalid()

            // 재시도는 기존 문항별 수동 상한과 키를 사용한다. 같은 요청이 와도 게시한 문항은 유지한다.
            for (retry in 1..policy.manualRetryLimit) {
                val key = "listening:set:$setId:generate:item:$index:manual:$retry"
                if (jobForKey(userId, key) != null) continue
                enqueue(
                    userId, setId, "GENERATE", key,
                    buildJsonObject {
                        put("logicalItemIndex", index)
                        put("manualRetryAttempt", retry)
                        put("replacementSequence", replacement?.let { it.replacementSequence + 1 } ?: 0)
                        if (replacement != null) {
                            put("replacementForItemId", replacement.id)
                            put("durationCorrection", ListeningDuration.correctionPayload(
                                replacement.content.getValue("sourceText"), replacement.audioDurationMs,
                                checkNotNull(replacement.errorCode),
                            ))
                        }
                    },
                )
                val items = if (replacement == null) set.items else set.items.map { item ->
                    if (item.id != replacement.id) item
                    else item.copy(content = JsonObject(item.content + ("qualityCorrectionCount" to JsonPrimitive(1))))
                }
                return@write updateSet(
                    set.copy(
                        status = if (items.isEmpty()) "GENERATING" else "PARTIAL",
                        items = items, generationFailure = null, generationRetries = retry,
                    ),
                )
            }
            invalid()
        }
    }

    suspend fun retryTts(userId: Long, itemId: Long): ListeningSetState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val set = sets(userId).firstOrNull { it.items.any { item -> item.id == itemId } }
                ?: throw LearningBusinessException("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND", "Listening 문항을 찾을 수 없습니다.")
            requireOpen(set)
            val item = set.items.single { it.id == itemId }
            if (item.status != "NOT_EVALUABLE" || item.ttsRetries >= policy.manualRetryLimit || item.errorCode in setOf(
                    "AUDIO_TOO_SHORT", "AUDIO_TOO_LONG",
                )
            ) invalid()

            // 원문은 고정하고 해당 TTS만 재시도한다. 길이 교정 실패는 기존 정책대로 수동 재시도하지 않는다.
            val retried = item.copy(status = "TTS_PENDING", ttsRetries = item.ttsRetries + 1, errorCode = null)
            enqueue(
                userId, set.id, "TTS", "listening:item:$itemId:tts:manual:${retried.ttsRetries}",
                buildJsonObject { put("itemId", itemId) },
            )
            updateSet(
                set.copy(
                    status = if (set.status == "COMPLETED") set.status else "PARTIAL",
                    items = set.items.map { if (it.id == itemId) retried else it },
                ),
            )
        }
    }

    /** 公開されていない出題の再生成・音声再試行を開始しない。 */
    private fun ListeningTransaction.requireOpen(set: ListeningSetState) {
        set.request.autoPracticeReference()?.let { publication?.openedDate(set.userId, it, nowUtc.toInstant(ZoneOffset.UTC)) }
    }

    private fun invalid(): Nothing =
        throw LearningBusinessException("LISTENING_INVALID_STATE", "Listening 수동 재시도를 실행할 수 없습니다.")

    private fun missing(): Nothing =
        throw LearningBusinessException("LANGUAGE_LEARNING_DAILY_SET_NOT_FOUND", "Listening Daily Set을 찾을 수 없습니다.")
}
