package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*

/** Python 원본 golden을 보존하고 승인된 demand 교차 조건 차이만 명시한다. */
internal object WritingDemandSchemaContract {
    private val rows = listOf(
        Triple("SCOPE_INTERACTION", "PRESENT", "RELATIONS_NOT_INTERDEPENDENT"),
        Triple("SCOPE_INTERACTION", "MISSING", null),
        Triple("SCOPE_INTERACTION", "UNSURE", null),
        Triple("PRECISE_STANCE", "PRESENT", "SCOPE_TOO_ROUTINE"),
        Triple("PRECISE_STANCE", "MISSING", null),
        Triple("PRECISE_STANCE", "UNSURE", null),
        Triple("COHERENT_REGISTER", "PRESENT", "REGISTER_NOT_INTEGRATED"),
        Triple("COHERENT_REGISTER", "MISSING", null),
        Triple("COHERENT_REGISTER", "UNSURE", null),
    )

    /** Python 기준 스키마에서 demand 정의만 아홉 가지 닫힌 조합으로 바꾼 기대 스키마를 반환한다. */
    fun upgrade(original: JsonElement): JsonObject {
        val schema = original.jsonObject
        val definitions = schema.getValue("\$defs").jsonObject
        val demand = definitions.getValue("ProductionDemandCheck").jsonObject
        val baseProperties = demand.getValue("properties").jsonObject

        // 기존 필드를 읽은 다음 각 상태·사유 조합에서 고유하게 바뀌는 허용값과 근거의 최소 수만 바꾼다.
        val variants = rows.map { (code, status, gap) ->
            val gapRule = if (gap == null) buildJsonObject { put("type", "null") } else buildJsonObject {
                put("anyOf", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "string")
                        put("enum", strings(gap))
                    })
                    add(buildJsonObject { put("type", "null") })
                })
            }
            buildJsonObject {
                put("type", "object")
                put("properties", JsonObject(baseProperties + mapOf(
                    "code" to JsonObject(baseProperties.getValue("code").jsonObject + ("enum" to strings(code))),
                    "status" to JsonObject(baseProperties.getValue("status").jsonObject + ("enum" to strings(status))),
                    "gapCode" to gapRule,
                    "evidenceSegmentIds" to JsonObject(baseProperties.getValue("evidenceSegmentIds").jsonObject +
                        ("minItems" to JsonPrimitive(if (status == "UNSURE") 0 else 1))),
                )))
                put("required", demand.getValue("required"))
                put("additionalProperties", false)
            }
        }

        // 전체 정의를 그대로 복사하고 대조 대상으로 승인된 한 정의만 교체한다.
        return JsonObject(schema + ("\$defs" to JsonObject(definitions +
            ("ProductionDemandCheck" to buildJsonObject { put("anyOf", JsonArray(variants)) }))))
    }

    private fun strings(value: String) = JsonArray(listOf(JsonPrimitive(value)))
}
