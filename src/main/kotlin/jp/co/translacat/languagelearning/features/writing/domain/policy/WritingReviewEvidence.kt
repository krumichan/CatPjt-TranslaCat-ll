package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*

/** 번역 검증은 서버가 할당한 ID마다 하나의 선택만 표현한다. */
internal object WritingReviewEvidence {
    private const val DIFFICULTY = "difficultyEvidenceSegmentIds"
    private const val EVIDENCE = "evidenceSegmentIds"

    const val instruction = "For translation reviews, every evidence ID field uses a fixed object, not an array. " +
        "Set each server-provided ID to true if cited and false otherwise, preserving the evidence rules. " +
        "Use only the IDs defined for that field by the response schema."

    /** 기존 검증 응답에서 근거 목록만 ID별 boolean 필드로 교체한다. */
    fun schema(value: JsonObject): JsonObject = replaceEvidence(value) { _, _, field ->
        val ids = field.jsonObject.getValue("items").jsonObject.getValue("enum").jsonArray
        buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for (id in ids) put(id.jsonPrimitive.content, buildJsonObject { put("type", "boolean") })
            })
            put("required", ids)
            put("additionalProperties", false)
        }
    }.jsonObject

    /** 각 필드의 근거 범위를 강제하고 기존 의미·난이도 판정기에 서버 순서의 ID를 제공한다. */
    fun decode(raw: JsonObject, draft: WritingDraftEvidence): JsonObject {
        val taskIds = draft.orderedSegmentIds.filter { it != "N1" }
        return replaceEvidence(raw) { parent, key, field ->
            val ids = when {
                key == DIFFICULTY -> taskIds
                parent == "checks" -> draft.orderedSegmentIds
                parent == "productionDemandChecks" -> taskIds
                parent == "sourcePreservation" -> listOf("S0", "O1")
                parent == "revisionPreservation" -> listOf("B0") + taskIds
                else -> invalid()
            }
            val selected = field as? JsonObject ?: invalid()
            if (selected.keys != ids.toSet()) invalid()
            JsonArray(ids.filter { id ->
                val flag = selected[id] as? JsonPrimitive ?: invalid()
                flag.takeUnless { it.isString }?.booleanOrNull ?: invalid()
            }.map(::JsonPrimitive))
        }.jsonObject
    }

    /** 스키마와 응답에서 이름이 지정된 근거 필드만 방문한다. */
    private fun replaceEvidence(
        node: JsonElement,
        parent: String? = null,
        convert: (String?, String, JsonElement) -> JsonElement,
    ): JsonElement = when (node) {
        is JsonObject -> JsonObject(node.mapValues { (key, value) ->
            if (key == DIFFICULTY || key == EVIDENCE) convert(parent, key, value)
            else replaceEvidence(value, key, convert)
        })
        is JsonArray -> JsonArray(node.map { replaceEvidence(it, parent, convert) })
        else -> node
    }

    private fun invalid(): Nothing = throw WritingReviewProtocolException("EVIDENCE_SELECTION_INVALID")
}
