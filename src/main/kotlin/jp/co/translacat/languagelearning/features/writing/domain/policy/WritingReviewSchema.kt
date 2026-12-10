package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import kotlinx.serialization.json.*

/** 현재 Python Pydantic 계약을 LL 리소스와 문항별 근거 ID로 구성한다. */
internal object WritingReviewSchema {
    /** 후보 식별·해시, 문항의 근거 범위와 유형별 관측을 현재 검증 응답 스키마에 결속한다. 두 복구 해시는 함께 받을 수 없다. */
    fun build(
        draft: WritingDraftEvidence,
        candidateId: String,
        contentHash: String,
        revisionHash: String? = null,
        recoveryHash: String? = null,
        writingType: WritingType = WritingType.TRANSLATION,
    ): JsonObject {
        require(candidateId.length in 1..100)
        require(Regex("[a-f0-9]{64}").matches(contentHash))
        require(revisionHash == null || Regex("[a-f0-9]{64}").matches(revisionHash))
        require(recoveryHash == null || Regex("[a-f0-9]{64}").matches(recoveryHash))
        require(revisionHash == null || recoveryHash == null)

        // 검증 종류에 맞는 기본 Schema를 고르고 응답의 후보 ID와 내용 hash를 고정한다.
        val resource = when {
            revisionHash != null -> "/writing/repaired-review-schema.json"
            recoveryHash != null -> "/writing/recovered-review-base-schema.json"
            else -> "/writing/task-review-schema.json"
        }
        val base = checkNotNull(javaClass.getResourceAsStream(resource))
            .bufferedReader().use { Json.parseToJsonElement(it.readText()) }

        // 평가 노트도 점검에는 쓸 수 있다. 과제 난이도 근거는 실제 본문과 안내 ID로 제한한다.
        val taskIds = draft.orderedSegmentIds.filterNot { it == "N1" }
        var schema = base
        schema = schema.putAt(listOf("properties", "candidateId", "enum"), enum(candidateId))
        schema = schema.putAt(listOf("properties", "contentHash", "enum"), enum(contentHash))
        schema = schema.putAt(listOf("properties", "difficultyEvidenceSegmentIds", "items", "enum"), enum(taskIds))
        schema = schema.putAt(
            listOf("\$defs", "CriterionCheck", "properties", "evidenceSegmentIds", "items", "enum"),
            enum(draft.orderedSegmentIds),
        )
        schema = schema.putAt(
            listOf("\$defs", "ProductionDemandCheck", "properties", "evidenceSegmentIds", "items", "enum"),
            enum(taskIds),
        )
        // 파서의 기존 code/status/gap 결합과 확정 상태의 근거 요구를 Provider Schema에도 표현한다.
        val demand = schema.jsonObject.getValue("\$defs").jsonObject.getValue("ProductionDemandCheck").jsonObject
        val demandVariants = listOf(
            "SCOPE_INTERACTION" to "RELATIONS_NOT_INTERDEPENDENT",
            "PRECISE_STANCE" to "SCOPE_TOO_ROUTINE",
            "COHERENT_REGISTER" to "REGISTER_NOT_INTEGRATED",
        ).flatMap { (code, gap) ->
            listOf("PRESENT", "MISSING", "UNSURE").map { status ->
                var properties: JsonElement = demand.getValue("properties")
                properties = properties.putAt(listOf("code", "enum"), enum(code))
                properties = properties.putAt(listOf("status", "enum"), enum(status))
                properties = properties.putAt(listOf("gapCode"), if (status == "PRESENT") buildJsonObject {
                    put("anyOf", buildJsonArray {
                        add(buildJsonObject { put("type", "string"); put("enum", enum(gap)) })
                        add(buildJsonObject { put("type", "null") })
                    })
                } else buildJsonObject { put("type", "null") })
                properties = properties.putAt(
                    listOf("evidenceSegmentIds", "minItems"), JsonPrimitive(if (status == "UNSURE") 0 else 1),
                )
                buildJsonObject {
                    put("type", "object")
                    put("properties", properties)
                    put("required", demand.getValue("required"))
                    put("additionalProperties", false)
                }
            }
        }
        schema = schema.putAt(
            listOf("\$defs", "ProductionDemandCheck"),
            buildJsonObject { put("anyOf", JsonArray(demandVariants)) },
        )

        // 보정본과 원문 복구본의 추가 증거는 각각 별도 결합값으로 제한한다.
        if (recoveryHash != null) {
            schema = schema.putAt(listOf("properties", "recoveryHash", "enum"), enum(recoveryHash))
        }
        if (revisionHash != null) {
            schema = schema.putAt(listOf("properties", "revisionHash", "enum"), enum(revisionHash))
            schema = schema.putAt(
                listOf("properties", "productionDemandChecks"),
                buildJsonObject {
                    put("type", "array")
                    put("minItems", 3)
                    put("maxItems", 3)
                    put("items", buildJsonObject { put("\$ref", "#/\$defs/ProductionDemandCheck") })
                },
            )
            val preservation = schema.jsonObject.getValue("\$defs").jsonObject
                .getValue("RevisionPreservationCheck").jsonObject
            val variants = listOf("PASS", "FAIL", "UNSURE").map { status ->
                var properties: JsonElement = preservation.getValue("properties")
                properties = properties.putAt(listOf("status", "enum"), enum(status))
                properties =
                    properties.putAt(listOf("evidenceSegmentIds", "items", "enum"), enum(listOf("B0") + taskIds))
                properties = properties.putAt(
                    listOf("issues", if (status == "FAIL") "minItems" else "maxItems"),
                    JsonPrimitive(if (status == "FAIL") 1 else 0),
                )
                if (status != "UNSURE") {
                    properties = properties.putAt(listOf("evidenceSegmentIds", "minItems"), JsonPrimitive(2))
                }
                buildJsonObject {
                    put("type", "object")
                    put("properties", properties)
                    put("required", preservation.getValue("required"))
                    put("additionalProperties", false)
                }
            }
            schema = schema.putAt(
                listOf("\$defs", "RevisionPreservationCheck"),
                buildJsonObject { put("anyOf", JsonArray(variants)) },
            )
        }
        // 유형별 실제 과제 관측을 band 앞에 요구한다. 기존 판정·보정·복구 Schema는 그대로 결합한다.
        val observation = when (writingType) {
            WritingType.FREE -> "contentChoiceObservation" to buildJsonObject {
                put("status", buildJsonObject {
                    put("type", "string")
                    put("enum", enum(listOf("SUBSTANTIVE_CHOICE", "EXPRESSION_ONLY", "UNSURE")))
                })
                put("choiceDescription", observedText())
                put("evidenceSegmentIds", observationIds(taskIds))
            }
            WritingType.GUIDED -> "productionObservation" to buildJsonObject {
                put("minimumRequiredMeaning", observedText())
                put("necessaryRelations", observedText())
                put("evidenceSegmentIds", observationIds(taskIds))
            }
            WritingType.TRANSLATION -> null
        }
        if (observation != null) {
            val properties = schema.jsonObject.getValue("properties").jsonObject
            val observedSchema = buildJsonObject {
                put("type", "object")
                put("properties", observation.second)
                put("required", enum(observation.second.keys.toList()))
                put("additionalProperties", false)
            }
            schema = schema.putAt(
                listOf("properties"),
                JsonObject(linkedMapOf(observation.first to observedSchema) + properties),
            )
            schema = schema.putAt(
                listOf("required"),
                JsonArray(listOf(JsonPrimitive(observation.first)) + schema.jsonObject.getValue("required").jsonArray),
            )
        }

        // 요청 종류의 관측과 근거 정의가 모두 연결된 스키마를 실제 모델 계약으로 사용한다.
        return schema.jsonObject
    }

    private fun observedText() = buildJsonObject {
        put("type", "string")
        put("minLength", 1)
    }

    private fun observationIds(taskIds: List<String>) = buildJsonObject {
        put("type", "array")
        put("minItems", 1)
        put("maxItems", 12)
        put("items", buildJsonObject {
            put("type", "string")
            put("enum", enum(taskIds))
        })
    }

    private fun enum(value: String): JsonArray = enum(listOf(value))
    private fun enum(values: List<String>): JsonArray = JsonArray(values.map(::JsonPrimitive))

    private fun JsonElement.putAt(path: List<String>, value: JsonElement): JsonElement {
        require(path.isNotEmpty())
        val objectValue = jsonObject
        val head = path.first()
        val next = if (path.size == 1) value else objectValue.getValue(head).putAt(path.drop(1), value)
        return JsonObject(objectValue + (head to next))
    }
}
