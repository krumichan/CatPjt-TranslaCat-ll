package jp.co.translacat.languagelearning.features.overview.application

import kotlinx.serialization.json.*
import java.time.LocalDateTime

/** 최근 30개 활동 선별과 출처별 근거 문턱은 기존 통합 프로필 정책 그대로다. */
internal object RecentInsightProjection {
    private data class Signal(
        val pattern: String, val direction: String, val focus: String?, val confidence: Double, val metric: String?,
    )

    private data class Activity(
        val source: String, val time: LocalDateTime, val confidence: Double, val validity: Double,
        val assistance: List<String>, val signals: List<Signal>,
    )

    private data class Aggregate(
        val pattern: String, val direction: String, var evidence: Int = 0, var weight: Double = 0.0,
        var focus: String? = null, val sources: MutableMap<String, Int> = linkedMapOf(),
    )

    /** 쓰기·말하기 최근 활동과 듣기 지표를 합쳐 출처와 근거 수가 포함된 통찰을 반환한다.
     * 선택 출처와 limit를 적용하되 쓰기·말하기의 최신 활동 창은 전체 기준으로 계산한다.
     */
    fun project(
        writing: JsonObject,
        speaking: JsonObject,
        listeningMetrics: JsonArray,
        source: String?,
        limit: Int,
    ): JsonArray {
        // 출처 필터보다 먼저 합쳐진 활동의 최신 30개를 고른다. 동시각은 Writing을 우선한다.
        val activities = (writing.rows("evaluations").map(::writingActivity) +
            speaking.rows("evaluations")
                .filter { it.text("status").equals("EVALUATED", true) && it.number("overallScore") != null }
                .map(::speakingActivity)).sortedByDescending { it.time }.take(30)
        val aggregates = linkedMapOf<String, Aggregate>()

        // 방향·패턴이 같은 근거를 합치면서 출처별 개수와 마지막 유효 초점을 보존한다.
        fun add(sourceName: String, signal: Signal, weight: Double) {
            val value = aggregates.getOrPut("${signal.direction}:${signal.pattern.lowercase()}") {
                Aggregate(
                    signal.pattern, signal.direction,
                )
            }
            value.evidence++
            value.weight += weight.coerceAtLeast(0.0)
            value.sources[sourceName] = (value.sources[sourceName] ?: 0) + 1
            signal.focus?.takeUnless(String::isBlank)?.let { value.focus = it }
        }

        // 전체 최신순 인덱스로 가중치를 정한다. 출처를 고른 뒤 인덱스를 다시 매기면 동일 활동의 점수가 달라진다.
        activities.forEachIndexed { index, activity ->
            if (source != null && source != activity.source) return@forEachIndexed
            activity.signals.forEach { signal ->
                val weight = if (activity.source == "WRITING") recency(index, activities.size) else {
                    val assistance = when {
                        signal.metric in setOf("FLUENCY", "PRONUNCIATION") -> 1.0
                        "SAMPLE_ANSWER" in activity.assistance -> .60
                        activity.assistance.any { it in setOf("HINT", "TRANSLATION") } -> .80
                        else -> 1.0
                    }
                    val base = round3(
                        recency(index, activities.size) * activity.confidence.coerceIn(0.0, 1.0) *
                            activity.validity.coerceIn(0.0, 1.0) * assistance,
                    )
                    round3(base * signal.confidence.coerceIn(0.0, 1.0))
                }
                add(activity.source, signal, weight)
            }
        }

        // Listening은 활동 창과 별개인 현재 약점 프로필의 표본 수를 근거로 더한다.
        if (source == null || source == "LISTENING") {
            for (element in listeningMetrics) {
                val row = element.jsonObject
                val score = row.number("score") ?: continue
                val direction = if (row.text("weaknessState") in setOf("ACTIVE", "IMPROVING")) "WEAKNESS"
                else if (score >= 75) "STRENGTH" else continue
                val metric = checkNotNull(row.text("metric"))
                val signal =
                    Signal(metric, direction, if (direction == "WEAKNESS") metric.lowercase() else null, 1.0, null)
                repeat(row.count("sampleCount").coerceAtLeast(1)) { add("LISTENING", signal, 1.0) }
            }
        }

        // 모든 출처의 가중치가 합쳐진 뒤 최소 근거 기준으로 거르고 표시 개수를 적용한다.
        return JsonArray(
            aggregates.values.filter { it.sources.values.any { count -> count >= 2 } || unified(it) }
                .sortedByDescending { it.weight }.take(limit.coerceAtLeast(1)).map { value ->
                    buildJsonObject {
                        put("patternKey", value.pattern)
                        put("direction", value.direction)
                        put("evidenceCount", value.evidence)
                        put("weightedEvidence", round2(value.weight))
                        put("sources", JsonArray(value.sources.keys.map(::JsonPrimitive)))
                        put("unified", unified(value))
                        put("recommendedFocus", value.focus?.let(::JsonPrimitive) ?: JsonNull)
                    }
                },
        )
    }

    /** 기존 가중치 순서의 통찰에서 강점·약점·추천 초점을 각각 최대 10개로 투영한다. 초점 문구는 중복을 제거한다. */
    fun dashboard(insights: JsonArray): JsonObject = buildJsonObject {
        put(
            "strengths",
            JsonArray(insights.filter { it.jsonObject.text("direction").equals("STRENGTH", true) }.take(10)),
        )
        put(
            "weaknesses",
            JsonArray(insights.filter { !it.jsonObject.text("direction").equals("STRENGTH", true) }.take(10)),
        )
        put(
            "recommendedFocus",
            JsonArray(
                insights.mapNotNull { it.jsonObject.text("recommendedFocus")?.takeUnless(String::isBlank) }
                    .distinct().take(10).map(::JsonPrimitive),
            ),
        )
    }

    /** 쓰기 평가 행의 태그를 하나의 출처별 근거로 바꾼다. 같은 방향의 반복 태그는 한 번만 반영한다. */
    private fun writingActivity(row: JsonObject): Activity {
        val data = parseObject(row.text("profileSignalsJson"))

        // 태그를 원래 필드에 따라 강점과 약점으로 분류한 후 근거를 중복 제거한다.
        val signals = listOf(
            "strengthTags", "weaknessTags", "grammarPatterns", "vocabularyPatterns", "naturalnessPatterns",
            "expressionPatterns", "meaningPatterns",
        ).flatMap { key ->
            data.array(key).mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeUnless(String::isBlank) }
                .map { Signal(it, if (key == "strengthTags") "STRENGTH" else "WEAKNESS", null, 1.0, null) }
        }
        return Activity("WRITING", row.time("evaluatedAt"), 1.0, 1.0, emptyList(), deduplicate(signals))
    }

    /** 평가된 말하기 행의 태그와 도움 사용·평가 유효 비율을 가중치 계산에 필요한 활동으로 변환한다. */
    private fun speakingActivity(row: JsonObject): Activity {
        val data =
            row.text("profileSignalsJson")?.let { Json.parseToJsonElement(it) as? JsonArray } ?: JsonArray(emptyList())

        // 저장 배열의 null·빈 패턴을 걸러야 이름 없는 태그가 집계되지 않는다.
        val signals = data.mapNotNull { element ->
            if (element == JsonNull) return@mapNotNull null
            val signal = element.jsonObject
            val pattern = signal.text("patternKey")?.trim()?.takeUnless(String::isBlank) ?: return@mapNotNull null
            Signal(
                pattern, signal.text("direction")?.trim()?.takeUnless(String::isBlank)?.uppercase() ?: "WEAKNESS",
                signal.text("recommendedFocus"), signal.number("confidence") ?: 0.0, signal.text("metricType"),
            )
        }

        // 태그를 정규화한 뒤 평가·음성인식 신뢰도와 도움 사용을 함께 전달한다.
        return Activity(
            "SPEAKING", row.time("evaluatedAt"), row.number("evaluationConfidence") ?: 0.0,
            parseObject(row.text("eligibilityJson")).number("validSttTurnRatio") ?: 1.0,
            row.array("assistanceUsage").map { it.jsonPrimitive.content }, deduplicate(signals),
        )
    }

    private fun deduplicate(values: List<Signal>) = values.distinctBy { "${it.direction}:${it.pattern.lowercase()}" }
    private fun parseObject(value: String?) =
        value?.takeUnless(String::isBlank)?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())

    private fun unified(value: Aggregate) = value.sources.size >= 2 && value.evidence >= 3
}
