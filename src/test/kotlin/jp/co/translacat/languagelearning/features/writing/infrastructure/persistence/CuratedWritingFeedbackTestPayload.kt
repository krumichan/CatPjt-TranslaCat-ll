package jp.co.translacat.languagelearning.features.writing.infrastructure.persistence

import jp.co.translacat.languagelearning.shared.ai.ModelExecutionCommand
import kotlinx.serialization.json.*

/** 전달·저장 회귀용 합성 근거다. 실제 문장 의미를 평가하는 Provider로 보고하지 않는다. */
internal object CuratedWritingFeedbackTestPayload {
    fun answer(input: JsonObject): String {
        val value = input.getValue("learnerAnswer")
        return if (value is JsonObject) value.getValue("text").jsonPrimitive.content else value.jsonPrimitive.content
    }

    /** 요청 계약을 독립 근거·보정·기존 V11 경로로 나눠 합성 응답을 반환한다. 독립 응답에는 요청한 경우에만 언어형태 근거 필드를 둔다. */
    fun v12Response(command: ModelExecutionCommand, invalid: Boolean = false): JsonObject {
        val input = Json.parseToJsonElement(command.messages.single().content).jsonObject

        // 같은 포트가 받는 스키마를 먼저 구분해 다른 단계 응답을 합성하는 것을 방지한다.
        if (command.schemaName == "curated_writing_feedback_repair") return repairResponse(input, invalid)
        if (command.schemaName != "writing_independent_evidence") return v11Response(input, invalid)

        // 실제 모델의 의미 판단을 흉내 내지 않고 테스트 답안의 정확한 원문을 구조 근거로 제공한다.
        val requirements = input.getValue("task").jsonObject.getValue("requirements").jsonObject.keys
        val answer = answer(input)
        return buildJsonObject {
            put("statuses", buildJsonObject { requirements.forEach { put(it, "MET") } })
            put("evidence", buildJsonObject {
                requirements.forEach { put(it, buildJsonArray { add(answer) }) }
            })
            if (command.responseSchema?.get("properties")?.jsonObject?.containsKey("languageFormErrors") == true) {
                put("languageFormErrors", buildJsonArray {})
            }
        }
    }

    /** 합성 V11 응답을 구간 끝점과 권한 연결 중심의 보정 응답으로 변환한다. 오류 모드는 요구 관찰을 비운다. */
    fun repairResponse(input: JsonObject, invalid: Boolean = false): JsonObject {
        // 서버 조립 경로를 시험하는 합성 출력이다. 문장 의미를 판단하는 모델을 대신하지 않는다.
        val base = v11Response(input, invalid)
        val task = input.getValue("task").jsonObject
        val requirements = task.getValue("requirements").jsonArray.map { it.jsonObject }
        val firstUnit = requirements.first().getValue("sourceUnits").jsonArray.first().jsonObject.getValue("id")
        val authorityIds = (task.getValue("explicitTaskFacts").jsonArray +
            task.getValue("prescribedConditions").jsonArray).map { it.jsonObject.getValue("id").jsonPrimitive.content }

        // 원래 관찰에서 필요한 값을 읽은 뒤 보정 스키마의 구간 끝점과 권한 참조를 조립한다.
        return JsonObject(base + mapOf(
            "observations" to buildJsonObject {
                if (!invalid) requirements.forEach { requirement ->
                    val id = requirement.getValue("id").jsonPrimitive.content
                    val old = base.getValue("observations").jsonObject.getValue(id).jsonObject
                    val part = old.getValue("parts").jsonArray.single().jsonObject
                    val units = requirement.getValue("sourceUnits").jsonArray
                    put(id, buildJsonObject {
                        put("unitEnds", buildJsonObject {
                            units.forEachIndexed { index, unit ->
                                put(unit.jsonObject.getValue("id").jsonPrimitive.content,
                                    if (index == units.lastIndex) JsonObject(part - setOf("id", "taskFactIds", "taskConditionIds"))
                                    else JsonNull)
                            }
                        })
                        put("relationChecks", old.getValue("relationChecks"))
                    })
                }
            },
            "authorityLinks" to buildJsonObject {
                authorityIds.forEach { put(it, buildJsonArray { add(firstUnit) }) }
            },
        ))
    }

    /** 첫 답안 구간의 원문과 과제의 요구·사실·조건을 연결한 구조 검증용 V11 응답을 반환한다. */
    fun v11Response(input: JsonObject, invalid: Boolean = false): JsonObject {
        // 구조/저장 회귀용 합성 답안이다. 실제 의미 충족 여부를 보장하는 근거로 사용하지 않는다.
        val segment = input.getValue("learnerAnswer").jsonObject.getValue("segments").jsonArray.first().jsonObject
        val requirements = input.getValue("task").jsonObject.getValue("requirements").jsonArray
        val facts = input.getValue("task").jsonObject.getValue("explicitTaskFacts").jsonArray
        val conditions = input.getValue("task").jsonObject.getValue("prescribedConditions").jsonArray

        // 먼저 정해진 O1 관찰을 만든 뒤 각 요구가 그 관찰을 참조하도록 채운다.
        return buildJsonObject {
            put("answerObservations", buildJsonArray { add(buildJsonObject {
                put("id", "O1")
                put("segmentId", segment.getValue("id"))
                put("quote", segment.getValue("text"))
                put("meaning", "学習者が文を述べた")
                put("kind", "STATE")
                put("modality", "AFFIRMED")
            }) })
            put("observations", buildJsonObject {
                if (!invalid) requirements.forEach { raw ->
                    val requirement = raw.jsonObject
                    val id = requirement.getValue("id").jsonPrimitive.content
                    put(id, buildJsonObject {
                        put("unitAssignments", buildJsonObject {
                            requirement.getValue("sourceUnits").jsonArray.forEach { unit ->
                                put(unit.jsonObject.getValue("id").jsonPrimitive.content, "$id.S1")
                            }
                        })
                        put("parts", buildJsonArray { add(buildJsonObject {
                            put("id", "$id.S1")
                            put("status", "PRESENT")
                            put("answerObservationIds", buildJsonArray { add("O1") })
                            put("taskFactIds", JsonArray(facts.map { it.jsonObject.getValue("id") }))
                            put("taskConditionIds", JsonArray(conditions.map { it.jsonObject.getValue("id") }))
                        }) })
                        put("relationChecks", buildJsonObject {
                            listOf("causality", "chronology", "specificity", "stance").forEach {
                                put(it, "PRESERVED")
                            }
                        })
                    })
                }
            })
            put("necessaryCorrections", buildJsonArray {})
            put("optionalAlternatives", buildJsonArray {})
            put("uncertainties", buildJsonArray {})
        }
    }

    /** 각 요구에 기존 V8 관찰과 빈 교정 배열을 돌려준다. 오류 모드에서는 요구 관찰을 비워 검증 실패를 재현한다. */
    fun v8Response(input: JsonObject, invalid: Boolean = false): JsonObject {
        // 활성 v8 계약을 합성한다. v9는 실제 출력 별도 재생 테스트에서만 검증한다.
        return buildJsonObject {
            put("observations", buildJsonArray {
                if (!invalid) input.getValue("task").jsonObject.getValue("requirements").jsonArray
                    .forEach { add(observation(input, it.jsonObject)) }
            })
            put("necessaryCorrections", buildJsonArray {})
            put("optionalAlternatives", buildJsonArray {})
            put("uncertainties", buildJsonArray {})
        }
    }

    /** 요구에 단위 ID가 있으면 경계를 붙이고, 없으면 기존 문구를 사용해 첫 답안 구간을 인용한 한 건을 돌려준다. */
    fun observation(input: JsonObject, requirement: JsonObject): JsonObject {
        val task = input.getValue("task").jsonObject
        val segment = input.getValue("learnerAnswer").jsonObject.getValue("segments").jsonArray.first().jsonObject
        return buildJsonObject {
            put("requirementId", requirement.getValue("id"))
            put("requirementParts", buildJsonArray { add(buildJsonObject {
                // 원본 요구의 형태를 먼저 확인해 단위가 없는 데이터에 존재하지 않는 경계를 만들지 않는다.
                val units = requirement["sourceUnits"]?.jsonArray
                if (units == null) {
                    put("requirementQuote", requirement.getValue("text"))
                } else {
                    put("startUnitId", units.first().jsonObject.getValue("id"))
                    put("endUnitId", units.last().jsonObject.getValue("id"))
                    put("taskConditionIds", JsonArray(task.getValue("prescribedConditions").jsonArray.map { it.jsonObject.getValue("id") }))
                }
                put("status", "PRESENT")
                put("evidence", buildJsonArray { add(buildJsonObject {
                    put("segmentId", segment.getValue("id")); put("quote", segment.getValue("text"))
                }) })
                put("taskFactIds", JsonArray(task.getValue("explicitTaskFacts").jsonArray.map { it.jsonObject.getValue("id") }))
            }) })
            put("relationChecks", buildJsonObject {
                listOf("causality", "chronology", "specificity", "stance").forEach { put(it, "PRESERVED") }
            })
        }
    }
}
