package jp.co.translacat.languagelearning.features.overview.application

import jp.co.translacat.languagelearning.features.growth.application.GrowthUnitOfWork
import jp.co.translacat.languagelearning.features.leveltest.application.LevelSessionService
import jp.co.translacat.languagelearning.features.listening.application.ListeningReadService
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningTaskType
import jp.co.translacat.languagelearning.features.practice.application.PracticeReadService
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettings
import jp.co.translacat.languagelearning.features.speaking.application.SpeakingReportService
import jp.co.translacat.languagelearning.features.writing.application.WritingReportService
import jp.co.translacat.languagelearning.features.webaiplan.application.WebAiResultReader
import jp.co.translacat.languagelearning.features.webaiplan.domain.model.WebAiResult
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.json.*
import java.time.Duration
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 기능별 공식 읽기 포트를 조합하며 날짜·가중치·표시 규칙의 소유권을 LL에 둔다. */
internal class OverviewService(
    private val settings: SettingsServiceOperations,
    private val writing: WritingReportService,
    private val speaking: SpeakingReportService,
    private val listening: ListeningReadService,
    private val practice: PracticeReadService,
    private val growth: GrowthUnitOfWork,
    private val level: LevelSessionService,
    private val levelDetail: suspend (Long, Long) -> JsonElement,
    private val webAi: WebAiResultReader? = null,
    private val writingDetail: suspend (Long, Long) -> JsonElement,
) {
    val evidenceQuery = LearningEvidenceQuery(growth)

    suspend fun dashboard(
        userId: Long, from: LocalDate?, to: LocalDate?, rawSource: String?, task: ListeningTaskType?,
    ): JsonObject {
        // 사용자 시간대와 기존 source/task 조합을 확인하고 화면의 조회 범위를 고정한다.
        val snapshot = settings.userSnapshot(userId)
        val languagePair = activePair(snapshot.result.settings)
        val language = languagePair.learningLanguage
        val today = snapshot.learningDate
        val end = to ?: today
        val start = from ?: end.minusDays(29)
        if (start > end) throw LearningBusinessException("LISTENING_INVALID_STATE", "Dashboard 조회 기간이 올바르지 않습니다.")
        val source = parseSource(rawSource)
        if (task != null && source != null && source != "LISTENING") {
            invalidSource("Listening taskType은 LISTENING 또는 ALL source에서만 사용할 수 있습니다.")
        }
        val includeListening = source == null || source == "LISTENING"

        // 기능별 저장 사실과 Listening 프로필을 읽어 선택 기간의 추세·최근 근거를 계산한다.
        val webAiResults = compatibleResults(userId, languagePair)
        val facts = facts(userId, today, start, end, languagePair, webAiResults)
        val trend = SourceTrendProjection.project(facts, source, start, end)
        val listeningDashboard = listening.dashboard(userId, start, end, task)
        val listeningProfiles = listeningDashboard.array("metrics")
        val listeningMetrics =
            if (includeListening) listening.metricTrends(userId, language, start, end, task) else JsonArray(emptyList())
        val insightMetrics = listening.dashboard(userId, null, null, null).array("metrics")
        val insights = RecentInsightProjection.dashboard(
            RecentInsightProjection.project(facts.writing, facts.speaking, insightMetrics, source, 30),
        )

        // 기존 base 화면은 선택 기간의 길이를 오늘까지 적용하므로 과거 종료일 조회에서도 같은 의미를 유지한다.
        val days = (ChronoUnit.DAYS.between(start, end) + 1).coerceIn(1, 365)
        val baseSpeaking = speaking.report(userId, today.minusDays(days - 1), today, languagePair)
        val todayListening =
            listening.report(userId, today, today, null).rows("sets").filter { it.text("learningLanguage") == language }
        val todayReading = practice.report(userId, today, today, languagePair).rows("sets").filter { it.text("domain") == "READING" }
        val performance = buildJsonObject {
            val writingTrend = SourceTrendProjection.project(facts, "WRITING", start, end)
            val speakingTrend = SourceTrendProjection.project(facts, "SPEAKING", start, end)
            val listeningTrend = SourceTrendProjection.project(facts, "LISTENING", start, end)
            val readingTrend = SourceTrendProjection.project(facts, "READING", start, end)
            val importedWriting = WebAiOverviewProjection.completedItems(webAiResults, "WRITING", today).toDouble()
            val importedReading = WebAiOverviewProjection.completedItems(webAiResults, "READING", today).toDouble()
            val recentWritingScore = if (facts.webAi.any { it.text("domain") == "WRITING" }) null
                else facts.writing.number("weeklyAverageScore")
            put(
                "writing",
                performance(
                    recentWritingScore,
                    (facts.writing.number("todayCompleted") ?: 0.0) + importedWriting,
                    (facts.writing.number("todayTotal") ?: 0.0) + importedWriting, "ITEM", writingTrend,
                    writingTrend.objects("metrics").size, 5,
                ),
            )
            put(
                "speaking",
                performance(
                    baseSpeaking.objects("summary").number("overallAverage"),
                    baseSpeaking.objects("today").number("completedMinutes") ?: 0.0,
                    baseSpeaking.objects("today").number("goalMinutes") ?: 0.0,
                    "MINUTE", speakingTrend, speakingTrend.objects("metrics").size, 5,
                ),
            )
            val listeningScores = listeningProfiles.mapNotNull { it.jsonObject.number("score") }
            put(
                "listening",
                performance(
                    average(listeningScores), todayListening.sumOf { it.count("completedItemCount") }.toDouble(),
                    todayListening.sumOf { it.count("targetItemCount") }.toDouble(), "ITEM", listeningTrend,
                    listeningScores.size, 10,
                ),
            )
            put(
                "reading",
                performance(
                    latestAverage(readingTrend),
                    todayReading.sumOf { it.count("answeredCount") }.toDouble() + importedReading,
                    todayReading.sumOf { it.count("questionCount") }.toDouble() + importedReading, "ITEM", readingTrend,
                    readingTrend.objects("metrics").size, 10,
                ),
            )
        }

        // 특정 Listening 과제를 선택한 경우 기존 지표 선택과 공통 성장 행의 합치기 순서를 유지한다.
        val ability = if (source == "LISTENING" && task != null) DashboardProjection.listeningAbility(
            listeningProfiles,
        ) else DashboardProjection.ability(trend)
        var growthRows = if (source == "LISTENING" && task != null) DashboardProjection.listeningGrowth(
            listeningMetrics,
        ) else DashboardProjection.growth(trend)
        if (source == null && task != null) {
            val merged = linkedMapOf<String, JsonElement>()
            (growthRows + DashboardProjection.listeningGrowth(listeningMetrics)).forEach { element ->
                val row = element.jsonObject
                merged["${row.text("source")}:${row.text("taskType")}:${row.text("metric")}"] = row
            }
            growthRows = JsonArray(merged.values.sortedByDescending { it.jsonObject.number("delta") })
        }

        // 기존 외부 DTO의 필드와 빈 값 표현을 그대로 조립한다.
        return buildJsonObject {
            put("learningLanguage", language)
            put("from", start.toString()); put("to", end.toString()); put("source", source ?: "ALL")
            put("integratedAbility", ability); put("activityPerformance", performance); put("growth", growthRows)
            put(
                "weaknesses",
                weaknesses(
                    insights.array("weaknesses"), if (includeListening) listeningProfiles else JsonArray(emptyList()),
                ),
            )
            put("recommendations", listeningDashboard.array("recommendations"))
            put(
                "trends",
                buildJsonObject {
                    put("sourceMetrics", trend)
                    put(
                        "listeningTasks",
                        if (includeListening) listeningDashboard.array("taskTrends") else JsonArray(emptyList()),
                    )
                    put("listeningMetrics", listeningMetrics)
                },
            )
        }
    }

    /** 현재 학습 언어의 최근 교정 근거를 선별한다. 출처가 지원 범위를 벗어나면 업무 오류를 전파한다. */
    suspend fun insights(userId: Long, source: String?, limit: Int): JsonArray {
        // 최근 활동과 현재 Listening 프로필은 원본에서 사용하던 서로 다른 조회 창을 유지한다.
        val snapshot = settings.userSnapshot(userId)
        val today = snapshot.learningDate
        val languagePair = activePair(snapshot.result.settings)
        val writingFacts = writing.report(userId, today, today.minusDays(29), today, languagePair)
        val speakingFacts = speaking.report(userId, null, null, languagePair)
        val metrics = listening.dashboard(userId, null, null, null).array("metrics")

        // 근거 선별·가중치·최소 표본 판정은 공통 정책에서 한 번 적용한다.
        return RecentInsightProjection.project(writingFacts, speakingFacts, metrics, parseSource(source), limit)
    }

    suspend fun trend(userId: Long, source: String?, from: LocalDate, to: LocalDate): JsonObject {
        val snapshot = settings.userSnapshot(userId)
        val languagePair = activePair(snapshot.result.settings)
        return SourceTrendProjection.project(facts(userId, snapshot.learningDate, from, to, languagePair), parseSource(source), from, to)
    }

    suspend fun streak(userId: Long): JsonObject {
        // 원본 streak의 Writing·Speaking 완료일 범위와 날짜 중복 제거를 유지한다.
        val today = settings.learningDate(userId)
        val dates = (writing.report(userId, today, today.minusDays(29), today).array("completedDates") +
            speaking.report(userId, today.minusDays(3650), today).array("completedDates"))
            .map { LocalDate.parse(it.jsonPrimitive.content) }.toSet() +
            WebAiOverviewProjection.completedDates(webAi?.results(userId).orEmpty())

        return HistoryProjection.streak(dates, today)
    }

    /** 사용자의 학습일과 출처로 활동을 조회한다. 듣기에는 태스크를 전달하고, 상태는 결과를 모은 뒤 거른다. */
    suspend fun history(
        userId: Long, source: String?, period: String?, status: String?, task: ListeningTaskType?,
    ): JsonArray {
        // 사용자 학습일을 기준으로 기간을 고정하고 요청한 출처의 읽기 포트만 선택한다.
        val today = settings.learningDate(userId)
        val from = today.minusDays(HistoryProjection.days(period) - 1L)
        val selectedSource = parseSource(source)
        val values = mutableListOf<JsonObject>()

        // 기능별 완료·평가 상태를 바꾸지 않고 공통 이력 형식으로 모은다.
        if (selectedSource == null || selectedSource == "WRITING") {
            values += writing.report(userId, today, from, today).rows("history")
        }
        if (selectedSource == null || selectedSource == "SPEAKING") {
            values += speaking.report(userId, from, today).rows("history")
        }
        if (selectedSource == null || selectedSource == "LISTENING") {
            values += listening.report(userId, from, today, task).rows("history")
        }
        if (selectedSource == null || selectedSource in setOf("READING", "VOCABULARY")) {
            values += practice.report(userId, from, today)
                .rows("sets")
                .filter { selectedSource == null || it.text("domain") == selectedSource }
                .map(HistoryProjection::practice)
        }
        if (selectedSource == null || selectedSource == "LEVEL_TEST") {
            values += level.history(userId).filter { checkNotNull(it.completedDate) in from..today }.map { session ->
                buildJsonObject {
                    put("activityId", "LEVEL_TEST:${session.id}"); put("source", "LEVEL_TEST")
                    put("learningDate", checkNotNull(session.completedDate).toString())
                    put("originLanguage", ConfiguredLanguagePair.knownLanguage(session.originLanguage))
                    put("learningLanguage", ConfiguredLanguagePair.knownLanguage(session.learningLanguage))
                    put("title", "Language Level Test"); put("topic", session.sessionType.name)
                    put(
                        "durationSeconds",
                        Duration.between(session.startedAt, checkNotNull(session.completedAt)).seconds.coerceAtLeast(0),
                    )
                    put("overallScore", checkNotNull(session.baseLevelScore).toDouble())
                    put("completionStatus", "COMPLETED"); put("evaluationStatus", "COMPLETED")
                }
            }
        }

        // 외부 학습은 출처 배지를 유지하며 선택한 분야를 포함하는 결과도 해당 분야 이력에 표시한다.
        values += webAi?.results(userId).orEmpty()
            .filter { LocalDate.parse(it.learningDate) in from..today }
            .filter {
                selectedSource == null || selectedSource == "WEB_AI" ||
                    WebAiOverviewProjection.includesDomain(it, selectedSource)
            }
            .map(WebAiOverviewProjection::history)

        // 상태 필터와 동일 날짜 내 원본 출처 순서는 모든 결과를 모은 뒤 적용한다.
        return HistoryProjection.history(values, status)
    }

    /** 사용자 소유 활동의 출처별 상세를 공개 ID로 조회한다. 지원하지 않거나 조회할 수 없는 활동은 찾을 수 없음으로 처리한다. */
    suspend fun detail(userId: Long, activityId: String): JsonObject {
        // UUID 결과는 기존 음수 숫자 ID로 해석하지 않고 저장소에서 소유권을 다시 확인한다.
        if (activityId.startsWith("WEB_AI:")) {
            val id = activityId.removePrefix("WEB_AI:")
            val result = webAi?.result(userId, id) ?: HistoryProjection.notFound()
            return buildJsonObject {
                put("activityId", activityId)
                put("source", "WEB_AI")
                put("detail", webAiJson.encodeToJsonElement(result))
            }
        }
        val (source, id) = HistoryProjection.activity(activityId)

        // 기존 LevelTest의 공개 ID 계약과 이후 기능의 음수 ID 계약을 각각 보존한다.
        val databaseId =
            if (source == "LEVEL_TEST") id else jp.co.translacat.languagelearning.shared.identity.LearningPublicId.decode(
                id.toString(),
            )

        // 상세 조회의 사용자 소유권과 결과 공개 범위는 각 기능의 기존 읽기 포트가 확인한다.
        val detail = when (source) {
            "WRITING" -> writingDetail(userId, databaseId)
            "SPEAKING" -> speaking.history(userId, databaseId)
            "LISTENING" -> listening.history(userId, databaseId)
            "READING", "VOCABULARY" -> practice.get(userId, databaseId)
            "LEVEL_TEST" -> levelDetail(userId, databaseId)
            else -> HistoryProjection.notFound()
        }

        return buildJsonObject { put("activityId", activityId); put("source", source); put("detail", detail) }
    }

    /** 선택한 언어·기간의 통계 입력을 모은다. 웹 AI 결과가 이미 조회됐다면 동일한 목록을 재사용한다. */
    private suspend fun facts(
        userId: Long, today: LocalDate, from: LocalDate, to: LocalDate,
        languagePair: ConfiguredLanguagePair,
        webAiResults: List<WebAiResult>? = null,
    ): OverviewFacts {
        // Growth 활동은 역사 조회를 보존하므로 원본 세션의 언어가 확인된 reference만 현재 통계에 합친다.
        val speakingFacts = speaking.report(userId, from, to, languagePair)
        val speakingReferences = speakingFacts.rows("evaluations").mapNotNull { row ->
            runCatching { "ll-speaking-${LearningPublicId.decode(row.text("sessionId"))}" }.getOrNull()
        }.toSet()

        // Growth 저장 사실은 커서로 끝까지 읽어 기존 전체 활동 집계의 의미를 보존한다.
        val activities = growth.read {
            val values = mutableListOf<JsonObject>()
            var cursor = 0L
            while (true) {
                val page = records.activities(userId, "SPEAKING", from, to, cursor, 500)
                if (page.isEmpty()) break
                values += page.filter { it.referenceId in speakingReferences }.map { activity ->
                    buildJsonObject {
                        put("id", activity.id); put("status", activity.status); put(
                        "learningDate", activity.learningDate.toString(),
                    )
                        put("evaluationConfidence", activity.evaluationConfidence)
                        put(
                            "metrics",
                            JsonArray(
                                records.metrics(activity.id).map { metric ->
                                    buildJsonObject {
                                        put("metricType", metric.metricType); put("state", metric.state); put(
                                        "score", metric.score,
                                    )
                                    }
                                },
                            ),
                        )
                    }
                }
                cursor = page.last().id
            }
            values
        }

        // 조회한 Growth 근거와 기능별 읽기 결과를 함께 정책에 전달한다.
        return OverviewFacts(
            writing.report(userId, today, from, to, languagePair), speakingFacts, activities,
            listening.report(userId, from, to, null, includeEvaluationDate = true),
            practice.report(userId, from, to, languagePair),
            WebAiOverviewProjection.facts(webAiResults ?: compatibleResults(userId, languagePair), from, to),
        )
    }

    private suspend fun compatibleResults(userId: Long, languagePair: ConfiguredLanguagePair): List<WebAiResult> {
        val reader = webAi ?: return emptyList()
        // 이전 언어의 원문 이력은 상세로 보존하되 현재 언어 대시보드 점수와 섞지 않는다.
        return reader.results(userId).filter {
            languagePair.matches(it.originLanguage, it.learningLanguage)
        }
    }

    private fun activePair(settings: UserSettings): ConfiguredLanguagePair {
        // 언어 미설정 상태를 전체 언어 통계 조회로 해석하지 않는다.
        val origin = settings.originLanguage?.takeIf { it.isNotBlank() }
        val learning = settings.learningLanguage?.takeIf { it.isNotBlank() }
        if (origin == null || learning == null) {
            throw LearningBusinessException("LANGUAGE_LEARNING_SETTING_NOT_CONFIGURED", "모국어와 학습 언어를 먼저 설정해 주세요.")
        }
        return ConfiguredLanguagePair(origin, learning)
    }

    private fun performance(
        score: Double?, completed: Double, target: Double, unit: String, trend: JsonObject, evaluated: Int, total: Int,
    ) = buildJsonObject {
        put("recentScore", score?.let(::round2) ?: latestAverage(trend))
        put("coverage", buildJsonObject { put("evaluated", evaluated); put("total", total) })
        put("today", buildJsonObject { put("completed", completed); put("target", target); put("unit", unit) })
        put("sampleCount", trend.getValue("sampleCount")); put("collectingData", trend.getValue("collectingData"))
    }

    private fun latestAverage(trend: JsonObject): Double? = average(
        trend.objects("metrics").values.mapNotNull { values ->
            values.jsonArray.map { it.jsonObject }.maxByOrNull { it.date("date") }?.number("score")
        },
    )

    private fun average(values: List<Double>) = if (values.isEmpty()) null else round2(values.average())

    /** 최근 통합 근거와 듣기 프로필을 약점 키로 합쳐, 근거가 많은 항목을 최대 10개 반환한다. */
    private fun weaknesses(insights: JsonArray, profiles: JsonArray): JsonArray {
        data class Weakness(
            val key: String, var state: String = "WEAKNESS", var evidence: Int = 0, var score: Double? = null,
            var focus: String? = null, val sources: MutableSet<String> = linkedSetOf(),
        )

        // 앞뒤 공백과 대소문자를 정규화해 같은 약점을 묶고, ACTIVE 상태가 유지되도록 순서대로 합친다.
        val values = linkedMapOf<String, Weakness>()
        fun merge(key: String?, state: String?, evidence: Int, score: Double?, sources: List<String>, focus: String?) {
            if (key.isNullOrBlank()) return
            val value = values.getOrPut(key.trim().lowercase()) { Weakness(key.trim()) }
            if (state.equals("ACTIVE", true) || !value.state.equals("ACTIVE", true)) value.state = state ?: value.state
            value.evidence += evidence.coerceAtLeast(0)
            if (score != null) value.score = score
            if (!focus.isNullOrBlank()) value.focus = focus
            value.sources += sources
        }

        // 통합 근거 다음에 Listening의 현재 약점 상태를 합치는 원본 우선순위를 유지한다.
        insights.forEach {
            it.jsonObject.let { row ->
                merge(
                    row.text("patternKey"), row.text("direction"), row.count("evidenceCount"), null,
                    row.array("sources").map { it.jsonPrimitive.content }, row.text("recommendedFocus"),
                )
            }
        }
        profiles.map { it.jsonObject }
            .filter { it.text("weaknessState") in setOf("ACTIVE", "IMPROVING") }
            .forEach { row ->
                merge(
                    row.text("metric"), row.text("weaknessState"), row.count("sampleCount"), row.number("score"),
                    listOf("LISTENING"), row.text("metric")?.lowercase(),
                )
            }

        // 근거 수가 큰 약점부터 최대 10개를 기존 응답 필드로 내보낸다.
        return JsonArray(
            values.values.sortedByDescending { it.evidence }.take(10).map { value ->
                buildJsonObject {
                    put("key", value.key); put("state", value.state); put("evidenceCount", value.evidence); put(
                    "recentScore", value.score,
                )
                    put("sources", JsonArray(value.sources.map(::JsonPrimitive))); put(
                    "recommendedFocus", value.focus?.let(::JsonPrimitive) ?: JsonNull,
                )
                }
            },
        )
    }

    companion object {
        private val webAiJson = Json { encodeDefaults = true; explicitNulls = true }
        fun parseSource(raw: String?): String? {
            if (raw.isNullOrBlank() || raw.equals("ALL", true)) return null
            val source = raw.trim().uppercase()
            return source.takeIf { it in HistoryProjection.sources } ?: invalidSource()
        }

        private fun invalidSource(message: String = "Dashboard source filter가 올바르지 않습니다."): Nothing =
            throw LearningBusinessException("LANGUAGE_LEARNING_DASHBOARD_SOURCE_INVALID", message)
    }
}
