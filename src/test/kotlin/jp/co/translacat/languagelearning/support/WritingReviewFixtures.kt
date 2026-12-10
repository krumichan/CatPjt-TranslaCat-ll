package jp.co.translacat.languagelearning.support

import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import kotlinx.serialization.json.*

/** 과거 배열형 합성 응답을 새 스키마로 전송하되 잘못된 근거는 고치지 않는다. */
internal fun ModelExecutionPort.withWritingReviewFixtures(): ModelExecutionPort = ModelExecutionPort { command ->
    val response = execute(command)
    val fields = command.responseSchema?.get("properties") as? JsonObject
    val difficulty = fields?.get("difficultyEvidenceSegmentIds") as? JsonObject
    val ids = (difficulty?.get("required") as? JsonArray)?.map { it.jsonPrimitive.content }
    if (command.schemaName != "writing_task_review" || ids == null) response
    else response.copy(output = encodeReviewEvidence(response.output, ids))
}

/** 이전 fixture의 근거 배열을 상위 필드별 허용 ID의 불리언 맵으로 변환한다. 유효하지 않은 배열은 원본 형태를 유지해 거부 시험에서 검증할 수 있게 한다. */
private fun encodeReviewEvidence(value: JsonElement, ids: List<String>, parent: String? = null): JsonElement =
    when (value) {
        is JsonArray -> JsonArray(value.map { encodeReviewEvidence(it, ids, parent) })
        is JsonObject -> JsonObject(value.mapValues { (key, field) ->
            val allowed = when {
                key == "difficultyEvidenceSegmentIds" -> ids
                key != "evidenceSegmentIds" -> null
                parent == "checks" -> ids + "N1"
                parent == "productionDemandChecks" -> ids
                parent == "revisionPreservation" -> listOf("B0") + ids
                parent == "sourcePreservation" -> listOf("S0", "O1")
                else -> null
            }

            // 현재 맥락의 근거 배열만 치환한다. 다른 필드는 재귀적으로 찾아 올바른 부모 분류를 전달한다.
            if (allowed == null) encodeReviewEvidence(field, ids, key)
            else if (field is JsonArray && field.all { it is JsonPrimitive && it.isString } &&
                field.distinct().size == field.size && field.all { it.jsonPrimitive.content in allowed }
            ) {
                val selected = field.map { it.jsonPrimitive.content }.toSet()
                buildJsonObject { for (id in allowed) put(id, id in selected) }
            } else field
        })
        else -> value
    }
