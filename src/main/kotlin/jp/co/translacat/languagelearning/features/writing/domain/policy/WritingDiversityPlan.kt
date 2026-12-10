package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*
import java.security.MessageDigest

internal data class WritingDiversityPlan(
    val mode: String,
    val allowedScenarios: List<String>,
    val preferredScenarios: List<String>,
    val allowedIntents: List<String>,
    val preferredIntents: List<String>,
    val eligibleKeywordKeys: List<String>,
) {
    /** 현재 세트 창의 반복 제한, 허용·선호 분류, 키워드 조건을 생성 프롬프트용 JSON으로 반환한다. */
    fun payload(): JsonObject = buildJsonObject {
        put("policyVersion", "writing-set-diversity-v1")
        put("mode", mode)
        put("windowSize", 5)
        put("maxSameScenario", if (mode == "UNCONSTRAINED") JsonPrimitive(2) else JsonNull)
        put("maxSameIntent", 2)

        // 강제 제한과 가능한 선택을 먼저 전달하고, 키워드가 있을 때만 한 개 이상의 관련 키를 요구한다.
        put("allowedScenarioCategories", strings(allowedScenarios))
        put("preferredScenarioCategories", strings(preferredScenarios))
        put("allowedCommunicativeIntents", strings(allowedIntents))
        put("preferredCommunicativeIntents", strings(preferredIntents))
        put("eligibleKeywordKeys", strings(eligibleKeywordKeys))
        put("minimumRelevantKeywords", if (eligibleKeywordKeys.isEmpty()) 0 else 1)
    }

    private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
}

/** Python diversity_policy.py의 현재 세트 window/키워드 범위와 결정적 선호 순서. */
internal object WritingDiversityPolicy {
    private val scenarios = listOf(
        "DAILY_LIFE", "WORK", "TRAVEL", "SHOPPING", "FOOD", "SERVICE", "LEARNING",
        "HOBBY", "DIGITAL_LIFE", "SOCIAL", "SCHEDULE", "HEALTH_GENERAL",
    )
    private val intents = listOf(
        "DESCRIBE", "REQUEST", "CONFIRM", "REPORT", "SUGGEST", "DECLINE", "APOLOGIZE",
        "COMPARE", "EXPLAIN_REASON", "ASK_INFORMATION", "GIVE_INSTRUCTION", "EXPRESS_PREFERENCE", "SUMMARIZE",
    )

    /** 현재 세트의 최근 네 쓰기 문항을 비교용 R ID로 반환한다. 예전 기록에 없는 과제 안내는 null로 표현한다. */
    fun retainedTasks(request: JsonObject): List<JsonObject> {
        val context = request["diversityContext"] as? JsonObject ?: return emptyList()

        // 현재 세션에서 쓰기 자료만 남긴 뒤 최근 순서를 유지하며 모델이 비교할 원문과 안내를 구성한다.
        return (context["currentSession"] as? JsonArray).orEmpty()
            .map { it.jsonObject }
            .filter { it["sourceType"]?.jsonPrimitive?.content == "WRITING" }
            .takeLast(4)
            .mapIndexed { index, item ->
                buildJsonObject {
                    put("id", "R${index + 1}")
                    put("content", item.getValue("content"))
                    for (field in listOf("providedFacts", "requiredIntents", "responseConstraints")) {
                        put(field, item[field] ?: JsonNull)
                    }
                    put("semanticSummary", item["semanticSummary"] ?: JsonNull)
                }
            }
    }

    /** 현재·최근 쓰기 이력을 바탕으로 허용 키워드와 장면·의도의 선호 순서를 결정한다. 같은 스냅샷은 동점 순서를 재현한다. */
    fun plan(request: JsonObject): WritingDiversityPlan {
        val context = request["diversityContext"] as? JsonObject ?: JsonObject(emptyMap())
        fun entries(name: String) = (context[name] as? JsonArray ?: JsonArray(emptyList()))
            .map { it.jsonObject }.filter { it["sourceType"]?.jsonPrimitive?.content == "WRITING" }

        val window = entries("currentSession").takeLast(4)
        fun counts(values: List<JsonObject>, key: String) = values.mapNotNull {
            (it[key] as? JsonPrimitive)?.contentOrNull
        }.groupingBy { it }.eachCount()


        // 현재 네 문항의 반복을 제한하고 일반 장면 선호에만 더 오래된 같은 기능 이력을 반영한다.
        val scenarioCounts = counts(window, "scenarioCategory")
        val intentCounts = counts(window, "communicativeIntent")
        val recentCounts = counts(entries("sameFeatureRecent"), "scenarioCategory")
        val keys = (request["selectedKeywords"] as? JsonArray ?: JsonArray(emptyList()))
            .map { it.jsonObject.getValue("key").jsonPrimitive.content }.distinct()
        val allowedScenarios = scenarios.filter { keys.isNotEmpty() || (scenarioCounts[it] ?: 0) < 2 }
        val allowedIntents = intents.filter { (intentCounts[it] ?: 0) < 2 }
        val seed = "${
            (request["snapshotId"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                ?: request.getValue("requestId").jsonPrimitive.content
        }|${(request["generationDate"] as? JsonPrimitive)?.contentOrNull ?: "None"}|${
            request.getValue(
                "writingType",
            ).jsonPrimitive.content
        }"

        fun tie(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest("$seed|$value".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }


        // 허용 목록부터 확정한 뒤 희소한 항목을 앞에 놓고 동점은 고정된 요청 시드로 해결한다.
        val preferredScenarios = allowedScenarios.sortedWith(
            compareBy<String> { scenarioCounts[it] ?: 0 }
                .thenBy { recentCounts[it] ?: 0 }.thenBy(::tie),
        ).take(4)
        val preferredIntents = allowedIntents.sortedWith(
            compareBy<String> { intentCounts[it] ?: 0 }
                .thenBy(::tie),
        ).take(4)
        return WritingDiversityPlan(
            if (keys.isEmpty()) "UNCONSTRAINED" else "KEYWORD_FOCUSED",
            allowedScenarios,
            preferredScenarios,
            allowedIntents,
            preferredIntents,
            keys,
        )
    }
}
