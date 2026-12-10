package jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.repository

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingAnswer
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingAnswerEvidence
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingAttemptView
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingEvaluationStatus
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingEvaluationView
import jp.co.translacat.languagelearning.features.writing.domain.repository.WritingAnswerRepository
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.LocalDate
import java.time.LocalDateTime
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.table.WritingAnswersTable as Answers
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.table.WritingEvaluationsTable as Evaluations

internal class ExposedWritingAnswerRepository(private val requireTransaction: () -> Unit) : WritingAnswerRepository {
    /** 해당 사용자의 문항별 답안을 시도일 순서로 읽는다. 평가가 빠진 과거 행은 답안 원문과 누락 상태를 반환한다. */
    override fun history(userId: Long, itemId: Long): List<WritingAttemptView> {
        requireTransaction()
        // 답변은 소유 문항으로 제한하고 날짜 순서로 읽는다.
        return Answers.selectAll().where {
            (Answers.userId eq userId) and (Answers.dailyItemId eq itemId)
        }.orderBy(Answers.attemptDate).map { answer ->
            val evaluation = Evaluations.selectAll().where {
                (Evaluations.userId eq userId) and (Evaluations.answerId eq answer[Answers.id])
            }.singleOrNull()

            // 평가 행이 없는 조회는 원문과 null 상태로 표시한다. 쓰기 경로의 필수 평가 계약은 바꾸지 않는다.
            val status = evaluation?.let { WritingEvaluationStatus.valueOf(it[Evaluations.status]) }
            val result = if (evaluation != null && status == WritingEvaluationStatus.SUCCESS) WritingEvaluationView(
                evaluation[Evaluations.id],
                evaluation[Evaluations.evaluationContext],
                checkNotNull(evaluation[Evaluations.overallScore]),
                checkNotNull(evaluation[Evaluations.meaningScore]),
                checkNotNull(evaluation[Evaluations.grammarScore]),
                checkNotNull(evaluation[Evaluations.vocabularyScore]),
                checkNotNull(evaluation[Evaluations.naturalnessScore]),
                checkNotNull(evaluation[Evaluations.expressionScore]),
                checkNotNull(evaluation[Evaluations.strengthsJson]),
                checkNotNull(evaluation[Evaluations.weaknessesJson]),
                checkNotNull(evaluation[Evaluations.correctionsJson]),
                checkNotNull(evaluation[Evaluations.recommendedAnswersJson]),
                checkNotNull(evaluation[Evaluations.explanationJson]),
                checkNotNull(evaluation[Evaluations.evaluationRubricVersion]),
                checkNotNull(evaluation[Evaluations.scoringPolicyVersion]),
                checkNotNull(evaluation[Evaluations.promptVersion]),
                checkNotNull(evaluation[Evaluations.evaluatedAt]),
            ) else null

            // 평가 상세는 성공 건에만 조립하고, 실패나 누락의 이유는 답안 자체와 분리해 반환한다.
            WritingAttemptView(
                WritingAnswerEvidence(
                    answer[Answers.id], itemId, userId,
                    answer[Answers.attemptDate], answer[Answers.answerText], status,
                ),
                answer[Answers.submittedAt],
                evaluation?.get(Evaluations.failureMessage) ?: if (evaluation == null) "WRITING_EVALUATION_MISSING" else null,
                result,
            )
        }
    }

    /** 사용자의 지정 문항·날짜의 답안을 찾아 평가 상태와 함께 반환한다. 존재하는 답안의 평가 행 누락은 저장 무결성 오류다. */
    override fun find(userId: Long, itemId: Long, date: LocalDate): WritingAnswer? {
        requireTransaction()
        val answer = Answers.selectAll().where {
            (Answers.userId eq userId) and (Answers.dailyItemId eq itemId) and (Answers.attemptDate eq date)
        }.singleOrNull() ?: return null

        // 답안 소유권과 날짜가 확인된 뒤 같은 사용자의 평가를 찾아 중복 제출 판정에 사용할 상태를 구성한다.
        val evaluation = Evaluations.selectAll().where {
            (Evaluations.userId eq userId) and (Evaluations.answerId eq answer[Answers.id])
        }.singleOrNull() ?: error("WRITING_EVALUATION_MISSING")
        return WritingAnswer(
            answer[Answers.id], itemId, userId, date, answer[Answers.answerText],
            WritingEvaluationStatus.valueOf(evaluation[Evaluations.status]),
        )
    }

    override fun findById(userId: Long, answerId: Long): WritingAnswer? {
        requireTransaction()
        val answer = Answers.selectAll().where { (Answers.userId eq userId) and (Answers.id eq answerId) }
            .singleOrNull() ?: return null
        return find(userId, answer[Answers.dailyItemId], answer[Answers.attemptDate])
    }

    /** 쓰기 트랜잭션 안에서 답안을 넣거나 실패 답안을 같은 ID로 덮어쓴다. 평가 상태를 PENDING으로 함께 저장하고 재조회한다. */
    override fun submit(
        userId: Long,
        itemId: Long,
        date: LocalDate,
        text: String,
        nowUtc: LocalDateTime,
        old: WritingAnswer?,
    ): WritingAnswer {
        requireTransaction()

        // 신규 답안 ID를 먼저 확보하되 실패한 기존 답안은 같은 ID에 본문과 제출 시각을 갱신한다.
        val answerId = if (old == null) {
            Answers.insert {
                it[Answers.userId] = userId
                it[dailyItemId] = itemId
                it[attemptDate] = date
                it[answerText] = text
                it[submittedAt] = nowUtc
                it[createdAt] = nowUtc
                it[updatedAt] = nowUtc
            }[Answers.id]
        } else {
            check(old.evaluationStatus == WritingEvaluationStatus.FAILED)
            check(
                Answers.update({ (Answers.id eq old.id) and (Answers.userId eq userId) }) {
                    it[answerText] = text
                    it[submittedAt] = nowUtc
                    it[updatedAt] = nowUtc
                } == 1,
            )
            old.id
        }

        // 위에서 확정한 답안 ID로 평가를 연결한다. 재제출 시에는 실패한 이전 토큰과 lease를 제거해 다시 선점할 수 있게 한다.
        if (old == null) {
            Evaluations.insert {
                it[Evaluations.answerId] = answerId
                it[Evaluations.userId] = userId
                it[evaluationContext] = "DAILY"
                it[status] = WritingEvaluationStatus.PENDING.name
                it[createdAt] = nowUtc
                it[updatedAt] = nowUtc
            }
        } else {
            check(
                Evaluations.update(
                    {
                        (Evaluations.answerId eq answerId) and (Evaluations.userId eq userId) and
                            (Evaluations.status eq WritingEvaluationStatus.FAILED.name)
                    },
                ) {
                    it[status] = WritingEvaluationStatus.PENDING.name
                    it[failureMessage] = null
                    it[evaluationToken] = null
                    it[evaluationLeaseUntil] = null
                    it[updatedAt] = nowUtc
                } == 1,
            )
        }

        // 두 테이블을 기록한 뒤 같은 키로 조회해 PENDING 응답이 실제 저장 상태와 일치하는지 확인한다.
        return checkNotNull(find(userId, itemId, date))
    }
}
