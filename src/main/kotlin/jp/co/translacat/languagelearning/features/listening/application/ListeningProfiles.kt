package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningProfilePolicy
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.util.*

internal object ListeningProfiles {
    private val targets = mapOf(
        "LISTENING_RECOGNITION" to ("LISTENING" to "DICTATION"), "VOCABULARY" to ("LISTENING" to "DICTATION"),
        "ORTHOGRAPHY" to ("WRITING" to "DAILY_WRITING"), "MEANING" to ("LISTENING" to "INTERPRETATION"),
        "ORIGIN_NATURALNESS" to ("WRITING" to "DAILY_WRITING"),
        "PRONUNCIATION" to ("LISTENING" to "REPEAT_AFTER_AUDIO"),
        "FLUENCY" to ("LISTENING" to "REPEAT_AFTER_AUDIO"), "SPOKEN_EXPRESSION" to ("SPEAKING" to "FREE_CONVERSATION"),
        "INTERACTION" to ("SPEAKING" to "ROLE_PLAY"), "WRITTEN_EXPRESSION" to ("WRITING" to "DAILY_WRITING"),
    )

    /** 제출 결과의 프로필 신호를 평가 ID별로 기록한다. 평가 자격을 충족한 공식 시도만 프로필 계산에 포함한다. */
    fun record(
        transaction: ListeningTransaction, set: ListeningSetState, attempt: ListeningAttemptState,
        response: ListeningResponseState, result: ListeningTaskResult, profileVersion: String,
    ) = with(transaction) {
        val reference = "${response.id}:${response.evaluationHistory.size}:listening-evaluation"
        val history = metricHistory(set.userId, set.learningLanguage)

        // 평가 가능한 공식 결과만 프로필에 적용하되 제외된 원본 신호도 이력에 남긴다.
        for (signal in result.profileSignals) {
            if (
                signal.metric !in ListeningProfilePolicy.metrics ||
                history.any { it.referenceEvaluationId == reference && it.metric == signal.metric }
            ) continue

            // 기존 기록이 없는 유효 지표인지 확인한 뒤 공식 시도·정답 공개·채점 상태와 신뢰도로 적용 여부를 정한다.
            val eligible =
                result.profileEligible && attempt.purpose == "OFFICIAL" && !attempt.answerRevealed && result.evaluable &&
                    signal.confidence >= .70 && signal.evidenceWeight > 0
            val rank = minOf(30, history.count { it.profileApplied && it.metric == signal.metric } + 1)
            saveMetricHistory(
                ListeningMetricHistoryState(
                    allocateId(), set.userId, set.learningLanguage, response.taskType,
                    signal.metric, signal.score, signal.confidence, ListeningProfilePolicy.recencyWeight(rank),
                    ListeningProfilePolicy.assistanceWeight(result.assistanceLevel), signal.evidenceWeight,
                    if (eligible) ListeningProfilePolicy.finalWeight(
                        rank, signal.confidence, result.assistanceLevel, signal.evidenceWeight,
                    ) else 0.0,
                    result.assistanceLevel, "LISTENING_ATTEMPT:${attempt.id}", reference, attempt.purpose == "OFFICIAL",
                    attempt.purpose == "PRACTICE", eligible, "listening-evaluation", profileVersion, nowUtc.toString(),
                ),
            )
        }
    }

    /** 시도당 독립성 지표를 한 번 기록한다. 같은 시도의 기존 독립성 근거가 있으면 그대로 둔다. */
    fun independence(
        transaction: ListeningTransaction, set: ListeningSetState, attempt: ListeningAttemptState, score: Double,
    ): Unit = with(transaction) {
        val reference = "LISTENING_ATTEMPT:${attempt.id}:INDEPENDENCE"
        val history = metricHistory(set.userId, set.learningLanguage)
        if (history.any { it.referenceEvaluationId == reference && it.metric == "LISTENING_INDEPENDENCE" }) return
        val rank = minOf(30, history.count { it.profileApplied && it.metric == "LISTENING_INDEPENDENCE" } + 1)
        saveMetricHistory(
            ListeningMetricHistoryState(
                allocateId(), set.userId, set.learningLanguage, null,
                "LISTENING_INDEPENDENCE", score, 1.0, ListeningProfilePolicy.recencyWeight(rank), 1.0, 1.0,
                ListeningProfilePolicy.finalWeight(rank, 1.0, "INDEPENDENT", 1.0), "INDEPENDENT",
                "LISTENING_ATTEMPT:${attempt.id}", reference, true, false, true, "listening-independence",
                "listening-profile", nowUtc.toString(),
            ),
        )
    }

    /** 받은 이력 순서대로 최근 근거를 선택해 지표별 점수·취약도·성장 여부를 반환한다. 작업 유형이 있으면 먼저 해당 유형으로 좁힌다. */
    fun profiles(
        history: List<ListeningMetricHistoryState>, task: ListeningTaskType? = null,
    ): List<ListeningMetricProfile> =
        ListeningProfilePolicy.metrics.map { metric ->
            // 기존 query의 최근 30행 제한을 활동 중복 제거보다 먼저 적용한다.
            val signals =
                history.filter { it.profileApplied && it.metric == metric && (task == null || it.taskType == task) }
                    .take(30)
                    .map {
                        ListeningProfilePolicy.Signal(
                            it.referenceActivityId, it.rawScore, it.confidence, it.assistanceLevel,
                            it.evidenceWeight, it.official, it.practice, !it.profileApplied,
                            LocalDateTime.parse(it.createdAt),
                        )
                    }

            // 선택된 신호를 같은 입력으로 집계한다. 성장 판정에는 먼저 계산한 취약도의 상태를 전달한다.
            val aggregate = ListeningProfilePolicy.aggregate(signals)
            val weakness = ListeningProfilePolicy.weakness(signals)
            val growth = ListeningProfilePolicy.growth(signals, weakness.state in setOf("ACTIVE", "IMPROVING"))
            ListeningMetricProfile(
                metric, aggregate.score, aggregate.sampleCount, aggregate.confidence, weakness.state, growth.active,
                growth.delta,
            )
        }

    /** 사용자·언어의 최근 활동 가중치와 추천을 갱신한다. 해제한 추천은 다시 열지 않고 설명 작업은 같은 키로 한 번만 등록한다. */
    fun recalculate(transaction: ListeningTransaction, userId: Long, language: String) = with(transaction) {
        val history = metricHistory(userId, language)

        // 같은 활동의 최신 근거 하나만 최근 30개 가중치에 포함하고 오래된 중복은 0으로 둔다.
        for (metric in ListeningProfilePolicy.metrics) {
            val activities = mutableSetOf<String>()
            var rank = 0
            history.filter { it.profileApplied && it.metric == metric }.forEach { row ->
                val usable = activities.add(row.referenceActivityId) && rank < 30
                if (usable) rank++
                saveMetricHistory(
                    row.copy(
                        recencyWeight = if (usable) ListeningProfilePolicy.recencyWeight(rank) else 0.0,
                        finalWeight = if (usable) ListeningProfilePolicy.finalWeight(
                            rank, row.confidence, row.assistanceLevel, row.evidenceWeight,
                        ) else 0.0,
                    ),
                )
            }
        }

        // 가중치를 갱신한 뒤 지표 규칙으로 추천할 취약점 둘을 고른다. 이전 활성 추천은 만료되거나 새 대상에서 빠지면 닫는다.
        val weak = profiles(history).filter { it.weaknessState == "ACTIVE" && it.metric in targets }
            .sortedBy { it.score ?: 101.0 }
            .take(2)
        val selected = weak.map { it.metric }.toSet()
        val existing = recommendations(userId, language)
        existing.filter { it.status == "ACTIVE" }.forEach { row ->
            val status = when {
                LocalDateTime.parse(
                    row.expiresAt,
                ) < nowUtc -> "EXPIRED"; row.targetMetric !in selected -> "RESOLVED"; else -> row.status
            }
            if (status != row.status) saveRecommendation(row.copy(status = status))
        }

        // 추천 결정은 서버 규칙으로 고정한다. 해제한 추천은 재활성화하지 않는다.
        weak.forEachIndexed { index, profile ->
            val prior =
                existing.singleOrNull { it.targetMetric == profile.metric && it.calculationVersion == "listening-recommendation" }
            if (prior?.status == "DISMISSED") return@forEachIndexed
            val target = targets.getValue(profile.metric)
            val reason = "${profile.metric} 최근 근거가 약점 기준(<65)에 해당합니다."
            val value = prior?.copy(
                status = "ACTIVE", priority = index + 1, expiresAt = nowUtc.plusDays(7).toString(),
                reason = if (prior.explanationVersion == null) reason else prior.reason,
            )
                ?: ListeningRecommendationState(
                    allocateId(), userId, language, profile.metric, target.first, target.second,
                    reason, index + 1, nowUtc.plusDays(7).toString(), nowUtc.toString(),
                )
            saveRecommendation(value)
            val explanationKey = "listening:recommendation:${value.id}:explanation:listening-recommendation"
            if (jobForKey(userId, explanationKey) != null) return@forEachIndexed
            enqueue(
                userId, value.id, "EXPLANATION", explanationKey,
                buildJsonObject {
                    put("learningLanguage", language)
                    put("evidenceCount", profile.sampleCount)
                    put("recentAverage", profile.score ?: 0.0)
                    put("sources", buildJsonArray { add("LISTENING") })
                },
            )
        }
    }
}

internal class ListeningProfileWorker(private val work: ListeningUnitOfWork) {
    /** PROFILE 작업만 선점해 해당 오디오 세션의 학습 언어 프로필을 다시 계산한다. 갱신과 작업 완료는 같은 트랜잭션이다. */
    suspend fun process(pending: ListeningJob) {
        require(pending.type == "PROFILE")
        work.write(pending.userId) {
            val claim =
                claim(pending.userId, pending.id, UUID.randomUUID().toString(), nowUtc.plusMinutes(5)) ?: return@write
            val session = checkNotNull(session(claim.userId, claim.aggregateId))
            val set = checkNotNull(set(claim.userId, session.setId))

            // 순수 DB 재계산과 outbox 완료를 같은 잠금·transaction에서 실행한다.
            ListeningProfiles.recalculate(this, claim.userId, set.learningLanguage)
            check(finish(claim))
        }
    }
}
