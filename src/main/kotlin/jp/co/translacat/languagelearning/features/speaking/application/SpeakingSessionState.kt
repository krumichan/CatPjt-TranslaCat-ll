package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.growth.application.GrowthProjector
import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthActivity
import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthChange
import jp.co.translacat.languagelearning.features.speaking.domain.*
import kotlinx.serialization.json.*

internal class SpeakingSessionState(private val work: SpeakingUnitOfWork) {
    suspend fun complete(userId: Long, sessionId: Long, skipEvaluation: Boolean = false): SpeakingSessionRecord =
        work.write(userId) {
            val session = records.session(userId, sessionId) ?: throw SpeakingFailure("SESSION_NOT_FOUND")
            completeSpeaking(session, skipEvaluation)
        }

    /** 사용자 소유 낭독 문항의 평가 제출을 저장한다. 같은 문항을 다시 호출하면 이미 저장된 결과를 반환한다.
     * 미완료 앞 문항, 제출 요건 미달, 지원하지 않는 모드 또는 만료된 세션은 거절한다.
     */
    suspend fun submitProblem(userId: Long, sessionId: Long, problemIndex: Int): SpeakingResultRecord =
        work.write(userId) {
            // 제출 응답 유실은 완료 후에도 재조회할 수 있지만 새 문제는 활성 세션에서만 제출한다.
            val stored = records.session(userId, sessionId) ?: throw SpeakingFailure("SESSION_NOT_FOUND")
            val problemCount = stored.snapshot.readAloudProblemCount
            if (stored.snapshot.practiceMode != SpeakingPracticeMode.READ_ALOUD || problemIndex !in 1..problemCount) throw SpeakingFailure(
                "EVALUATION_FAILED",
            )
            records.result(sessionId, problemIndex)?.let { return@write it }
            val session = stored.expireIfNeeded(nowUtc)
            if (session != stored) records.saveSession(session)
            if (!session.active) throw SpeakingFailure("SESSION_NOT_ACTIVE")

            // 기존 제출의 재조회가 아닌 경우에만 앞 문항과 유효한 녹음을 확인해 다음 문항으로 건너뛰지 않게 한다.
            val submitted = records.results(sessionId).filter { it.problemIndex > 0 }
            if (submitted.count { it.problemIndex < problemIndex } != problemIndex - 1) throw SpeakingFailure(
                "EVALUATION_FAILED",
            )
            val attempts = records.turns(sessionId).filter { it.problemIndex == problemIndex }
            val included = attempts.filterNot { it.excludedFromEvaluation }
            if (included.size !in 2..3 || included.count { !it.content.transcript.isNullOrBlank() }
                    .toDouble() / included.size < .80) {
                throw SpeakingFailure("EVALUATION_FAILED")
            }
            if (problemIndex < problemCount &&
                attempts.none { !it.content.assistantText.isNullOrBlank() }
            ) throw SpeakingFailure(
                "EVALUATION_FAILED",
            )

            // 문제 결과의 제출 상태와 immutable 요청을 함께 기록해 이후 녹음 교체를 막는다.
            val enabled = session.snapshot.policy.speakingEvaluationEnabled
            val response = buildJsonObject {
                put("problemIndex", problemIndex)
                put("attemptCount", included.size)
                put("submittedAt", nowUtc.toString())
                put("evaluatedAt", if (enabled) JsonNull else JsonPrimitive(nowUtc.toString()))
                put("manualRetryCount", 0)
                put("manualRetryLimit", session.snapshot.policy.manualRetryLimitPerStage.coerceAtLeast(0))
            }
            records.saveResult(
                SpeakingResultRecord(
                    sessionId, problemIndex, session.snapshot.resultKind,
                    if (enabled) "PENDING" else "NOT_REQUESTED", response, nowUtc,
                ),
            )
            if (enabled) enqueueSpeaking(session, problemIndex, speakingEvaluationRequest(session, problemIndex))
            if (problemIndex == problemCount && submitted.map { it.problemIndex }.toSet().size == problemCount - 1) completeSpeaking(
                session, false,
            )
            checkNotNull(records.result(sessionId, problemIndex))
        }

    /** 만료 후보를 한 차례 스캔해 실제로 만료 상태가 저장된 세션의 수를 반환한다. */
    suspend fun expireDue(): Int {
        val due = work.read { records.expirable(nowUtc, 100) }

        // 후보를 읽던 시각과 저장 시각 사이에 사용자가 다시 접근할 수 있어 사용자 잠금 안에서 만료를 재검사한다.
        var count = 0
        for ((userId, sessionId) in due) {
            if (work.write(userId) {
                    val stored = records.session(userId, sessionId) ?: return@write false
                    val expired = stored.expireIfNeeded(nowUtc)
                    if (expired == stored) return@write false
                    records.saveSession(expired)
                    true
                }) count++
        }
        return count
    }
}

/** 현재 트랜잭션에서 활성 세션을 완료하고 학습 이력과 평가 작업을 기록한다.
 * 완료된 세션은 그대로 반환하며, 현재 평가 정책에서 건너뛸 수 없는 요청은 거절한다.
 */
private fun SpeakingTransaction.completeSpeaking(session: SpeakingSessionRecord, skip: Boolean): SpeakingSessionRecord {
    if (session.completedAt != null && session.status != SpeakingSessionStatus.EXPIRED) return session
    if (!session.active) throw SpeakingFailure("SESSION_NOT_ACTIVE")

    // 활성 상태를 확인한 뒤 모드별 요건으로 평가 생략을 허용할지 판정한다.
    val eligibility = SpeakingPolicy.completionEligibility(
        session.snapshot.practiceMode,
        records.turns(session.id).map { it.completionEvidence() },
    )
    val coaching = session.snapshot.resultKind == SpeakingResultKind.SESSION_COACHING
    val enabled = session.snapshot.policy.speakingEvaluationEnabled
    if (skip && enabled && (coaching || eligibility.eligibleBeforeAi)) throw SpeakingFailure(
        "SPEAKING_EVALUATION_SKIP_NOT_ALLOWED",
    )

    // 원본처럼 코칭은 공식 평가 상태로 표시하지 않고, 세션 완료·Activity·평가 intent만 원자적으로 저장한다.
    // 자동 계획의 단일 음독은 위에서 문제 평가를 예약했다. 전체 세션 평가가 같은 시도를 중복 처리하지 않는다.
    val plannedReadAloud = session.snapshot.practiceMode == SpeakingPracticeMode.READ_ALOUD &&
        session.snapshot.plannedDifficulty != null
    val requested = enabled && !skip && !plannedReadAloud
    val complete = records.saveSession(
        session.copy(
            status = SpeakingSessionStatus.COMPLETED,
            evaluationStatus = if (requested && !coaching) SpeakingEvaluationStatus.PENDING else SpeakingEvaluationStatus.NOT_REQUESTED,
            completedAt = nowUtc, lastActivityAt = nowUtc,
        ),
    )

    // 같은 시각에 저장한 세션의 상태와 이력 식별자로 평가 작업을 연결한다.
    recordSpeakingActivity(complete, if (requested && !coaching) "EVALUATING" else "COMPLETED", skip)
    if (requested) enqueueSpeaking(complete, 0, speakingEvaluationRequest(complete, 0))
    return complete
}

/** 말하기 세션의 고정 참조에 학습 활동을 작성하거나 갱신한다. 기존 생성 시각과 ID를 보존한다. */
internal fun SpeakingTransaction.recordSpeakingActivity(
    session: SpeakingSessionRecord, status: String, skip: Boolean = false,
) {
    val snapshot = session.snapshot
    val metadata = buildJsonObject {
        put("topicCategory", snapshot.topicCategory)
        put("conversationStartMode", snapshot.conversationStartMode.name)
        put("resolvedStartMode", snapshot.resolvedStartMode.name)
        put("correctionMode", snapshot.correctionMode.name)
        put("selectedKeywords", JsonArray(snapshot.selectedKeywords).toString())
        put("evaluationSkipped", skip)
        put("resultKind", snapshot.resultKind.name)
        put("resultPolicyVersion", snapshot.resultPolicyVersion)
    }

    // 세션 스냅샷에서 메타데이터를 구성한 다음, 기존 활동을 찾아 동일 세션의 완료와 평가가 새 행을 만들지 않게 한다.
    val old = growth.activity(session.userId, "SPEAKING", "ll-speaking-${session.id}")
    GrowthProjector(growth).apply(
        session.userId,
        GrowthChange.ActivityRecorded(
            GrowthActivity(
                id = old?.id ?: 0, userId = session.userId, source = "SPEAKING",
                referenceId = "ll-speaking-${session.id}",
                learningDate = session.learningDate, title = snapshot.topicTitle,
                durationSeconds = session.totalDurationSeconds.coerceAtLeast(0),
                status = status, startedAt = session.startedAt, completedAt = session.completedAt,
                metadataJson = metadata.toString(),
                createdAt = old?.createdAt ?: nowUtc, updatedAt = nowUtc,
            ),
            null,
        ),
        nowUtc,
    )
}
