package jp.co.translacat.languagelearning.features.writing.domain.repository

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingEvaluationJob
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingRecentScore
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingEvaluationResult
import java.time.LocalDateTime

internal interface WritingEvaluationRepository {
    fun recentDailyScores(userId: Long, learningLanguage: String, writingType: WritingType): List<WritingRecentScore>
    fun recoverable(nowUtc: LocalDateTime, limit: Int): List<WritingEvaluationJob>
    fun claim(userId: Long, answerId: Long, token: String, nowUtc: LocalDateTime, leaseUntil: LocalDateTime): Boolean
    fun fail(userId: Long, answerId: Long, token: String, code: String, nowUtc: LocalDateTime): Boolean
    fun succeed(
        userId: Long, answerId: Long, token: String, result: WritingEvaluationResult, nowUtc: LocalDateTime,
    ): Boolean

    /** 세트 소유자의 평가 대기 답안이 하나라도 존재하는지 확인한다. */
    fun hasPendingForSet(userId: Long, setId: Long): Boolean

    fun hasSuccessfulForItem(userId: Long, itemId: Long): Boolean
}
