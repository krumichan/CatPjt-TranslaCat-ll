package jp.co.translacat.languagelearning.features.practice.domain

import kotlinx.serialization.json.*

/** 문맥 추론의 지문 작성과 문장 ID 기반 문항 작성을 분리한다. */
internal object ReadingInferenceWire {
    private val generatedFields = setOf("order", "prompt", "options", "correctAnswer", "explanationLearning",
        "vocabularyCandidates")
    private const val EVIDENCE = "evidenceSentenceIds"

    val passageInstruction = """
        Return only the assigned passageId and passageText. Include enough distinct contextual cues for every
        planned slot, without stating its inferred conclusion. The server assigns sentence IDs after this stage.
        Do not return question plans, quotes, sentence IDs, or inferences.
    """.trimIndent()

    val questionInstruction = """
        For this fixed-passage schema, fixedPassage and readingEvidenceSpans belong to the server.
        Omit echoed passage, slot labels and evidence text. Select exact IDs from readingEvidenceSpans in
        evidenceSentenceIds. Both the stem and correct answer must be supported by the selected cues.
        Make the answer require a genuinely unstated inference. Wrong choices should fit the same situation
        and answer the same kind of question, but each must conflict with a specific passage cue.
        Generate only candidateSlots. Previously accepted questions and the passage remain fixed.
    """.trimIndent()

    /** 지문 응답에는 서버가 이후 단계에서 만드는 계획과 인용을 포함하지 않는다. */
    fun passageSchema(passageId: String): JsonObject = objectSchema(linkedMapOf(
        "passageId" to buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(listOf(JsonPrimitive(passageId))))
        },
        "passageText" to buildJsonObject { put("type", "string") },
    ))

    /** 후보 생성에 사용할 필드를 기존 스키마에서 선택한다. 문항 순번과 근거 ID는 요청 슬롯과 고정된 지문으로 제한한다. */
    fun candidateSchema(orders: List<Int>, sentences: List<ReadingEvidenceSpan>): JsonObject {
        val template = ReadingAssets.schema("candidate").getValue("properties").jsonObject
            .getValue("questions").jsonObject.getValue("items").jsonObject.getValue("properties").jsonObject
        val fields = template.filterKeys { it in generatedFields }.toMutableMap()

        // 등록된 생성 필드만 남긴 뒤 이 요청에서 쓸 슬롯과 문장 ID 범위를 구체화한다.
        fields["order"] = buildJsonObject {
            put("type", "integer")
            put("enum", JsonArray(orders.map(::JsonPrimitive)))
        }
        fields[EVIDENCE] = buildJsonObject {
            put("type", "array")
            put("minItems", 1)
            put("maxItems", sentences.size)
            put("items", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(sentences.map { JsonPrimitive(it.id) }))
            })
        }
        return objectSchema(mapOf("questions" to buildJsonObject {
            put("type", "array")
            put("minItems", 1)
            put("maxItems", orders.size)
            put("items", objectSchema(fields))
        }))
    }

    /** 확인한 문장 ID에서만 지문과 근거 텍스트를 복원한다. */
    fun bindCandidate(raw: JsonObject, passage: ReadingPassage): JsonObject {
        if (raw.keys != generatedFields + EVIDENCE) invalid("Use only the fixed-passage candidate fields.")
        val selected = (raw[EVIDENCE] as? JsonArray)?.map { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid("Select valid passage sentence IDs.")
        } ?: invalid("Select at least one passage sentence ID.")
        val byId = passage.sentences.associateBy { it.id }
        if (selected.isEmpty() || selected.distinct().size != selected.size || !byId.keys.containsAll(selected)) {
            invalid("Select distinct sentence IDs from the assigned passage.")
        }
        val evidence = passage.sentences.filter { it.id in selected }.joinToString("\n") { it.text }
        return JsonObject(raw - EVIDENCE + mapOf(
            "questionType" to JsonPrimitive("SINGLE_CHOICE"),
            "passageId" to JsonPrimitive(passage.id),
            "passageText" to JsonPrimitive(passage.text),
            "evidenceText" to JsonPrimitive(evidence),
        ))
    }

    private fun objectSchema(fields: Map<String, JsonElement>) = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(fields))
        put("required", JsonArray(fields.keys.map(::JsonPrimitive)))
        put("additionalProperties", false)
    }

    private fun invalid(reason: String): Nothing = throw PracticeFailure("AI_SCHEMA_INVALID", 422, reason)
}
