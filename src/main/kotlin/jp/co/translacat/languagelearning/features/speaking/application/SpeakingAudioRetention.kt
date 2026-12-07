package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingAudioRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.*

internal data class SpeakingAudioDeleteClaim(val userId: Long, val audio: SpeakingAudioRecord, val token: String)

internal class SpeakingAudioRetention(
    private val work: SpeakingUnitOfWork, private val store: SpeakingAudioStore,
    private val onFailure: (String) -> Unit,
) {
    /** 사용자의 삭제 가능 음성을 선점하고 논리 삭제 시각과 임대를 저장한다.
     * 대상이 없거나, 물리 삭제됐거나, 다른 임대 또는 보존 기간이 유효하면 null을 반환한다.
     */
    suspend fun claim(userId: Long, audioId: Long): SpeakingAudioDeleteClaim? = work.write(userId) {
        val audio = records.audioById(userId, audioId) ?: return@write null
        if (
            audio.physicalDeletedAt != null ||
            audio.deleteLeaseUntil?.isAfter(nowUtc) == true
        ) return@write null
        if (audio.deletedAt == null && audio.retentionUntil.isAfter(nowUtc)) return@write null

        // 사용자 잠금 아래 신고 연장과 삭제를 직렬화하고, 선택된 삭제는 재시작 후에도 같은 객체로 제한한다.
        val token = UUID.randomUUID().toString()
        val claimed = records.saveAudio(
            audio.copy(
                deletedAt = audio.deletedAt ?: nowUtc,
                deleteClaimToken = token, deleteLeaseUntil = nowUtc.plusSeconds(60),
            ),
        )
        SpeakingAudioDeleteClaim(userId, claimed, token)
    }

    suspend fun complete(claim: SpeakingAudioDeleteClaim): Boolean = work.write(claim.userId) {
        val audio = records.audioById(claim.userId, claim.audio.id) ?: return@write false
        if (audio.deleteClaimToken != claim.token || audio.physicalDeletedAt != null) return@write false
        records.saveAudio(audio.copy(physicalDeletedAt = nowUtc, deleteClaimToken = null, deleteLeaseUntil = null))
        true
    }

    suspend fun release(claim: SpeakingAudioDeleteClaim): Boolean = work.write(claim.userId) {
        val audio = records.audioById(claim.userId, claim.audio.id) ?: return@write false
        if (audio.deleteClaimToken != claim.token || audio.physicalDeletedAt != null) return@write false
        records.saveAudio(audio.copy(deleteClaimToken = null, deleteLeaseUntil = nowUtc.plusSeconds(60)))
        true
    }

    /** 보존 기한이 지난 음성을 한 차례 처리하고 물리 삭제가 기록된 건수를 반환한다.
     * 취소 시 임대를 해제하고 취소를 전파한다. 일반 오류는 해당 건의 임대를 해제하고 오류 유형을 알린다.
     */
    suspend fun runOnce(pendingOnly: Boolean = false): Int {
        // 조회에서는 후보와 소유자만 찾고, 실제 삭제 직전에 사용자 잠금에서 임대를 다시 확보한다.
        val due = work.read {
            records.dueAudio(nowUtc, 100, pendingOnly).mapNotNull { audio ->
                records.audioOwner(audio.id)?.let { it to audio.id }
            }
        }

        // DB 밖의 삭제가 성공한 뒤에도 기존 토큰을 가진 경우에만 완료 수에 포함한다.
        var completed = 0
        for ((userId, id) in due) {
            val claim = claim(userId, id) ?: continue
            try {
                // 파일/S3 I/O는 DB 밖에서 실행한다. 이미 없는 객체 삭제도 성공이므로 응답 유실을 재시도할 수 있다.
                store.delete(claim.audio.objectKey)
                if (complete(claim)) completed++
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { release(claim) }
                throw cancelled
            } catch (failure: Exception) {
                release(claim)
                onFailure(failure.javaClass.simpleName)
            }
        }
        return completed
    }
}
