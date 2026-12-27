package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningJob
import jp.co.translacat.languagelearning.shared.ai.ListeningTtsOwner
import jp.co.translacat.languagelearning.shared.ai.SpeechSynthesisCommand
import java.time.LocalDateTime

/** 완성 WAV의 공급자 프로필과 실제 합성 입력에서 계산한 LL 내부 식별자다. */
internal data class PrivateListeningAudioKey(val digest: String, val profile: String)

/** 같은 WAV를 준비하는 동안 다른 듣기 작업은 재합성 대신 재개를 기다린다. */
internal sealed interface PrivateListeningCacheDecision {
    data class Reuse(val entryId: Long, val audioId: Long) : PrivateListeningCacheDecision
    data class Synthesize(val lease: PrivateListeningAudioLease) : PrivateListeningCacheDecision
    data object Wait : PrivateListeningCacheDecision
    data object Uncached : PrivateListeningCacheDecision
}

/** 다른 작업이 임대를 되찾더라도 같은 개인 합성 핸들 집합을 찾는 키다. */
internal data class PrivateListeningAudioLease(
    val entryId: Long, val owner: ListeningTtsOwner, val token: String,
    val key: PrivateListeningAudioKey, val identityVersion: Long,
)

/** 짧은 LL DB 임대와 WAV 저장을 분리하며 외부 공급자에게 캐시 키를 전달하지 않는다. */
internal interface PrivateListeningAudioCache {
    /** 캐시 가능한 개인 합성에서만 실제 요청의 키를 얻는다. */
    fun identify(command: SpeechSynthesisCommand): PrivateListeningAudioKey?

    /** 소유자의 기존 WAV를 읽거나 하나의 합성 임대를 획득한다. */
    suspend fun reserve(claim: ListeningJob, owner: ListeningTtsOwner, key: PrivateListeningAudioKey): PrivateListeningCacheDecision

    /** 외부 호출 직전 현재 임대가 여전히 동일한지 확인한 뒤 기한을 연장한다. */
    suspend fun renew(lease: PrivateListeningAudioLease): Boolean

    /** 작업자만 다음 합성이 필요하다고 확정한 경우 개인 캐시 항목을 비운다. 기존 TTS 원장은 보존한다. */
    suspend fun releaseTerminal(lease: PrivateListeningAudioLease)

    /** 현재 소유자 쓰기 트랜잭션 안에서 다시 임대를 대조한다. */
    fun canPublish(lease: PrivateListeningAudioLease, now: LocalDateTime): Boolean

    /** 현재 소유자 쓰기 트랜잭션 안에서 이미 저장된 WAV를 다시 선택할 수 있는지 확인한다. */
    fun canReuse(userId: Long, decision: PrivateListeningCacheDecision.Reuse, now: LocalDateTime): Boolean

    /** 새 문항이 이미 있는 WAV에 연결될 때만 캐시 가용 기한을 늘린다. */
    fun retainReuse(userId: Long, decision: PrivateListeningCacheDecision.Reuse, until: LocalDateTime)

    /** 현재 소유자 쓰기 트랜잭션에서 중복 바이트 없이 새 오디오 행을 가리킨다. */
    fun publish(lease: PrivateListeningAudioLease, audioId: Long, retentionUntil: LocalDateTime)

    /** 만료된 캐시 항목만 조금씩 제거한다. 작업 또는 오디오 본문을 삭제하지 않는다. */
    suspend fun expire()
}
