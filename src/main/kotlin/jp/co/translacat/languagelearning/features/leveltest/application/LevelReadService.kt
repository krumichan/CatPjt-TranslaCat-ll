package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.features.leveltest.domain.exception.levelInvalid
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.levelNotFound
import jp.co.translacat.languagelearning.features.leveltest.domain.model.*

internal class LevelReadService(
    private val work: LevelTestUnitOfWork, private val audio: LevelAudioService, private val ai: LevelTestAi,
    private val context: LevelTestContextProvider,
) {
    suspend fun reference(userId: Long, itemId: Long): LevelAudioBytes {
        val item = ownedItem(userId, itemId, false).second
        return audio.load(item.data.referenceAudio?.objectKey ?: levelNotFound())
    }

    suspend fun answer(userId: Long, itemId: Long): LevelAudioBytes {
        ownedItem(userId, itemId, true)
        val key = work.write(userId) { records.submission(itemId)?.audioKey } ?: levelNotFound()
        return audio.load(key)
    }

    /** 완료한 본인 문항의 모범 음성을 가져온다. 지원하지 않는 유형이나 답안이 없는 문항은 거절하며, 생성이 필요한 경우 음성을 저장한다. */
    suspend fun model(userId: Long, itemId: Long): LevelAudioBytes {
        // 소유권과 완료를 확인한 뒤 유형을 구분한다. 따라 말하기는 새 합성 없이 출제 음성을 재사용한다.
        val (session, item) = ownedItem(userId, itemId, true)
        if (item.data.itemType == LevelTestItemType.SPEAKING_REPEAT) return reference(userId, itemId)
        if (
            item.data.itemType !in setOf(
                LevelTestItemType.SPEAKING_GUIDED_RESPONSE,
                LevelTestItemType.SPEAKING_SHORT_RESPONSE,
            )
        ) levelInvalid("모범 답안 음성을 제공하지 않는 문항입니다.")
        item.modelAnswerAudioKey?.let { return audio.load(it) }

        // 저장본이 없을 때만 사용 가능한 첫 추천 답변을 조회한 후, 트랜잭션 바깥에서 합성한다.
        val text = work.write(userId) {
            records.submission(itemId)
                ?.let {
                    records.evaluation(
                        it.id,
                    )?.data?.recommendedAnswers?.firstOrNull { answer -> answer.isNotBlank() }
                }
        }
            ?: levelInvalid("모범 답안이 없습니다.")
        val stored = audio.storeModel(userId, ai.synthesize(session, item, text, context.current(userId)))

        // 합성 중 다른 요청이 먼저 저장했을 수 있다. 잠금 안에서 키를 다시 읽고 없는 경우에만 등록한다.
        val key = try {
            work.write(userId) {
                val latest = records.item(itemId) ?: levelNotFound()
                latest.modelAnswerAudioKey ?: stored.key.also {
                    records.saveItem(
                        latest.copy(modelAnswerAudioKey = it),
                    )
                }
            }
        } catch (failure: Throwable) {
            // 등록 실패 또는 취소 후에도 이번 작업이 만든 음성을 정리하고 원래 오류를 전파한다.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching {
                    audio.abandon(
                        stored.key,
                    )
                }
            }
            throw failure
        }

        // 다른 요청의 키가 이겼다면 이번 요청의 음성만 폐기하고 최종 등록된 키를 읽는다.
        if (key != stored.key) audio.abandon(stored.key)
        return audio.load(key)
    }

    suspend fun healthy(key: String?): Boolean = key != null && audio.healthy(key)
    private suspend fun ownedItem(userId: Long, itemId: Long, completed: Boolean): Pair<LevelSession, LevelItem> =
        work.write(userId) {
            val item = records.item(itemId) ?: levelNotFound()
            val session = LevelSessionService.owned(records, userId, item.sessionId)
            if (completed && session.status != LevelTestSessionStatus.COMPLETED) levelNotFound()
            session to item
        }
}
