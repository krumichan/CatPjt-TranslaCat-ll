package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.growth.domain.repository.GrowthRepository
import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.shared.diversity.GenerationFingerprintRepository
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import java.time.LocalDateTime

internal interface ListeningUnitOfWork {
    suspend fun <T> read(block: ListeningTransaction.() -> T): T
    suspend fun <T> write(userId: Long, block: ListeningTransaction.() -> T): T
}

/** 외부 모델·오디오 실행을 호출하지 않는 짧은 사용자 잠금 트랜잭션이다. */
internal interface ListeningTransaction {
    val nowUtc: LocalDateTime
    val growth: GrowthRepository
    val fingerprints: GenerationFingerprintRepository
    fun allocateId(): Long
    fun set(userId: Long, id: Long): ListeningSetState?
    fun sets(userId: Long, date: LocalDate? = null): List<ListeningSetState>
    fun insertSet(value: ListeningSetState)
    fun updateSet(value: ListeningSetState): ListeningSetState
    fun session(userId: Long, id: Long): ListeningSessionState?
    fun sessions(userId: Long): List<ListeningSessionState>
    /** 학습일 범위의 사용자 세트만 기존 세트 순서로 반환한다. */
    fun reportSets(userId: Long, from: LocalDate, to: LocalDate): List<ListeningSetState>

    /** 학습일 범위의 세션을 소유자가 일치하는 세트와 연결해 기존 순서로 반환한다. */
    fun reportSessions(userId: Long, from: LocalDate, to: LocalDate): List<ListeningSessionState>

    /** 지정 언어에서 현지 날짜에 해당할 수 있는 UTC 평가 세션을 기존 순서로 반환한다. */
    fun evaluationCandidates(
        userId: Long, language: String?, from: LocalDate, to: LocalDate,
    ): List<ListeningSessionState>
    fun insertSession(value: ListeningSessionState)
    fun updateSession(value: ListeningSessionState): ListeningSessionState
    fun rememberSelection(userId: Long, expectedRevision: LocalDateTime, tasks: List<ListeningTaskType>)
    fun enqueue(userId: Long, aggregateId: Long, type: String, key: String, payload: JsonObject): Long
    fun jobForKey(userId: Long, key: String): ListeningJob?
    fun hasActiveJob(userId: Long, aggregateId: Long, type: String): Boolean
    fun recoverable(limit: Int): List<ListeningJob>
    fun claim(userId: Long, id: Long, token: String, leaseUntil: LocalDateTime): ListeningJob?
    fun finish(claim: ListeningJob, errorCode: String? = null): Boolean
    fun renew(claim: ListeningJob): Boolean
    fun release(claim: ListeningJob)
    /** 다른 작업이 개인 음성을 준비할 때 실패 횟수를 올리지 않고 잠시 작업을 미룬다. */
    fun defer(claim: ListeningJob, seconds: Long) = release(claim)
    fun audioUsersToExpire(limit: Int): List<Long>
    fun fail(
        claim: ListeningJob, errorCode: String, retryable: Boolean, retryLimit: Int,
        retryAfter: java.time.Duration = java.time.Duration.ofSeconds(1),
    ): ListeningJobFailure

    fun insertAudio(value: ListeningAudioState)
    fun audio(userId: Long, id: Long): ListeningAudioState?
    fun extendAudio(userId: Long, id: Long, until: LocalDateTime)
    fun deleteAudio(userId: Long, id: Long)
    fun expireAudio(userId: Long): Int
    fun metricHistory(userId: Long, language: String): List<ListeningMetricHistoryState>
    fun saveMetricHistory(value: ListeningMetricHistoryState)
    fun recommendations(userId: Long, language: String): List<ListeningRecommendationState>
    fun recommendation(userId: Long, id: Long): ListeningRecommendationState?
    fun saveRecommendation(value: ListeningRecommendationState)
}
