package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.levelInvalid
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.levelNotFound
import jp.co.translacat.languagelearning.features.leveltest.domain.model.*
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelTestRules
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelSelfSelectionPolicy
import jp.co.translacat.languagelearning.features.leveltest.domain.repository.LevelTestRepository
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import java.time.Duration
import java.time.LocalDateTime
import java.util.*

internal data class LevelStatus(
    val baseline: LevelBaseline?, val initialCompleted: Boolean, val recheckRecommended: Boolean,
    val active: LevelSession?, val selfSelectionAvailable: Boolean,
)

internal data class LevelItemHistory(
    val item: LevelItem, val response: LevelSubmission?, val evaluation: LevelEvaluationData?,
)

internal data class LevelHistoryDetail(val session: LevelSession, val items: List<LevelItemHistory>)

internal class LevelSessionService(
    private val work: LevelTestUnitOfWork, private val context: LevelTestContextProvider,
) {
    /** 현재 언어쌍의 실측 테스트를 시작한다. 동일 키나 진행 중인 세션은 재사용하며 직접 선택·일일 한도 위반은 거절한다. */
    suspend fun start(userId: Long, type: LevelTestSessionType?, idempotencyKey: String?): LevelSession {
        if (type == LevelTestSessionType.SELF_SELECTED) levelInvalid("직접 선택 전용 요청을 사용해 주세요.")
        val policy = context.current(userId)
        if (!policy.aiEvaluationEnabled) throw LevelTestException(
            "LANGUAGE_LEARNING_SETTING_INVALID", 400, "AI 평가가 비활성화되어 있습니다.",
        )
        val key = LevelTestRules.requireKey(idempotencyKey)
        return work.write(userId) {
            if (policy.originLanguage.isNullOrBlank() || policy.learningLanguage.isNullOrBlank()) {
                throw LevelTestException("LANGUAGE_LEARNING_SETTING_NOT_CONFIGURED", 400, "모국어와 학습 언어를 먼저 설정해 주세요.")
            }
            // 다른 언어의 과거 요청이나 진행 중 테스트를 현재 언어의 시작 결과로 반환하지 않는다.
            records.sessionByKey(userId, key)?.let {
                if (!it.matches(policy)) levelInvalid("현재 언어쌍에는 새로운 idempotencyKey가 필요합니다.")
                if (it.sessionType == LevelTestSessionType.SELF_SELECTED) {
                    levelInvalid("실측 테스트에는 새로운 idempotencyKey가 필요합니다.")
                }
                return@write it
            }

            // 중복 요청이 없는 경우에만 현재 언어의 테스트를 찾고, 일일 응시 한도에는 사용자의 모든 실측 세션을 확인한다.
            val allSessions = records.sessions(userId)
            val sessions = allSessions.filter { it.matches(policy) }
            sessions.firstOrNull { it.status in activeStatuses }?.let { return@write recover(records, it, nowUtc) }
            val requested = type ?: LevelTestSessionType.INITIAL
            val initialDone =
                sessions.any { it.isInitialPlacement() }
            if (requested == LevelTestSessionType.INITIAL && initialDone)
                levelInvalid("최초 레벨 테스트가 이미 완료되었습니다.")
            if (requested == LevelTestSessionType.RECHECK && !initialDone)
                levelInvalid("최초 레벨 테스트 완료 후 재측정할 수 있습니다.")
            val range = LevelTestRules.dayRange(nowUtc, policy.timezone)
            if (allSessions.any {
                it.sessionType != LevelTestSessionType.SELF_SELECTED &&
                    it.status == LevelTestSessionStatus.COMPLETED && it.completedAt != null &&
                    it.completedAt >= range.first && it.completedAt < range.second
            }) {
                throw LevelTestException("LEVEL_TEST_DAILY_LIMIT_REACHED", 409, "오늘의 공식 레벨 테스트가 이미 완료되었습니다.")
            }
            records.saveSession(
                LevelSession(
                    uid = UUID.randomUUID().toString(), userId = userId, sessionType = requested,
                    originLanguage = policy.originLanguage, learningLanguage = policy.learningLanguage,
                    timezone = policy.timezone,
                    currentComplexityBand = LevelTestRules.initialBand(
                        latestBaseline(sessions)?.score, requested == LevelTestSessionType.RECHECK,
                    ),
                    startedAt = nowUtc, lastActivityAt = nowUtc, idempotencyKey = key,
                ),
            )
        }
    }

    /** 직접 선택으로 현재 언어쌍의 최초 기준점을 설정한다. 동일 입력 재전송은 기존 결과를 반환하고 답변한 실측 세션이 있으면 거절한다. */
    suspend fun selfSelect(userId: Long, band: String?, idempotencyKey: String?): LevelSession {
        val selected = LevelSelfSelectionPolicy.selection(band)
        val key = LevelSelfSelectionPolicy.requireKey(idempotencyKey)
        val policy = context.current(userId)
        if (policy.originLanguage.isNullOrBlank() || policy.learningLanguage.isNullOrBlank()) {
            throw LevelTestException(
                "LANGUAGE_LEARNING_SETTING_NOT_CONFIGURED", 400, "모국어와 학습 언어를 먼저 설정해 주세요.",
            )
        }

        return work.write(userId) {
            // 같은 요청의 재전송은 원본을 반환한다. 다른 구간·언어·실측의 키는 재사용하지 않는다.
            records.sessionByKey(userId, key)?.let { existing ->
                if (!existing.matches(policy) || existing.sessionType != LevelTestSessionType.SELF_SELECTED ||
                    existing.baseLevelScore != selected.score
                ) levelInvalid("다른 초기 설정에는 새로운 idempotencyKey가 필요합니다.")
                return@write existing
            }
            val sessions = records.sessions(userId).filter { it.matches(policy) }
            if (sessions.any { it.status == LevelTestSessionStatus.COMPLETED }) {
                throw LevelTestException("LEVEL_TEST_ALREADY_INITIALIZED", 409, "이미 설정된 레벨은 재측정으로 변경해 주세요.")
            }
            val active = sessions.filter { it.status in activeStatuses }
            if (active.any { !it.canBeAbandonedForSelection(records) }) {
                throw LevelTestException("LEVEL_TEST_IN_PROGRESS", 409, "진행 중인 레벨 테스트를 먼저 완료해 주세요.")
            }

            // 문항과 이전 요청 키는 보존하고 활성 상태만 종료한다. 답변 저장도 같은 사용자 잠금을 사용한다.
            val now = nowUtc
            active.forEach { pending ->
                records.saveSession(
                    pending.copy(
                        status = LevelTestSessionStatus.ABANDONED, lastActivityAt = now,
                        operationToken = null, operationKind = null, leaseUntil = null,
                    ),
                )
            }

            // 실측 20문항을 만들지 않는다. 직접 선택은 0문항·모든 영역 동일 점수로 저장한다.
            val date = LevelTestRules.today(now, policy.timezone)
            val session = records.saveSession(
                LevelSession(
                    uid = UUID.randomUUID().toString(), userId = userId,
                    sessionType = LevelTestSessionType.SELF_SELECTED, status = LevelTestSessionStatus.COMPLETED,
                    originLanguage = policy.originLanguage, learningLanguage = policy.learningLanguage,
                    timezone = policy.timezone, currentQuestionNumber = 0, currentComplexityBand = selected.band,
                    baseLevelScore = selected.score, proficiencyBand = LevelTestRules.band(selected.score),
                    domainScores = LevelTestDomain.entries.associateWith { selected.score },
                    startedAt = now, lastActivityAt = now, completedAt = now, completedDate = date,
                    idempotencyKey = key,
                ),
            )

            // 완료 세션을 먼저 저장해 학습 기준이 그 세션의 ID와 완료 시각을 그대로 참조하게 한다.
            records.saveBaseline(
                LevelBaseline(userId, session.id, session.uid, session.sessionType, selected.score,
                    checkNotNull(session.proficiencyBand), date, now, now),
            )
            session
        }
    }

    /** 현재 언어쌍의 기준점과 진행 세션·재측정 안내를 반환한다. 임대 만료를 반영한 뒤 직접 선택 가능 여부를 판단한다. */
    suspend fun status(userId: Long): LevelStatus {
        val policy = context.current(userId)
        return work.write(userId) {
            // 사용자 단일 baseline 행이 다른 언어로 갱신되어도 세션 원본으로 현재 언어의 기준을 복원한다.
            val all = records.sessions(userId).filter { it.matches(policy) }
            val baseline = latestBaseline(all)
            val active = all.filter { it.status in activeStatuses }
                .map { recover(records, it, nowUtc) }

            // 기준점과 복구된 활성 상태가 모두 준비된 후 화면에서 사용할 선택 가능 조건을 조립한다.
            LevelStatus(
                baseline,
                all.any { it.isInitialPlacement() },
                baseline != null && Duration.between(baseline.completedAt, nowUtc).toDays() >= 30,
                active.firstOrNull(),
                selfSelectionAvailable = !policy.originLanguage.isNullOrBlank() &&
                    !policy.learningLanguage.isNullOrBlank() &&
                    all.none { it.status == LevelTestSessionStatus.COMPLETED } &&
                    active.all { it.canBeAbandonedForSelection(records) },
            )
        }
    }

    suspend fun session(userId: Long, id: Long): LevelSession =
        work.write(userId) { recover(records, owned(records, userId, id), nowUtc) }

    suspend fun baseline(userId: Long): LevelBaseline? {
        val policy = context.current(userId)
        return work.write(userId) { latestBaseline(records.sessions(userId).filter { it.matches(policy) }) }
    }

    // 과거 원문 이력은 언어를 바꿔도 보존한다. 현재 레벨은 status/baseline 경계에서만 제공한다.
    suspend fun history(userId: Long): List<LevelSession> =
        work.write(userId) { records.sessions(userId).filter { it.status == LevelTestSessionStatus.COMPLETED } }

    /** 완료된 본인 테스트의 문항·제출 원문·저장 평가를 반환한다. 진행 중이거나 타인 소유이면 조회 오류다. */
    suspend fun detail(userId: Long, sessionId: Long): LevelHistoryDetail = work.write(userId) {
        val session = owned(records, userId, sessionId)
        if (session.status != LevelTestSessionStatus.COMPLETED) levelNotFound()

        // 완료된 세션에 속한 제출만 찾아 각 문항과 해당 평가 결과를 연결한다.
        LevelHistoryDetail(
            session,
            records.items(session.id).map { item ->
                val response = records.submission(item.id)
                LevelItemHistory(item, response, response?.let { records.evaluation(it.id)?.data })
            },
        )
    }

    companion object {
        val activeStatuses = setOf(LevelTestSessionStatus.IN_PROGRESS, LevelTestSessionStatus.EVALUATING)

        // 문항 생성은 답변이 아니다. 평가 실패로 첫 문항에 남은 답변도 제출로 판단한다.
        private fun LevelSession.canBeAbandonedForSelection(records: LevelTestRepository): Boolean =
            sessionType == LevelTestSessionType.INITIAL &&
                status == LevelTestSessionStatus.IN_PROGRESS &&
                currentQuestionNumber == 1 &&
                records.itemAt(id, currentQuestionNumber)?.let { records.submission(it.id) == null } != false

        // 직접 선택도 학습 시작 기준점이지만 실측 응시 이력과는 유형으로 구분한다.
        private fun LevelSession.isInitialPlacement(): Boolean = status == LevelTestSessionStatus.COMPLETED &&
            sessionType in setOf(LevelTestSessionType.INITIAL, LevelTestSessionType.SELF_SELECTED)

        private fun LevelSession.matches(policy: LevelTestContext): Boolean =
            ConfiguredLanguagePair(originLanguage, learningLanguage).matches(policy.originLanguage, policy.learningLanguage)

        /** 완료된 세션 중 점수·등급·일자와 완료 시각이 모두 있는 최신 기록을 기준점으로 반환한다. */
        private fun latestBaseline(sessions: List<LevelSession>): LevelBaseline? = sessions
            .filter { it.status == LevelTestSessionStatus.COMPLETED }
            .sortedByDescending { it.completedAt }
            .firstNotNullOfOrNull { session ->
                val score = session.baseLevelScore
                val band = session.proficiencyBand
                val date = session.completedDate
                val completed = session.completedAt
                if (score == null || band == null || date == null || completed == null) null
                else LevelBaseline(session.userId, session.id, session.uid, session.sessionType,
                    score, band, date, session.startedAt, completed)
            }

        fun owned(records: LevelTestRepository, userId: Long, id: Long): LevelSession =
            records.session(id)?.takeIf { it.userId == userId } ?: levelNotFound()

        /** 만료된 활성 작업을 진행 상태로 되돌린다. 평가 작업이면 현재 문항의 평가 실패를 먼저 저장하고 임대를 해제한다. */
        fun recover(records: LevelTestRepository, value: LevelSession, now: LocalDateTime): LevelSession {
            if (
                value.status !in activeStatuses ||
                value.operationToken == null ||
                value.leaseUntil == null ||
                value.leaseUntil > now
            ) return value

            // 평가 문항 상태를 먼저 실패로 남겨 임대 해제 후 재시도할 항목이 명확하게 보이도록 한다.
            if (value.operationKind == "EVALUATE") {
                records.itemAt(value.id, value.currentQuestionNumber)
                    ?.let { records.saveItem(it.copy(status = LevelTestItemStatus.EVALUATION_FAILED)) }
            }

            // 더 이상 현재 작업으로 인정되지 않도록 토큰과 만료 시각을 함께 지운다.
            return records.saveSession(
                value.copy(
                    status = LevelTestSessionStatus.IN_PROGRESS, operationToken = null, operationKind = null,
                    leaseUntil = null, lastActivityAt = now,
                ),
            )
        }
    }
}
