package jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.repository

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingEvaluationJob
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingEvaluationStatus
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingRecentScore
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingEvaluationAssets
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingEvaluationResult
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingScoring
import jp.co.translacat.languagelearning.features.writing.domain.repository.WritingEvaluationRepository
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.LocalDateTime
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.table.WritingAnswersTable as Answers
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.table.WritingEvaluationsTable as Evaluations
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.table.WritingItemsTable as Items
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.table.WritingSetsTable as Sets

internal class ExposedWritingEvaluationRepository(private val requireTransaction: () -> Unit) :
    WritingEvaluationRepository {
    /** 현재 평가 정책과 언어·쓰기가 일치하는 사용자의 최근 성공 DAILY 점수를 최신 순으로 최대 20개 반환한다. */
    override fun recentDailyScores(
        userId: Long,
        learningLanguage: String,
        writingType: WritingType,
    ): List<WritingRecentScore> {
        requireTransaction()

        // 원본 관계가 남아 있는 동일 owner·유형·언어의 평가만 제한된 최근 문맥에 포함한다.
        // 정책을 알 수 없는 legacy 결과를 현재 점수 평균에 섞지 않는다.
        val validSnapshot = CustomFunction<String>(
            "IF", TextColumnType(), CustomFunction<Boolean>("JSON_VALID", BooleanColumnType(), Sets.snapshotJson),
            Sets.snapshotJson, stringLiteral("{}"),
        )
        val snapshotLanguage = CustomFunction<String>(
            "JSON_UNQUOTE", TextColumnType(),
            CustomFunction<String>(
                "JSON_EXTRACT", TextColumnType(), validSnapshot, stringLiteral("$.learningLanguage"),
            ),
        )

        // 유효한 JSON에서 찾은 학습 언어를 기준으로 세트까지 조인하며 사용자 조건을 모든 저장소 관계에 적용한다.
        return Evaluations.join(Answers, JoinType.INNER, Evaluations.answerId, Answers.id)
            .join(Items, JoinType.INNER, Answers.dailyItemId, Items.id)
            .join(Sets, JoinType.INNER, Items.dailySetId, Sets.id)
            .selectAll().where {
                (Evaluations.userId eq userId) and (Evaluations.evaluationContext eq "DAILY") and
                    (Evaluations.status eq WritingEvaluationStatus.SUCCESS.name) and
                    (Answers.userId eq userId) and (Items.userId eq userId) and (Sets.userId eq userId) and
                    (Sets.writingType eq writingType.name) and (snapshotLanguage eq learningLanguage) and
                    (Evaluations.scoringPolicyVersion eq WritingScoring.policyVersion) and
                    (Evaluations.evaluationRubricVersion eq WritingScoring.rubricVersion)
            }.orderBy(Evaluations.evaluatedAt to SortOrder.DESC, Evaluations.id to SortOrder.DESC).limit(20).map {
            WritingRecentScore(
                it[Evaluations.overallScore], it[Evaluations.meaningScore],
                it[Evaluations.grammarScore], it[Evaluations.vocabularyScore],
                it[Evaluations.naturalnessScore], it[Evaluations.expressionScore],
            )
        }
    }

    /** 임대가 없거나 만료된 대기 평가만 ID 순서로 반환한다. 한도는 1~100이며 실제 선점은 별도의 쓰기에서 결정한다. */
    override fun recoverable(nowUtc: LocalDateTime, limit: Int): List<WritingEvaluationJob> {
        requireTransaction()
        require(limit in 1..100)

        // 상태와 임대 조건을 읽는 시점부터 적용하고 worker는 이를 선점 쿼리에서 다시 검사한다.
        return Evaluations.selectAll()
            .where {
                (Evaluations.status eq WritingEvaluationStatus.PENDING.name) and
                    ((Evaluations.evaluationLeaseUntil.isNull()) or (Evaluations.evaluationLeaseUntil lessEq nowUtc))
            }
            .orderBy(Evaluations.id)
            .limit(limit)
            .map { WritingEvaluationJob(it[Evaluations.answerId], it[Evaluations.userId]) }
    }

    /** 사용자의 대기 답안이 현재 선점 가능하면 지정 토큰과 만료 시각을 건다. 갱신 행이 한 개일 때만 true다. */
    override fun claim(
        userId: Long,
        answerId: Long,
        token: String,
        nowUtc: LocalDateTime,
        leaseUntil: LocalDateTime,
    ): Boolean {
        requireTransaction()

        // 회수 조회 이후 다른 worker가 선점했을 수도 있으므로 조건과 토큰 저장을 한 UPDATE에 넣는다.
        return Evaluations.update(
            {
                (Evaluations.answerId eq answerId) and (Evaluations.userId eq userId) and
                    (Evaluations.status eq WritingEvaluationStatus.PENDING.name) and
                    ((Evaluations.evaluationLeaseUntil.isNull()) or (Evaluations.evaluationLeaseUntil lessEq nowUtc))
            },
        ) {
            it[evaluationToken] = token
            it[evaluationLeaseUntil] = leaseUntil
            it[updatedAt] = nowUtc
        } == 1
    }

    override fun fail(userId: Long, answerId: Long, token: String, code: String, nowUtc: LocalDateTime): Boolean {
        requireTransaction()
        return Evaluations.update({ owned(userId, answerId, token) }) {
            it[status] = WritingEvaluationStatus.FAILED.name
            it[failureMessage] = code
            it[evaluationToken] = null
            it[evaluationLeaseUntil] = null
            it[updatedAt] = nowUtc
        } == 1
    }

    /** 소유 사용자·답안·토큰이 일치하는 대기 평가에 성공 결과와 산출 버전을 저장한다. 경합으로 바뀐 행은 false다. */
    override fun succeed(
        userId: Long,
        answerId: Long,
        token: String,
        result: WritingEvaluationResult,
        nowUtc: LocalDateTime,
    ): Boolean {
        requireTransaction()
        val p = result.payload
        val s = result.scores
        return Evaluations.update({ owned(userId, answerId, token) }) {
            it[status] = WritingEvaluationStatus.SUCCESS.name
            it[overallScore] = s.overall
            it[meaningScore] = s.meaning
            it[grammarScore] = s.grammar
            it[vocabularyScore] = s.vocabulary
            it[naturalnessScore] = s.naturalness
            it[expressionScore] = s.expression

            // 점수와 사용자에게 보여줄 구조화 근거의 JSON을 같은 행에 저장한다.
            it[strengthsJson] = p["strengths"]?.toString() ?: "[]"
            it[weaknessesJson] = p["weaknesses"]?.toString() ?: "[]"
            it[correctionsJson] = p["corrections"]?.toString() ?: "[]"
            it[recommendedAnswersJson] = p.getValue("recommendedAnswers").toString()
            it[explanationJson] = p.getValue("explanation").toString()
            it[profileSignalsJson] = p.getValue("profileSignals").toString()

            // 계산 버전과 평가 시각을 먼저 기록하고 성공한 평가의 실패 메시지와 임대 상태는 비운다.
            it[evaluationRubricVersion] = WritingScoring.rubricVersion
            it[scoringPolicyVersion] = WritingScoring.policyVersion
            it[promptVersion] = WritingEvaluationAssets.promptVersion
            it[evaluatedAt] = nowUtc
            it[failureMessage] = null
            it[evaluationToken] = null
            it[evaluationLeaseUntil] = null
            it[updatedAt] = nowUtc
        } == 1
    }

    override fun hasPendingForSet(userId: Long, setId: Long): Boolean {
        requireTransaction()
        return !Evaluations.join(Answers, JoinType.INNER, Evaluations.answerId, Answers.id)
            .join(Items, JoinType.INNER, Answers.dailyItemId, Items.id)
            .selectAll().where {
                (Items.dailySetId eq setId) and (Items.userId eq userId) and
                    (Answers.userId eq userId) and (Evaluations.userId eq userId) and
                    (Evaluations.status eq WritingEvaluationStatus.PENDING.name)
            }.limit(1).empty()
    }

    override fun hasSuccessfulForItem(userId: Long, itemId: Long): Boolean {
        requireTransaction()
        val answerIds = Answers.selectAll().where { (Answers.userId eq userId) and (Answers.dailyItemId eq itemId) }
            .map { it[Answers.id] }
        if (answerIds.isEmpty()) return false
        return !Evaluations.selectAll().where {
            (Evaluations.userId eq userId) and (Evaluations.answerId inList answerIds) and
                (Evaluations.status eq WritingEvaluationStatus.SUCCESS.name)
        }.limit(1).empty()
    }

    private fun owned(userId: Long, answerId: Long, token: String): Op<Boolean> =
        (Evaluations.answerId eq answerId) and (Evaluations.userId eq userId) and
            (Evaluations.status eq WritingEvaluationStatus.PENDING.name) and (Evaluations.evaluationToken eq token)
}
