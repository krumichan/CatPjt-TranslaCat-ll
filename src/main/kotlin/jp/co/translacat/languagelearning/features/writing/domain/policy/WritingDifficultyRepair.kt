package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.text.Normalizer

internal data class WritingRepairObservation(val code: String, val evidenceIds: List<String>)

/** 밴드 4 후보의 한 차례 밴드 5 보정 계획이다. 보정 결과의 목표 밴드는 별도 재검증에서 판정한다. */
internal data class WritingDifficultyRepairPlan(
    val original: WritingCandidateDraft,
    val originalHash: String,
    val order: Int,
    val writingType: WritingType,
    val missing: List<WritingRepairObservation>,
    val gaps: List<WritingRepairObservation>,
) {
    fun requireBinding(request: JsonObject) {
        require(
            order > 0 && request.getValue("writingType").jsonPrimitive.content == writingType.name &&
                originalHash == WritingCandidatePolicy.contentHash(request, original),
        ) { "DIFFICULTY_REPAIR_BINDING_INVALID" }
    }

    /** 보정 결과가 허용 범위를 벗어나거나 실제 과제를 바꾸지 않았으면 거부 코드를 반환한다. 계획과 원본 식별이 다르면 예외다. */
    fun changeReason(request: JsonObject, revised: WritingCandidateDraft): String? {
        requireBinding(request)
        if (revised.keywords != original.keywords || revised.focusMetrics != original.focusMetrics)
            return "DIFFICULTY_REPAIR_SCOPE_CHANGED"
        val old = original.metadata
        val current = revised.metadata
        if (
            old.scenarioCategory != current.scenarioCategory
            || old.communicativeIntent != current.communicativeIntent
            || old.taskArchetype != current.taskArchetype
            || old.lexicalFocusCodes != current.lexicalFocusCodes
            || old.requiresBackgroundKnowledge != current.requiresBackgroundKnowledge
        )
            return "DIFFICULTY_REPAIR_SCOPE_CHANGED"

        // 보존해야 할 주제와 분류를 확인한 뒤 본문·안내를 비교해 공백 차이만 있는 후보는 보정으로 세지 않는다.
        fun normalized(value: WritingCandidateDraft): JsonObject = buildJsonObject {
            fun clean(text: String) = Regex("\\s+").replace(Normalizer.normalize(text, Normalizer.Form.NFC), " ").trim()
            put("originText", clean(value.originText))
            put("providedFacts", JsonArray(value.providedFacts.map { JsonPrimitive(clean(it)) }))
            put("requiredIntents", JsonArray(value.requiredIntents.map { JsonPrimitive(clean(it)) }))
            put("responseConstraints", JsonArray(value.responseConstraints.map { JsonPrimitive(clean(it)) }))
        }
        if (normalized(original) == normalized(revised)) return "DIFFICULTY_REPAIR_UNCHANGED"
        return null
    }

    /** 원래 후보, 수정본, 대상 슬롯과 검증 관측을 정규 JSON으로 결속한 SHA-256을 반환한다. */
    fun revisionHash(request: JsonObject, revised: WritingCandidateDraft): String {
        requireBinding(request)
        fun observations(values: List<WritingRepairObservation>) = JsonArray(
            values.map { row ->
                JsonArray(listOf(JsonPrimitive(row.code), strings(row.evidenceIds)))
            },
        )


        // 새 본문에 대한 지문도 포함해 같은 계획으로 생성한 다른 후보의 검증 결과를 구분한다.
        val value = buildJsonObject {
            put("policy", "writing-difficulty-targeted-repair-v2")
            put("base", originalHash)
            put("revised", WritingCandidatePolicy.contentHash(request, revised))
            put("slot", order)
            put("missing", observations(missing))
            put("gaps", observations(gaps))
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(WritingCandidatePolicy.canonicalJson(value).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** 수정 후보의 결속 해시와 독립 검사에서 비교할 비공개 원래 과제를 반환한다. */
    fun reviewPayload(request: JsonObject, revised: WritingCandidateDraft): JsonObject = buildJsonObject {
        put("revisionHash", revisionHash(request, revised))

        // 검증은 전후 의미를 대조할 수 있어야 하므로 원본은 검증 입력에 넣되 공개 과제 표시에서는 제외한다.
        put(
            "originalTask",
            buildJsonObject {
                put("id", "B0")
                put("learnerVisible", false)
                put("task", taskContent(original))
            },
        )
    }

    /** 현재 계획에 대한 한 개 보정 후보의 스키마를 만들고 기존 키워드·지표와 분류의 허용 범위를 고정한다. */
    fun generationSchema(request: JsonObject): JsonObject {
        requireBinding(request)
        val band = 5
        var schema = WritingGenerationSchema.build(
            request, writingType, band,
            request.getValue("originLanguage").jsonPrimitive.content,
        )
        schema = schema.patch(listOf("properties", "items", "minItems"), JsonPrimitive(1))
        schema = schema.patch(listOf("properties", "items", "maxItems"), JsonPrimitive(1))

        // 결과 개수를 하나로 줄인 뒤 변경할 수 없는 항목의 길이와 허용값을 원래 후보에서 가져온다.
        val draftPath = listOf("\$defs", "WritingDraft", "properties")
        schema = schema.patch(draftPath + listOf("keywords", "minItems"), JsonPrimitive(original.keywords.size))
        schema = schema.patch(draftPath + listOf("keywords", "maxItems"), JsonPrimitive(original.keywords.size))
        if (original.keywords.isNotEmpty())
            schema = schema.patch(draftPath + listOf("keywords", "items", "enum"), strings(original.keywords))
        schema = schema.patch(draftPath + listOf("focusMetrics", "minItems"), JsonPrimitive(original.focusMetrics.size))
        schema = schema.patch(draftPath + listOf("focusMetrics", "maxItems"), JsonPrimitive(original.focusMetrics.size))
        schema = schema.patch(
            draftPath + listOf("focusMetrics", "items"),
            buildJsonObject {
                put("type", "string"); put("enum", strings(original.focusMetrics))
            },
        )
        schema = schema.patch(
            listOf("\$defs", "ScenarioCategory", "enum"), strings(listOf(original.metadata.scenarioCategory)),
        )
        schema = schema.patch(
            listOf("\$defs", "CommunicativeIntent", "enum"), strings(listOf(original.metadata.communicativeIntent)),
        )

        // 장면과 의도에 이어 세부 과제 형식과 초점 코드도 원본에 연결한다.
        val metadataPath = listOf("\$defs", "DraftDiversityMetadata", "properties")
        schema = schema.patch(
            metadataPath + listOf("taskArchetype", "enum"),
            strings(listOf(original.metadata.taskArchetype)),
        )
        val lexical = original.metadata.lexicalFocusCodes
        schema = schema.patch(metadataPath + listOf("lexicalFocusCodes", "minItems"), JsonPrimitive(lexical.size))
        schema = schema.patch(metadataPath + listOf("lexicalFocusCodes", "maxItems"), JsonPrimitive(lexical.size))
        if (lexical.isNotEmpty())
            schema = schema.patch(metadataPath + listOf("lexicalFocusCodes", "items", "enum"), strings(lexical))
        return schema
    }

    /** 원래 후보와 누락 관계별 승인 작업을 결속한 한 차례의 난이도 보정 프롬프트를 생성한다. */
    fun generationPrompt(request: JsonObject): String {
        requireBinding(request)
        val originLanguage = request.getValue("originLanguage").jsonPrimitive.content
        val learningLanguage = request.getValue("learningLanguage").jsonPrimitive.content
        val operations = Json.parseToJsonElement(resource("repair-operations.json")).jsonObject

        // 원래 언어와 슬롯 제약을 먼저 고정해 검증된 누락·간극 작업만 모델에 보이도록 한다.
        val payload = buildJsonObject {
            put("originLanguage", originLanguage)
            put("learningLanguage", learningLanguage)
            put("writingType", writingType.name)
            put("selectedKeywords", request["selectedKeywords"] ?: JsonArray(emptyList()))
            put("difficultySpec", WritingGenerationPrompt.specPayload(originLanguage, writingType, 5))
            put("writingDiversityPlan", WritingDiversityPolicy.plan(request).payload())
            put(
                "sourceLanguageContract",
                WritingGenerationPrompt.sourceLanguageContract(originLanguage, learningLanguage),
            )
            put(
                "difficultyRepair",
                buildJsonObject {
                    put("policyVersion", "writing-difficulty-targeted-repair-v2")
                    put("baseContentHash", originalHash)
                    put("originalDraft", draftJson(original))
                    put(
                        "operations",
                        JsonArray(
                            buildList {
                                for (row in missing) add(operation(row, operations.getValue("missing").jsonObject))
                                for (row in gaps) add(operation(row, operations.getValue("gaps").jsonObject))
                            },
                        ),
                    )
                },
            )
        }

        // JSON을 정규 직렬화하고 꺾쇠를 이스케이프해 고정 프롬프트 경계와 후보 텍스트를 구별한다.
        return resource("repair-generation-prefix.txt").replace("\r\n", "\n") +
            "<learning-data>\n" + WritingCandidatePolicy.canonicalJson(payload)
            .replace("<", "\\u003c").replace(">", "\\u003e") + "\n</learning-data>"
    }

    private fun operation(row: WritingRepairObservation, definitions: JsonObject) = buildJsonObject {
        put("code", row.code)
        put("evidenceSegmentIds", strings(row.evidenceIds))
        put("instruction", definitions.getValue(row.code))
    }

    companion object {
        /** 목표 5와 관측 4의 교정 가능한 불일치만 계획으로 만든다. 검증이 모호하거나 근거가 없으면 null이다. */
        fun plan(
            request: JsonObject,
            original: WritingCandidateDraft,
            order: Int,
            writingType: WritingType,
            targetBand: Int,
            review: WritingReview,
        ): WritingDifficultyRepairPlan? {
            if (targetBand != 5 || review.difficultyStatus != "ASSESSED" || review.estimatedBand != 4 ||
                review.verdict != "PASS" || review.issues.isNotEmpty() || review.observedType != writingType.name ||
                review.checks.any { it.status != "PASS" }
            ) return null

            // 과제 품질 검사를 먼저 통과한 후보에서만 관측된 누락과 의미 차이를 보정 대상에 넣는다.
            val checks = review.demands ?: return null
            if (checks.any { it.status == "UNSURE" }) return null
            val missing = checks.filter { it.status == "MISSING" }
                .map { WritingRepairObservation(it.code, it.evidenceIds) }
            val gaps = checks.mapNotNull { it.gapCode?.let { gap -> WritingRepairObservation(gap, it.evidenceIds) } }
            if (missing.isEmpty() && gaps.isEmpty()) return null
            return WritingDifficultyRepairPlan(
                original, WritingCandidatePolicy.contentHash(request, original),
                order, writingType, missing, gaps,
            )
        }

        fun draftJson(value: WritingCandidateDraft): JsonObject = buildJsonObject {
            put("originText", value.originText)
            put("keywords", strings(value.keywords))
            put("focusMetrics", strings(value.focusMetrics))
            put("focusReason", value.focusReason)
            put("providedFacts", strings(value.providedFacts))
            put("requiredIntents", strings(value.requiredIntents))
            put("responseConstraints", strings(value.responseConstraints))
            put("diversityMetadata", WritingCandidatePolicy.metadata(value.metadata))
        }

        fun taskContent(value: WritingCandidateDraft): JsonObject = buildJsonObject {
            put("originText", value.originText)
            put("providedFacts", strings(value.providedFacts))
            put("requiredIntents", strings(value.requiredIntents))
            put("responseConstraints", strings(value.responseConstraints))
        }

        private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
        private fun resource(name: String) = requireNotNull(javaClass.getResource("/writing/$name")).readText()
        private fun JsonObject.patch(path: List<String>, value: JsonElement): JsonObject {
            val head = path.first()
            val replacement = if (path.size == 1) value else
                getValue(head).jsonObject.patch(path.drop(1), value)
            return JsonObject(this + (head to replacement))
        }
    }
}
