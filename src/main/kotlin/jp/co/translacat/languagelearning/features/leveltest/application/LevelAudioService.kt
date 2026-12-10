package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.levelInvalid
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.levelNotFound
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelAudio
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelAudioBytes
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelReferenceAudio
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelAudioPolicy
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelTestRules
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountAudioWrites
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.*

internal class LevelAudioService(
    private val work: LevelTestUnitOfWork,
    private val storage: LevelTestAudioStore,
    private val callbackOrigin: String,
    private val accountWrites: AccountAudioWrites? = null,
) {
    /**
     * LL이 발급한 예약 URL과 객체 키가 내부 콜백 경로에 일치하는지 확인하고 같은 프로세스의 업로드 검증으로 넘긴다.
     * 예약 경로가 다르면 거절하며, 성공할 때 참고 오디오를 저장한다.
     */
    suspend fun publishReference(upload: LevelAudioUpload, bytes: ByteArray, mime: String) {
        // LL이 발급한 예약 capability를 기존 업로드 검증에 전달한다. 외부 URL로 다시 HTTP 호출하지 않는다.
        val uri = URI.create(upload.uploadUrl)
        val expected = URI.create(callbackOrigin)
        if (
            uri.scheme != expected.scheme ||
            uri.authority != expected.authority ||
            uri.path != "${
                expected.path.trimEnd(
                    '/',
                )
            }/internal/v1/language-learning/level-test/audio-uploads/${upload.objectKey}"
        )
            throw LevelTestException("LEVEL_TEST_UPLOAD_FORBIDDEN", 403, "업로드 예약 경로가 일치하지 않습니다.")

        // 예약 출처와 경로가 맞을 때만 쿼리의 토큰을 읽고 저장으로 넘긴다.
        val token = uri.rawQuery?.split('&')?.singleOrNull { it.startsWith("token=") }?.substringAfter('=')
            ?.let { URLDecoder.decode(it, Charsets.UTF_8) }
        upload(upload.objectKey, token, bytes, mime)
    }

    /**
     * 참고 음성을 위한 새 키와 10분간 유효한 업로드 예약을 만든다. 소유자가 없는 예약도 허용한다.
     * 저장소에는 토큰 해시를 기록하고 실제 토큰이 포함된 URL은 호출자에게 반환한다.
     */
    suspend fun reserveReference(userId: Long?): LevelAudioUpload {
        val key = UUID.randomUUID().toString() + ".wav"
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

        // 예약 상태를 먼저 저장해 호출자가 응답을 받은 즉시 서버가 같은 예약을 확인할 수 있게 한다.
        work.write(userId) {
            records.saveAudio(
                LevelAudio(
                    key, userId, "REFERENCE", "audio/wav",
                    tokenHash = LevelTestRules.sha256(token.toByteArray(Charsets.US_ASCII)),
                    uploadUntil = nowUtc.plusMinutes(10), createdAt = nowUtc,
                ),
            )
        }
        return LevelAudioUpload(
            "${callbackOrigin.trimEnd('/')}/internal/v1/language-learning/level-test/audio-uploads/$key?token=$token",
            key,
        )
    }

    /** 업로드 URL 자체가 단기 capability다. 토큰 원문/URL 전체는 로그에 남기지 않는다. */
    suspend fun upload(key: String, token: String?, bytes: ByteArray, mime: String) {
        val expected = work.read { records.audio(key) } ?: levelNotFound()
        val digest = LevelTestRules.sha256((token ?: "").toByteArray(Charsets.UTF_8))
        val allowed = work.read {
            expected.status != "DELETED" && expected.purpose == "REFERENCE" && expected.uploadUntil != null && expected.uploadUntil > nowUtc &&
                expected.tokenHash != null && MessageDigest.isEqual(
                expected.tokenHash.toByteArray(), digest.toByteArray(),
            )
        }
        if (!allowed) throw LevelTestException("LEVEL_TEST_UPLOAD_FORBIDDEN", 403, "업로드 권한이 없거나 만료되었습니다.")

        // 예약을 검증한 뒤 오디오 크기와 형식을 확인한다. 참고 음성은 기존 WAV 형식만 받는다.
        val normalized = LevelAudioPolicy.validate(bytes, mime)
        if (normalized !in setOf("audio/wav", "audio/x-wav", "audio/vnd.wave")) throw LevelTestException(
            "LEVEL_TEST_AUDIO_INVALID", 400, "참고 음성은 WAV여야 합니다.",
        )
        val checksum = LevelTestRules.sha256(bytes)
        // 파일 키는 무작위 예약별로 불변이다. 같은 토큰의 동시 업로드도 다른 바이트로 바꿀 수 없다.
        storeOwned(expected.ownerUserId, key, bytes)
        try {
            // 오디오를 저장한 뒤 DB의 삭제·만료·동일 키 조건을 다시 확인한다. 실패하면 이미 저장한 파일을 정리한다.
            work.write(expected.ownerUserId) {
                val current = records.audio(key) ?: levelNotFound()
                if (
                    current.status == "DELETED" ||
                    current.uploadUntil == null ||
                    current.uploadUntil <= nowUtc
                ) throw LevelTestException(
                    "LEVEL_TEST_UPLOAD_FORBIDDEN", 403, "업로드 권한이 만료되었습니다.",
                )
                if (current.status == "STORED" && current.checksum != checksum) levelInvalid("이미 저장된 참고 음성을 변경할 수 없습니다.")
                records.saveAudio(
                    current.copy(
                        status = "STORED", checksum = checksum, sizeBytes = bytes.size.toLong(), contentType = "audio/wav",
                    ),
                )
            }
        } catch (failure: Throwable) {
            // 삭제와 경합한 참고 음성도 답변 음성과 같은 보상으로 정리한다. 실패 키는 ledger에 남는다.
            withContext(NonCancellable) { runCatching { storage.delete(key) } }
            throw failure
        }
    }

    /**
     * 응답의 참고 음성이 지정 예약에 대응하고 저장 바이트가 체크섬과 일치하는지 확인한다. 불일치하면 참고 음성 오류를 전달한다.
     */
    suspend fun verify(reference: LevelReferenceAudio, upload: LevelAudioUpload) {
        if (reference.objectKey != upload.objectKey || reference.contentType != upload.contentType) invalidReference()
        val stored = work.read { records.audio(upload.objectKey) } ?: invalidReference()
        if (stored.status != "STORED" || stored.checksum == null || stored.sizeBytes !in 1..LevelTestRules.MAX_AUDIO_BYTES.toLong()) invalidReference()
        if (reference.checksumSha256 != null && !reference.checksumSha256.equals(
                stored.checksum, ignoreCase = true,
            )
        ) invalidReference()
        if (reference.durationMs != null && reference.durationMs <= 0) invalidReference()

        // 메타데이터를 대조한 다음 실제 저장 바이트를 읽어 DB에 기록된 체크섬으로 검증한다.
        val bytes = storage.load(stored.key)
        if (LevelTestRules.sha256(bytes) != stored.checksum) invalidReference()
    }

    /**
     * 저장 완료이고 보관 기간 내인 음성이 같은 체크섬으로 열리면 true다. 없는 파일은 false이며 그 외 읽기 오류는 전달한다.
     */
    suspend fun healthy(key: String): Boolean {
        val row = work.read { records.audio(key) } ?: return false
        if (row.status != "STORED" || row.retentionUntil?.let { expiry -> work.read { expiry <= nowUtc } } == true) return false
        return try {
            LevelTestRules.sha256(storage.load(key)) == row.checksum
        } catch (failure: LevelTestException) {
            if (failure.code == "LANGUAGE_LEARNING_LEVEL_TEST_NOT_FOUND") false else throw failure
        }
    }

    /**
     * 답변 음성 바이트와 메타데이터를 사용자 소유로 저장하고 답변 음성의 보관 기한을 설정한다.
     * 메타데이터 기록이 실패하면 취소 상태에서도 이미 저장한 파일 정리를 시도한다.
     */
    suspend fun storeAnswer(userId: Long, bytes: ByteArray, mime: String): LevelAudio {
        val type = LevelAudioPolicy.validate(bytes, mime)
        val key = UUID.randomUUID().toString() + ".audio"

        // DB에 읽을 수 있는 오디오로 표시하기 전에 검증된 바이트를 저장한다.
        storeOwned(userId, key, bytes)
        return try {
            work.write(userId) {
                LevelAudio(
                    key, userId, "ANSWER", type, checksum = LevelTestRules.sha256(bytes),
                    sizeBytes = bytes.size.toLong(), status = "STORED",
                    retentionUntil = nowUtc.plusDays(LevelTestRules.AUDIO_RETENTION_DAYS), createdAt = nowUtc,
                ).also(records::saveAudio)
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { runCatching { storage.delete(key) } }; throw failure
        }
    }

    /**
     * 검증한 모범 답안 음성을 사용자 소유로 저장하고 참조할 메타데이터를 반환한다. 기록에 실패하면 파일 정리를 시도한다.
     */
    suspend fun storeModel(userId: Long, audio: LevelAudioBytes): LevelAudio {
        val type = LevelAudioPolicy.validate(audio.bytes, audio.contentType)
        val key = UUID.randomUUID().toString() + ".audio"

        // 유효한 음성 바이트를 먼저 기록하고, 그 바이트의 체크섬으로만 저장 완료 상태를 만든다.
        storeOwned(userId, key, audio.bytes)
        return try {
            work.write(userId) {
                LevelAudio(
                    key, userId, "MODEL", type, checksum = LevelTestRules.sha256(audio.bytes),
                    sizeBytes = audio.bytes.size.toLong(), status = "STORED", createdAt = nowUtc,
                ).also(records::saveAudio)
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { runCatching { storage.delete(key) } }; throw failure
        }
    }

    /**
     * 보관 중인 오디오를 읽어 기록과 체크섬을 대조하고 바이트와 MIME을 돌려준다. 파일이 만료되거나 내용이 다르면 반환하지 않는다.
     */
    suspend fun load(key: String): LevelAudioBytes {
        val row = work.read {
            records.audio(key)
                ?.takeIf { it.status == "STORED" && (it.retentionUntil == null || it.retentionUntil > nowUtc) }
        } ?: levelNotFound()

        // 현재 접근할 수 있는 메타데이터로 읽기 대상을 한정한 뒤 파일의 무결성을 확인한다.
        val bytes = storage.load(row.key)
        if (LevelTestRules.sha256(bytes) != row.checksum) throw LevelTestException(
            "LEVEL_TEST_AUDIO_INVALID", 503, "저장된 음성의 무결성을 확인할 수 없습니다.",
        )
        return LevelAudioBytes(bytes, row.contentType)
    }

    /**
     * 현재 존재하는 오디오를 즉시 정리 가능한 대상으로 표시한다. 파일 자체의 삭제는 정리 작업이 수행한다.
     */
    suspend fun abandon(key: String) {
        if (work.read { records.audio(key) } == null) return
        // 실패 직후 바이트를 지우기보다 만료 대상으로 표시하여 재시작 후에도 정리가 가능하게 한다.
        work.write(null) { records.audio(key)?.let { records.saveAudio(it.copy(retentionUntil = nowUtc)) } }
    }

    /**
     * 만료된 오디오를 한 번에 최대 100개 읽고 실제 파일을 제거한다. 삭제한 항목의 DB 상태와 토큰 정보를 갱신한다.
     */
    suspend fun sweep() {
        val expired = work.read { records.expiredAudio(nowUtc, 100) }
        for (row in expired) {
            // 바이트 삭제가 먼저 끝나야 DB를 삭제 상태로 바꾼다. 중간 실패가 발생하면 정리 대상에 남을 수 있다.
            storage.delete(row.key)
            work.write(null) {
                records.audio(row.key)
                    ?.let { records.saveAudio(it.copy(status = "DELETED", tokenHash = null)) }
            }
        }
    }

    private fun invalidReference(): Nothing =
        throw LevelTestException("AI_TTS_FAILED", 502, "AI 참고 음성 업로드와 체크섬 검증에 실패했습니다.")

    // 계정 삭제와 쓰기를 조율하는 기록기가 있으면 그 경계를 통해 저장한다. 설정되지 않은 환경은 정의된 저장소에 직접 쓴다.
    private suspend fun storeOwned(userId: Long?, key: String, bytes: ByteArray) {
        val writes = accountWrites
        if (writes == null) storage.store(key, bytes)
        else writes.write(userId, "LEVEL_TEST", key) { storage.store(key, bytes) }
    }
}
