package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingResultKind
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingResultRecord
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingSessionRecord
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingSessionStatus
import jp.co.translacat.languagelearning.features.writing.application.WritingReportQueries
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.LocalDateTime

/** 공통 화면은 원본 평가 사실과 기존 집계 결과를 읽으며 Core 저장소를 다시 조회하지 않는다. */
internal class SpeakingReportService(
    private val work: SpeakingUnitOfWork,
    private val settings: SettingsServiceOperations,
    private val reads: SpeakingReadService,
    private val evaluationView: suspend (Long, Long) -> JsonElement,
    private val writing: WritingReportQueries,
) {
    /** 사용자의 말하기 기간 통계와 최근 평가 근거를 읽어 반환한다.
     * 날짜가 없으면 현지 학습일 기준 최근 30일을 사용한다. 기간이 역순이면 거절하고, 선택 언어 쌍이 있으면 저장 세션에서 비교한다.
     */
    suspend fun report(
        userId: Long, from: LocalDate?, to: LocalDate?, languagePair: ConfiguredLanguagePair? = null,
    ): JsonObject {
        val current = settings.userSnapshot(userId)
        val today = current.learningDate
        val start = from ?: today.minusDays(29)
        val end = to ?: today
        require(!end.isBefore(start))

        // MySQL DATE 범위 전체에서 원본 평가를 읽는다. 기간은 화면 통계에만 적용한다.
        return work.read {
            // 현재 언어 통계와 전체 이력을 분리하며 snapshot의 언어만 근거로 사용한다.
            val all = records.sessions(userId, firstDate, lastDate).filter {
                languagePair == null || languagePair.matches(it.snapshot.originLanguage, it.snapshot.learningLanguage)
            }

            // 조회 기간은 집계에만 적용한다. 오늘 완료와 교차 학습의 최근 근거는 선택 기간 때문에 빠지지 않아야 한다.
            val selected = all.filter { it.learningDate in start..end }
            val todayCompleted = all.filter { it.learningDate == today && completed(it) }
            val facts = all.mapNotNull { session -> evaluationFact(session) }
            val ranged = facts.filter {
                it.session.learningDate in start..end && it.result.response.number(
                    "overallScore",
                ) != null
            }

            // 점수가 저장된 기간의 평가만 평균에 사용하고, 목표 계산은 오늘의 완료 시간에서 독립적으로 구한다.
            val minutes = round(todayCompleted.sumOf { it.totalDurationSeconds } / 60.0)
            val goal = current.result.settings.dailySpeakingGoalMinutes
            val metrics = ranged.flatMap { it.result.response.rows("metrics") }.map { it.jsonObject }

            buildJsonObject {
                put(
                    "today",
                    buildJsonObject {
                        put("completedSessions", todayCompleted.size)
                        put("completedMinutes", minutes)
                        put("goalMinutes", goal)
                        put(
                            "status",
                            if (minutes >= goal) "COMPLETED" else if (minutes > 0) "IN_PROGRESS" else "NOT_STARTED",
                        )
                    },
                )
                put(
                    "summary",
                    buildJsonObject {
                        put("sessions", selected.count(::completed))
                        put(
                            "totalMinutes",
                            round(
                                selected.filter { it.status != SpeakingSessionStatus.EXPIRED }
                                    .sumOf { it.totalDurationSeconds } / 60.0,
                            ),
                        )
                        put("overallAverage", average(ranged.mapNotNull { it.result.response.number("overallScore") }))
                        for ((key, type) in listOf(
                            "fluencyAverage" to "FLUENCY", "pronunciationAverage" to "PRONUNCIATION",
                            "interactionAverage" to "INTERACTION",
                        )) {
                            put(
                                key,
                                average(
                                    metrics.filter { it.text("type") == type && it.text("state") == "EVALUATED" }
                                        .mapNotNull { it.number("score") },
                                ),
                            )
                        }
                        put("collectingData", ranged.size < 3)
                    },
                )
                put(
                    "completedDates",
                    JsonArray(
                        selected.filter(::completed)
                            .map { it.learningDate }
                            .distinct()
                            .map { JsonPrimitive(it.toString()) },
                    ),
                )
                put(
                    "history",
                    JsonArray(
                        selected.map { session ->
                            val result = records.result(session.id, 0)
                                ?.takeIf { it.resultKind == SpeakingResultKind.SCORED_EVALUATION }
                            buildJsonObject {
                                put("activityId", "SPEAKING:${LearningPublicId.encode(session.id)}")
                                put("source", "SPEAKING")
                                put("learningDate", session.learningDate.toString())
                                put("originLanguage", ConfiguredLanguagePair.knownLanguage(session.snapshot.originLanguage))
                                put("learningLanguage", ConfiguredLanguagePair.knownLanguage(session.snapshot.learningLanguage))
                                put("title", session.snapshot.topicTitle)
                                put("topic", session.snapshot.topicCategory)
                                put("durationSeconds", session.totalDurationSeconds)
                                put("overallScore", result?.response?.get("overallScore") ?: JsonNull)
                                put("completionStatus", session.status.name)
                                put(
                                    "evaluationStatus",
                                    if (session.snapshot.resultKind == SpeakingResultKind.SESSION_COACHING)
                                        records.job(session.id, 0)?.status?.name
                                            ?: "NOT_REQUESTED" else session.evaluationStatus.name,
                                )
                            }
                        },
                    ),
                )

                // 최근 통합 근거는 기간 제한 없이 원래 평가 시각·신뢰도·도움·validity를 전달한다.
                put(
                    "evaluations",
                    JsonArray(
                        facts.sortedByDescending { it.result.updatedAt }.map { fact ->
                            buildJsonObject {
                                put("sessionId", LearningPublicId.encode(fact.session.id))
                                put("learningDate", fact.session.learningDate.toString())
                                put("evaluatedAt", fact.result.updatedAt.toString())
                                put("status", fact.result.status)
                                put("overallScore", fact.result.response["overallScore"] ?: JsonNull)
                                put("evaluationConfidence", fact.result.response["evaluationConfidence"] ?: JsonNull)
                                put("profileSignalsJson", fact.result.response["profileSignals"]?.toString() ?: "[]")
                                put("eligibilityJson", fact.result.response["eligibility"]?.toString() ?: "{}")
                                put("assistanceUsage", JsonArray(fact.assistance.map(::JsonPrimitive)))
                                put("metrics", fact.result.response["metrics"] ?: JsonArray(emptyList()))
                            }
                        },
                    ),
                )
            }
        }
    }

    /** 소유한 세션의 대화 이력과 코칭 결과를 읽는다. 점수형 평가가 존재하는 경우에만 점수 응답을 조회한다. */
    suspend fun history(userId: Long, sessionId: Long): JsonObject {
        // 원본 이력 조회는 상태를 변경하지 않으며 미평가 결과는 오류 대신 null로 반환한다.
        val detail = reads.historyPayload(userId, sessionId)

        // 먼저 소유 이력 조회를 통과해야 추가 결과를 읽을 수 있고, 평가 유형이 다르면 응답을 null로 둔다.
        val hasEvaluation = work.read {
            records.result(sessionId, 0)?.resultKind == SpeakingResultKind.SCORED_EVALUATION
        }
        val evaluation = if (hasEvaluation) evaluationView(userId, sessionId) else JsonNull
        return buildJsonObject {
            put("session", detail.getValue("session"))
            put("turns", detail.getValue("turns"))
            put("evaluation", evaluation)
            put("coachingResult", detail.getValue("coachingResult"))
        }
    }

    /** 현재 학습 언어 쌍의 최근 쓰기·말하기 근거를 사용해 다음 말하기 주제를 위한 연습 포인트를 반환한다. */
    suspend fun recommendedFocus(userId: Long, limit: Int = 10): List<String> {
        // 새 대화의 추천은 현재 언어쌍의 실제 원본만 사용한다. 미설정·과거 언어를 추측하지 않는다.
        val current = settings.userSnapshot(userId).result.settings
        val origin = current.originLanguage?.takeIf { it.isNotBlank() } ?: return emptyList()
        val learning = current.learningLanguage?.takeIf { it.isNotBlank() } ?: return emptyList()

        // 양쪽 언어가 모두 설정된 경우에만 두 학습 유형에서 같은 언어 쌍을 가져온다.
        val pair = ConfiguredLanguagePair(origin, learning)
        val writingData = writing.read(userId)
        val matchingSetIds = writingData.sets.filter { pair.matches(it.originLanguage, it.learningLanguage) }
            .map { it.id }.toSet()

        // 원본은 Writing과 Speaking을 합쳐 최신 30개를 고른 뒤 Speaking만 집계한다.
        val writingTimes = writingData.evaluations
            .filter { it.setId in matchingSetIds && it.context == "DAILY" && it.status == "SUCCESS" }
            .map { checkNotNull(it.evaluatedAt) }
        val speaking = work.read {
            records.sessions(userId, firstDate, lastDate)
                .filter { pair.matches(it.snapshot.originLanguage, it.snapshot.learningLanguage) }
                .mapNotNull { session -> evaluationFact(session) }
                .filter {
                    it.result.status.equals("EVALUATED", true) && it.result.response.number(
                        "overallScore",
                    ) != null
                }
                .sortedByDescending { it.result.updatedAt }.map { fact ->
                    SpeakingFocusActivity(
                        fact.result.updatedAt, fact.result.response.number("evaluationConfidence") ?: 0.0,
                        (fact.result.response["eligibility"] as? JsonObject)?.number("validSttTurnRatio") ?: 1.0,
                        fact.assistance, fact.result.response.rows("profileSignals").map { it.jsonObject },
                    )
                }
        }
        return SpeakingRecentFocus.recommended(writingTimes, speaking, limit)
    }

    private fun SpeakingTransaction.evaluationFact(session: SpeakingSessionRecord): EvaluationFact? {
        val result = records.result(session.id, 0)?.takeIf { it.resultKind == SpeakingResultKind.SCORED_EVALUATION }
            ?: return null
        return EvaluationFact(
            session, result,
            records.turns(session.id).flatMap { it.content.assistanceUsage }.map { it.name }.distinct(),
        )
    }

    private data class EvaluationFact(
        val session: SpeakingSessionRecord, val result: SpeakingResultRecord, val assistance: List<String>,
    )

    private fun completed(value: SpeakingSessionRecord) = !value.active && value.status != SpeakingSessionStatus.EXPIRED
    private fun average(values: List<Double>): Double? = if (values.isEmpty()) null else round(values.average())
    private fun round(value: Double) = Math.round(value * 100.0) / 100.0
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.doubleOrNull
    private fun JsonObject.rows(key: String) = (get(key) as? JsonArray)?.toList().orEmpty()
    private val firstDate = LocalDate.of(1000, 1, 1)
    private val lastDate = LocalDate.of(9999, 12, 31)
}

internal data class SpeakingFocusActivity(
    val evaluatedAt: LocalDateTime, val confidence: Double, val validity: Double,
    val assistance: List<String>, val signals: List<JsonObject>,
)

/** 기존 RecentLearningProfileInsight의 Speaking 전용 추천 계산을 그대로 보존한다. */
internal object SpeakingRecentFocus {
    /** 두 학습 유형의 최신 30개에 포함된 말하기 근거를 모아 빈도와 신뢰도에 따른 추천 문구를 반환한다. */
    fun recommended(
        writingTimes: List<LocalDateTime>, speaking: List<SpeakingFocusActivity>, limit: Int,
    ): List<String> {
        // 동시각은 Writing 먼저, 이후 기존 Speaking 순서로 안정 정렬한다.
        val activities = (writingTimes.map { it to null } + speaking.map { it.evaluatedAt to it })
            .sortedByDescending { it.first }.take(30)

        data class Aggregate(var count: Int = 0, var weight: Double = 0.0, var focus: String? = null)

        val values = linkedMapOf<String, Aggregate>()

        // 같은 활동 내 중복 pattern은 최초 근거만 사용하고 마지막 비어 있지 않은 focus를 유지한다.
        activities.forEachIndexed { index, (_, activity) ->
            if (activity == null) return@forEachIndexed
            val recency = if (activities.size <= 1) 1.0 else round(1.0 - .5 * index / (activities.size - 1))
            val seen = mutableSetOf<String>()
            for (signal in activity.signals) {
                val pattern = signal.text("patternKey")?.trim()?.takeUnless(String::isBlank) ?: continue
                val direction = signal.text("direction")?.trim()?.takeUnless(String::isBlank)?.uppercase() ?: "WEAKNESS"
                val key = "$direction:${pattern.lowercase()}"
                if (!seen.add(key)) continue
                val assistance = when {
                    signal.text("metricType") in setOf("FLUENCY", "PRONUNCIATION") -> 1.0
                    "SAMPLE_ANSWER" in activity.assistance -> .60
                    activity.assistance.any { it in setOf("HINT", "TRANSLATION") } -> .80
                    else -> 1.0
                }
                val base = round(
                    recency * activity.confidence.coerceIn(0.0, 1.0) * activity.validity.coerceIn(
                        0.0, 1.0
                    ) * assistance,
                )
                val weight = round(
                    base * checkNotNull((signal["confidence"] as? JsonPrimitive)?.doubleOrNull).coerceIn(0.0, 1.0),
                )
                val value = values.getOrPut(key) { Aggregate() }
                value.count++
                value.weight += weight.coerceAtLeast(0.0)
                signal.text("recommendedFocus")?.takeUnless(String::isBlank)?.let { value.focus = it }
            }
        }

        // 여러 활동에서 반복된 패턴만 추천하고, 가중치 순서로 같은 문구를 하나로 줄인다.
        return values.values.filter { it.count >= 2 }.sortedByDescending { it.weight }.take(30)
            .mapNotNull { it.focus }.distinct().take(limit.coerceAtLeast(1))
    }

    private fun round(value: Double) = Math.round(value * 1000.0) / 1000.0
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
}
