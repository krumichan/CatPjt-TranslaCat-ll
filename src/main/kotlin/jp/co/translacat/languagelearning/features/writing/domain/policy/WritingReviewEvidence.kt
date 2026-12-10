package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*

/** 번역 검증은 서버가 할당한 ID마다 하나의 선택만 표현한다. */
internal object WritingReviewEvidence {
    private const val DIFFICULTY = "difficultyEvidenceSegmentIds"
    private const val EVIDENCE = "evidenceSegmentIds"

    const val instruction = "For translation reviews, every evidence ID field uses a fixed object, not an array. " +
        "Set each server-provided ID to true if cited and false otherwise, preserving the evidence rules. " +
        "Use only the IDs defined for that field by the response schema."

    /** 기존 근거 ID 배열 스키마를 서버가 지정한 ID별 필수 boolean 객체로 변환한다. */
    fun schema(value: JsonObject): JsonObject = replaceEvidence(value) { _, _, field ->
        val ids = field.jsonObject.getValue("items").jsonObject.getValue("enum").jsonArray
        // 모든 허용 ID를 필수 키로 등록해 임의 ID나 조용히 누락한 응답을 거부하게 한다.
        buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                for (id in ids) put(id.jsonPrimitive.content, buildJsonObject { put("type", "boolean") })
            })
            put("required", ids)
            put("additionalProperties", false)
        }
    }.jsonObject

    /** 필드별로 모든 근거 ID와 boolean을 검증하고 선택된 ID만 서버 순서의 배열로 복원한다. */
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

            // 각각의 판정 위치에 허용된 ID 집합을 결합한 뒤 그 집합과 응답의 실제 키를 정확히 대조한다.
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
