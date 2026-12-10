package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*

/** 기존 Python의 설명 노트 번역 제안과 독립 승인 계약을 유지한다. */
internal object WritingNotePolicy {
    val localizationInstructions: String by lazy { resource("note-localization-system-prompt.txt").trimEnd() }
    val reviewInstructions: String by lazy { resource("note-review-system-prompt.txt").trimEnd() }
    private val reviewPrefix: String by lazy { resource("note-review-prefix.txt") }
    val localizationSchema: JsonObject by lazy {
        Json.parseToJsonElement(resource("note-localization-schema.json")).jsonObject
    }
    private val reviewBaseSchema: JsonObject by lazy {
        Json.parseToJsonElement(resource("note-review-schema.json")).jsonObject
    }

    /** 동일 후보의 원어 설명만 바꾸도록 언어·후보 지문과 과제의 확정 필드를 프롬프트에 제공한다. */
    fun localizationPrompt(
        request: JsonObject,
        draft: WritingCandidateDraft,
        candidateId: String,
        contentHash: String,
    ): String {
        val value = buildJsonObject {
            put("candidateId", candidateId)
            put("contentHash", contentHash)
            put("originLanguage", request.getValue("originLanguage"))
            put("learningLanguage", request.getValue("learningLanguage"))
            put("writingType", request.getValue("writingType"))
            put(
                "content",
                buildJsonObject {
                    put("originText", draft.originText)
                    put("providedFacts", strings(draft.providedFacts))
                    put("requiredIntents", strings(draft.requiredIntents))
                    put("responseConstraints", strings(draft.responseConstraints))
                    put("focusReason", draft.focusReason)
                },
            )
        }

        // 후보 본문의 데이터 구분 문자가 외부 입력 경계를 닫지 않도록 JSON을 이스케이프한다.
        return "<writing-note-data>\n" + value.toString().replace("<", "\\u003c").replace(">", "\\u003e") +
            "\n</writing-note-data>"
    }

    /** 실제 과제와 새 설명 노트를 각각의 근거 ID에 매핑한 독립 검증용 프롬프트를 반환한다. */
    fun reviewPrompt(
        request: JsonObject,
        draft: WritingCandidateDraft,
        candidateId: String,
        contentHash: String,
    ): String {
        val segments = buildList {
            add(segment("O1", "originText", draft.originText))
            for ((prefix, field, values) in listOf(
                Triple("F", "providedFacts", draft.providedFacts),
                Triple("I", "requiredIntents", draft.requiredIntents),
                Triple("C", "responseConstraints", draft.responseConstraints),
            )) values.forEachIndexed { index, text -> add(segment("$prefix${index + 1}", field, text)) }
            add(segment("N1", "focusReason", draft.focusReason))
        }

        // 원문과 안내를 먼저 근거 ID에 묶고 노트를 N1로 고정해 응답에서 설명의 출처를 대조할 수 있게 한다.
        val data = buildJsonObject {
            put("candidateId", candidateId)
            put("contentHash", contentHash)
            put("originLanguage", request.getValue("originLanguage"))
            put("learningLanguage", request.getValue("learningLanguage"))
            put("writingType", request.getValue("writingType"))
            put("segments", JsonArray(segments))
        }
        return reviewPrefix + "<writing-review-data>\n" + data.toString()
            .replace("<", "\\u003c").replace(">", "\\u003e") + "\n</writing-review-data>"
    }

    /** 현재 후보의 원문·안내·노트에 실제 부여되는 근거 ID만 응답에서 선택할 수 있도록 기본 스키마를 좁힌다. */
    fun reviewSchema(draft: WritingCandidateDraft): JsonObject {
        val evidenceIds = buildList {
            add("O1")
            draft.providedFacts.indices.forEach { add("F${it + 1}") }
            draft.requiredIntents.indices.forEach { add("I${it + 1}") }
            draft.responseConstraints.indices.forEach { add("C${it + 1}") }
            add("N1")
        }

        // 프롬프트와 같은 순서로 근거 이름을 만든 뒤 기본 스키마의 해당 필드만 교체한다.
        val properties = reviewBaseSchema.getValue("properties").jsonObject
        val evidence = properties.getValue("evidenceSegmentIds").jsonObject
        val items = evidence.getValue("items").jsonObject
        return JsonObject(
            reviewBaseSchema + ("properties" to JsonObject(
                properties +
                    ("evidenceSegmentIds" to JsonObject(
                        evidence +
                            ("items" to JsonObject(items + ("enum" to strings(evidenceIds)))),
                    )),
            )),
        )
    }

    fun proposal(raw: JsonElement, candidateId: String, contentHash: String): String {
        val value = raw as? JsonObject ?: invalid("NOTE_PROPOSAL_SCHEMA_INVALID")
        if (value.keys != setOf("candidateId", "contentHash", "focusReason")) invalid("NOTE_PROPOSAL_SCHEMA_INVALID")
        if (text(value, "candidateId", 100) != candidateId) invalid("VERIFIER_IDENTITY_MISMATCH")
        if (text(value, "contentHash", 64) != contentHash) invalid("VERIFIER_CONTENT_HASH_MISMATCH")
        return text(value, "focusReason", 1000)
    }

    /** 독립 판정의 후보·지문·근거를 확인해 승인 또는 거부 사유를 반환한다. 모순되는 응답이나 잘못된 필드는 오류다. */
    fun review(raw: JsonElement, candidateId: String, contentHash: String, draft: WritingCandidateDraft): String {
        val value = raw as? JsonObject ?: invalid("NOTE_REVIEW_SCHEMA_INVALID")
        if (value.keys != setOf(
                "candidateId", "contentHash", "confidence", "verdict", "issues",
                "evidenceSegmentIds",
            )
        ) invalid("NOTE_REVIEW_SCHEMA_INVALID")
        if (text(value, "candidateId", 100) != candidateId) invalid("VERIFIER_IDENTITY_MISMATCH")
        if (text(value, "contentHash", 64) != contentHash) invalid("VERIFIER_CONTENT_HASH_MISMATCH")

        // 새 노트에 대한 검사인지 확인한 뒤 신뢰도 범위와 판정을 해석한다.
        val confidence = value["confidence"]
        if (confidence != JsonNull) {
            val number = (confidence as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
                ?: invalid("NOTE_REVIEW_CONFIDENCE_INVALID")
            if (!number.isFinite() || number !in 0.0..1.0) invalid("NOTE_REVIEW_CONFIDENCE_INVALID")
        }
        val verdict = text(value, "verdict", 10)
        if (verdict !in setOf("PASS", "REJECT", "UNSURE")) invalid("NOTE_REVIEW_SCHEMA_INVALID")
        val issues = (value["issues"] as? JsonArray)?.map { it.jsonPrimitive.content }
            ?: invalid("NOTE_REVIEW_SCHEMA_INVALID")
        if (issues.size > 4 || issues.size != issues.toSet().size || issues.any {
                it !in setOf("ORIGIN_LANGUAGE", "ANSWER_LEAK", "UNSUPPORTED_FOCUS_REASON", "INTERNAL_CLAIM")
            }) invalid("NOTE_REVIEW_SCHEMA_INVALID")

        // 확정 판정은 N1을 근거로 포함해야 한다. 실패 목록은 거부 판정에서만 채워 참조가 올바른지 검증한다.
        val evidence = (value["evidenceSegmentIds"] as? JsonArray)?.map { it.jsonPrimitive.content }
            ?: invalid("NOTE_REVIEW_SCHEMA_INVALID")
        val allowed = reviewSchema(draft).getValue("properties").jsonObject.getValue("evidenceSegmentIds")
            .jsonObject.getValue("items").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }.toSet()
        if (evidence.size > 12 || evidence.size != evidence.toSet().size || evidence.any { it !in allowed })
            invalid("VERIFIER_EVIDENCE_SEGMENT_INVALID")
        if (verdict != "UNSURE" && "N1" !in evidence) invalid("NOTE_REVIEW_EVIDENCE_INVALID")
        if ((verdict == "REJECT") != issues.isNotEmpty()) invalid("NOTE_REVIEW_VERDICT_MISMATCH")
        return when (verdict) {
            "PASS" -> "VERIFIED_NOTE_LOCALIZED"
            "REJECT" -> "NOTE_${issues.first()}"
            else -> "NOTE_VERIFIER_UNCERTAIN"
        }
    }

    private fun text(value: JsonObject, name: String, max: Int): String {
        val raw = value[name] as? JsonPrimitive ?: invalid("NOTE_SCHEMA_FIELD_INVALID")
        if (!raw.isString || raw.content.length !in 1..max) invalid("NOTE_SCHEMA_FIELD_INVALID")
        return raw.content
    }

    private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
    private fun segment(id: String, field: String, content: String) = buildJsonObject {
        put("id", id); put("field", field); put("text", content)
    }

    private fun resource(name: String) = requireNotNull(javaClass.getResource("/writing/$name"))
        .readText().replace("\r\n", "\n")

    private fun invalid(code: String): Nothing = throw WritingReviewProtocolException(code)
}
