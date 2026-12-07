package jp.co.translacat.languagelearning.features.speaking.execution

import jp.co.translacat.languagelearning.shared.schema.PydanticSchema
import kotlinx.serialization.json.*

/** 원본 프롬프트와 Pydantic Schema를 사용하며 모드 간 필드 검증은 Kotlin에서 수행한다. */
internal object SpeakingConversationContract {
    private val assets = Json.parseToJsonElement(
        checkNotNull(
            javaClass.getResource(
                "/speaking/conversation-assets.json",
            ),
        ).readText(),
    ).jsonObject
    private val decoder = PydanticSchema(defaultObjectProperties = setOf("sessionPolicySnapshot"))
    fun schema(kind: String, target: String): JsonObject = assets.getValue(kind + target).jsonObject
    fun instructions(kind: String): String = assets.getValue(kind + "Instructions").jsonPrimitive.content

    /** 대화 또는 도움 요청을 저장된 스키마의 기본값과 형식으로 읽는다. 권장 시작 방식과 낭독 문항·시도 조합도 검사한다. */
    fun request(kind: String, value: JsonObject): JsonObject {
        val decoded = decoder.decode(value, schema(kind, "Request"))
        if (kind == "conversation") {
            // 원본 요청 validator의 권장 시작 방식과 READ_ALOUD 문제/시도 결합을 보존한다.
            if (decoded.string("conversationStartMode") == "TOPIC_RECOMMENDED")
                require(decoded["topicRecommendedStartMode"] != JsonNull) { "SPEAKING_REQUEST_INVALID" }
            if (decoded.string("practiceMode") == "READ_ALOUD") {
                if (decoded.integer("turnIndex") > 0) require(
                    decoded["problemIndex"] != JsonNull &&
                        decoded["attemptIndex"] != JsonNull,
                ) { "SPEAKING_REQUEST_INVALID" }
            } else require(decoded["problemIndex"] == JsonNull && decoded["attemptIndex"] == JsonNull) {
                "SPEAKING_REQUEST_INVALID"
            }
        }
        return decoded
    }

    /** 제공자 응답을 요청한 종류와 연습 모드에 맞춰 검증한다. 이 응답이 다른 도움 종류나 다른 연습 구조면 예외를 전달한다. */
    fun payload(kind: String, request: JsonObject, output: JsonElement): JsonObject {
        val value = decoder.decode(output, schema(kind, "Payload"))
        // 도움 응답은 종류만 요청과 대조하고, 일반 대화의 주제·낭독 구조 검사는 적용하지 않는다.
        if (kind == "assistance") {
            require(value["type"] == request["assistanceType"])
            return value
        }

        // 단순 구조 검증 뒤 초기 키워드 주제와 연습 모드의 실제 업무 조건을 별도로 확인한다.
        if (request.boolean("isInitialTurn") && request["category"] == JsonPrimitive("KEYWORDS"))
            require(!value["resolvedTopic"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
        when (request.string("practiceMode")) {
            "READ_ALOUD" -> {
                require(
                    !value["scriptText"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() &&
                        value.string("scriptText").trim() == value.string("assistantText").trim(),
                )
                require(
                    listOf("providedFacts", "requiredIntents", "responseConstraints")
                        .all { value.getValue(it).jsonArray.isEmpty() },
                )
            }

            "GUIDED" -> {
                require(value["scriptText"] == JsonNull)
                require(
                    listOf("providedFacts", "requiredIntents", "responseConstraints")
                        .all { value.getValue(it).jsonArray.isNotEmpty() },
                )
            }

            "FREE" -> require(value["scriptText"] == JsonNull)
            else -> error("SPEAKING_REQUEST_INVALID")
        }
        return value
    }

    fun assistanceLevel(request: JsonObject): String {
        val types = (request["assistanceUsage"] as? JsonArray).orEmpty()
            .map { it.jsonObject.string("type") }.toSet()
        return when {
            "SAMPLE_ANSWER" in types -> "GUIDED"
            "HINT" in types || "TRANSLATION" in types -> "ASSISTED"
            else -> "NONE"
        }
    }

    /** 검증된 요청에서 해당 작업에 필요한 필드와 최근 대화만 골라 모델 입력을 만든다. */
    fun prompt(kind: String, request: JsonObject): String {
        val fields = if (kind == "conversation") listOf(
            "requestId", "sessionId", "turnIndex", "problemIndex", "attemptIndex",
            "readAloudGenerateNextProblem", "originLanguage", "learningLanguage", "topic",
            "practiceMode", "category", "goal", "persona", "conversationStartMode",
            "topicRecommendedStartMode", "correctionMode", "targetLevel", "learningProfileSummary",
            "selectedKeywords", "focusSignals", "conversationHistory", "sessionSummary",
            "sessionElapsedSeconds", "transcript", "assistanceUsage", "assistanceLevel",
            "isInitialTurn", "sessionPolicySnapshot",
        ) else listOf(
            "requestId", "sessionId", "turnIndex", "assistanceType", "originLanguage",
            "learningLanguage", "topic", "targetLevel", "assistantText", "conversationHistory",
            "selectedKeywords", "sessionSummary",
        )

        // 전달할 항목을 먼저 선정한 뒤 중첩 값만 기존 직렬화 계약의 숫자와 배열 구조에 맞춘다.
        val requestSchema = schema(kind, "Request")
        val payload = buildJsonObject {
            fields.forEach { name ->
                val value = when (name) {
                    "assistanceLevel" -> JsonPrimitive(assistanceLevel(request))
                    "conversationHistory" -> JsonArray(
                        request.getValue(name).jsonArray
                            .takeLast(if (kind == "conversation") 12 else 8),
                    )

                    else -> request.getValue(name)
                }
                // Pydantic model_dump를 사용하던 중첩 모델만 같은 숫자 직렬화 형태로 투영한다.
                put(
                    name,
                    if (value is JsonObject || value is JsonArray) wire(
                        value,
                        requestSchema.getValue("properties").jsonObject.getValue(name).jsonObject, requestSchema,
                    )
                    else value,
                )
            }
        }
        val prefix = if (kind == "conversation")
            "Generate the next assistant turn from this session context.\n" +
                "If isInitialTurn=true, generate the first task/prompt for the selected practiceMode.\n" +
                "If correctionMode=COACHING, return coachingCorrections only when useful.\n\n"
        else instructions(kind) + "\n\nGenerate the requested assistance.\n"
        return prefix + payload.toString()
    }

    /** 원본 스키마를 기준으로 중첩 JSON의 숫자·배열 표현을 재귀 정규화한다. null과 정의가 없는 값은 유지한다. */
    private fun wire(value: JsonElement, definition: JsonObject, root: JsonObject): JsonElement {
        if (value == JsonNull) return value
        definition["\$ref"]?.jsonPrimitive?.content?.let {
            return wire(value, root.getValue("\$defs").jsonObject.getValue(it.substringAfterLast('/')).jsonObject, root)
        }
        definition["anyOf"]?.jsonArray?.let { options ->
            return wire(value, options.first { it.jsonObject["type"] != JsonPrimitive("null") }.jsonObject, root)
        }

        // 참조나 nullable 분기에서 실제 정의를 찾은 다음에만 값의 형식에 맞춰 내려간다.
        return when (definition["type"]?.jsonPrimitive?.content) {
            "number" -> JsonPrimitive(value.jsonPrimitive.double)
            "object" -> JsonObject(
                value.jsonObject.mapValues { (key, entry) ->
                    val child = (definition["properties"] as? JsonObject)?.get(key) as? JsonObject
                    if (child == null) entry else wire(entry, child, root)
                },
            )

            "array" -> JsonArray(value.jsonArray.map { wire(it, definition.getValue("items").jsonObject, root) })
            else -> value
        }
    }
}

internal fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.integer(key: String): Int = getValue(key).jsonPrimitive.int
internal fun JsonObject.boolean(key: String): Boolean = getValue(key).jsonPrimitive.boolean
