package jp.co.translacat.languagelearning.features.practice.domain

import kotlinx.serialization.json.*
import java.text.Normalizer

internal object ReadingContentPolicy {
    private val json = Json { encodeDefaults = true }

    /** 요청 모드와 지문 순서에 맞는 모델 JSON을 검증해 지문 및 문항 계획을 반환한다.
     * 거절 시 입력 원문 대신 고정된 재생성 사유를 담은 PracticeFailure를 던진다.
     */
    fun passage(request: ReadingRequest, firstOrder: Int, raw: JsonElement): ReadingPassage {
        val body = raw as? JsonObject ?: invalid("Return a passage object in the required schema.")
        val id = body.string("passageId")
        val text = body.string("passageText").trim()
        if (id != (if (firstOrder == 1) "p1" else "p2") || text.isBlank()) {
            invalid("Return the requested passageId and a non-blank passageText.")
        }
        passageLanguage(request.learningLanguage, text)

        // 표면 길이를 새 난이도 기준으로 쓰지 않고 기존 문단 간 의존 조건만 유지한다.
        val demand =
            ReadingAssets.passageRecipe(request.mode, request.complexityBand).getValue("passageDemand").jsonObject
        if (demand.getValue("crossParagraphDependencyRequired").jsonPrimitive.boolean &&
            Regex("\\r?\\n\\s*\\r?\\n").split(text).count { it.isNotBlank() } < 2
        ) invalid("Use at least two paragraphs when the passage requires cross-paragraph evidence.")

        // 문맥 추론은 지문을 여기서 고정한다. 이후 슬롯 실패는 이 문자열과 문장 ID를 바꾸지 않는다.
        if (request.mode == "CONTEXT_INFERENCE") {
            if (body.keys != setOf("passageId", "passageText")) invalid("Return only passageId and passageText.")
            val sentences = ReadingSemantics.evidence(id, text)
            if (sentences.size < 2) invalid("Provide multiple sentences with distinct contextual cues.")
            return ReadingPassage(id, text, emptyList(), sentences)
        }

        // 문항 계획을 서버 슬롯과 먼저 맞춰, 이후 검증에서 각 단서의 요구 난이도와 순서를 확정한다.
        val plans = (body["questionPlans"] as? JsonArray)
            ?.map { it as? JsonObject ?: invalid("Return one questionPlans object per planned question.") }
            ?: invalid("Return a questionPlans array.")
        val slots = ReadingPrompts.slots(request, firstOrder)
        if (plans.map { it.integer("globalOrder") } != slots.map { it.globalOrder }) {
            invalid("Match the questionPlans orders and count exactly to plannedQuestionSlots.")
        }
        val focuses = mutableSetOf<String>()
        plans.zip(slots).forEach { (plan, slot) ->
            val clue = plan.string("clueQuote")
            val focus = normalized(plan.string("questionFocus"))
            if (
                plan.string("skillTag") != slot.skillTag ||
                plan.string("difficulty") != slot.difficulty.name ||
                plan.integer("complexityBand") != slot.complexityBand ||
                clue.isBlank() ||
                clue !in text ||
                focus.isBlank() ||
                !focuses.add(focus)
            ) invalid("Preserve each slot's skill, difficulty and band. Quote its exact passage clue and use a distinct focus.")
            if (slot.skillTag in setOf("INFERENCE", "CONTEXT_INFERENCE")) {
                val inference = plan.string("unstatedInference").trim()
                if (inference.isEmpty() || normalized(inference) in normalized(text)) {
                    invalid("Each inference must be non-blank and unstated in the passage.")
                }
                passageLanguage(request.learningLanguage, inference)
            }
        }

        // B1은 기존의 숨은 추론 계획과 실제 단서 결합을 검사한다.
        if (request.mode == "COMPREHENSION" && request.complexityBand == 1) {
            val clue = body.string("inferenceClueQuote").trim()
            val inference = body.string("unstatedInference").trim()
            if (clue.isEmpty() || inference.isEmpty() || clue !in text || normalized(inference) in normalized(
                    text,
                )
            ) invalid()
            language(request.learningLanguage, listOf(inference))
        }
        return ReadingPassage(id, text, plans)
    }

    /** 지문과 추론은 같은 학습 언어 기준으로 검사하며 재시도 사유에 입력 내용을 포함하지 않는다. */
    private fun passageLanguage(learningLanguage: String, text: String) {
        try {
            language(learningLanguage, listOf(text))
        } catch (failure: PracticeFailure) {
            throw PracticeFailure(failure.code, failure.status, "Use only the requested learning language.")
        }
    }

    /** 모델 문항에 서버 슬롯의 순서·난이도·라벨을 입혀 게시 가능한 문항을 반환한다.
     * 지문 근거나 이전 슬롯과의 중복 조건이 맞지 않으면 PracticeFailure로 거절한다.
     */
    fun candidate(
        request: ReadingRequest,
        firstOrder: Int,
        slot: ReadingSlot,
        passage: ReadingPassage,
        raw: JsonObject,
        previous: List<PracticeQuestionContent>,
    ): PracticeQuestionContent {
        // 모델 순서와 B1의 단서를 먼저 대조한다. 서버 값으로 덮어쓰면 모델이 다른 슬롯을 답한 사실을 놓친다.
        val localOrder = slot.globalOrder - firstOrder + 1
        if (raw.integer("order") != localOrder) invalid()
        if (request.mode == "COMPREHENSION" && request.complexityBand == 1 && slot.skillTag == "INFERENCE") {
            val plan = passage.plans.single { it.integer("globalOrder") == slot.globalOrder }
            val clue = raw.string("inferenceClueQuote").trim()
            val inference = raw.string("unstatedInference").trim()
            if (clue.isBlank() || clue !in passage.text || inference.isBlank() || normalized(inference) in normalized(
                    passage.text,
                ) ||
                clue != plan.string("clueQuote").trim() || normalized(inference) != normalized(
                    plan.string("unstatedInference"),
                )
            ) invalid()
            language(request.learningLanguage, listOf(inference))
        }

        // 문맥 추론은 확정된 지문에 바인딩한 뒤 공통 문항 계약으로 변환한다.
        val bound = if (request.mode == "CONTEXT_INFERENCE") ReadingInferenceWire.bindCandidate(raw, passage) else raw
        val fields = bound.filterKeys { it !in setOf("inferenceClueQuote", "unstatedInference") }.toMutableMap()
        fields["difficulty"] = JsonPrimitive(slot.difficulty.name)
        fields["complexityBand"] = JsonPrimitive(slot.complexityBand)
        fields["skillTag"] = JsonPrimitive(slot.skillTag)
        fields["reviewTarget"] = JsonPrimitive(false)
        fields["explanationOrigin"] = JsonPrimitive("PENDING")
        val candidates = (raw["vocabularyCandidates"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.trim()
        }.filter { it.isNotEmpty() && it in passage.text }.distinct().take(3)
        fields["vocabularyCandidates"] = JsonArray(candidates.map(::JsonPrimitive))

        // 구조를 먼저 파싱해야 앞선 문항과 중복되는지, 학습 언어에 맞는지 같은 정책을 적용할 수 있다.
        val question = try {
            json.decodeFromJsonElement<PracticeQuestionContent>(trimStrings(JsonObject(fields)))
        } catch (_: IllegalArgumentException) {
            invalid()
        }
        validateQuestion(request, question, passage, previous)
        return question
    }

    /** 파싱된 보기·정답·지문과 이전 문항을 대조한다. 공개 형식, 중복 또는 학습 언어가 위반되면 PracticeFailure를 던진다. */
    fun validateQuestion(
        request: ReadingRequest, question: PracticeQuestionContent, passage: ReadingPassage,
        previous: List<PracticeQuestionContent>,
    ) {
        val keys = question.options.map { it.key }
        // 원본 Pydantic의 문자열 길이·추가 필드 제한은 생성 schema와 별개로 파싱 뒤에도 유지한다.
        if (question.prompt.length !in 1..3000 || question.explanationOrigin.length !in 1..3000 ||
            question.explanationLearning.length !in 1..3000 || (question.evidenceText?.length ?: 0) > 3000 ||
            (question.passageId?.length ?: 0) > 80 || (question.passageText?.length ?: 0) > 12000 ||
            (question.targetExpression?.length ?: 0) > 300 || (question.canonicalKey?.length ?: 0) > 200 ||
            question.options.any { it.key.length !in 1..40 || it.text.length !in 1..1000 }
        ) invalid()

        // 정답 길이를 확인한 뒤에만 단일 값을 읽고 그 정답이 원래 지문의 보기 안에 있는지 대조한다.
        if (
            question.questionType != PracticeQuestionType.SINGLE_CHOICE ||
            keys.size != 4 ||
            keys.distinct().size != 4 ||
            question.options.map { it.text.trim().lowercase() }.distinct().size != 4 ||
            question.correctAnswer.size != 1 ||
            question.correctAnswer.single() !in keys ||
            question.passageId != passage.id ||
            question.passageText != passage.text ||
            !question.targetExpression.isNullOrEmpty() ||
            !question.canonicalKey.isNullOrEmpty()
        ) invalid()

        // 공개 가능한 문항의 구조를 확인한 뒤 동일 지문에서 정규화한 질문이 이미 나왔는지 검사한다.
        if (previous.any {
                it.passageId == question.passageId &&
                    normalized(Normalizer.normalize(it.prompt, Normalizer.Form.NFKC)) ==
                    normalized(Normalizer.normalize(question.prompt, Normalizer.Form.NFKC))
            }) {
            invalid("reading candidate repeats a normalized prompt on the same passage")
        }

        // 학습자에게 노출되는 실제 문구를 모아 언어를 검사한다.
        language(
            request.learningLanguage,
            listOfNotNull(
                question.passageText, question.prompt, question.targetExpression,
                question.evidenceText, question.explanationLearning,
            ) + question.options.map { it.text },
        )
    }

    /** 확정 문항과 모델의 교체 후보를 받아 오답 텍스트만 바꾼 복사본을 반환한다.
     * 빠지거나 중복된 보기 키, 빈 텍스트, 정답과 겹치는 대체 문구는 거절한다.
     */
    fun repaired(question: PracticeQuestionContent, raw: JsonElement): PracticeQuestionContent {
        val items = (raw as? JsonObject)?.get("wrongOptions") as? JsonArray ?: invalid()
        val replacements = items.map { json.decodeFromJsonElement<PracticeOption>(it) }
        val answer = question.correctAnswer.single()
        val wrong = question.options.filter { it.key != answer }
        if (replacements.size != wrong.size || replacements.map { it.key }.toSet() != wrong.map { it.key }.toSet() ||
            replacements.map { it.key }.distinct().size != replacements.size
        ) invalid()

        // 키의 개수와 대응을 확인한 뒤 맵으로 만든다. 먼저 맵으로 만들면 중복 키가 사라진다.
        val byKey = replacements.associate { it.key to it.text.trim() }
        val texts = byKey.values.map(::repairNormalized)
        if (texts.any(String::isBlank) || texts.distinct().size != texts.size ||
            repairNormalized(question.options.single { it.key == answer }.text) in texts
        ) invalid()
// 검증이 끝난 후 원래 보기 순서와 정답 키를 유지하며 오답 텍스트만 교체한다.
        return question.copy(
            options = question.options.map { if (it.key == answer) it else it.copy(text = byKey.getValue(it.key)) },
        )
    }

    /** 모델 해설의 공백을 정리해 반환한다. 내부 필드나 도구 응답 형식이 노출되거나 요구 언어가 빠지면 거절한다. */
    fun explanation(language: String, text: String): String {
        val stripped = text.trim()
        val artifacts = listOf(
            "immutableTaskFact", "APPLICATION_SELECTED_IMMUTABLE", "evidenceLearning", "explanationLearning",
            "evidenceText", "correctAnswerText", "targetExpression", "```json", "tool_call", "function_call",
        )
        if (artifacts.any { stripped.contains(it, ignoreCase = true) } ||
            Regex(
                "^(?:json|tool|assistant|system|developer|analysis|metadata)\\s*:", RegexOption.IGNORE_CASE,
            ).containsMatchIn(stripped)) invalid()

        // 접두 문자만으로 산문을 거절하지 않도록 실제 JSON 객체나 배열로 파싱되는 경우만 차단한다.
        if (stripped.startsWith('{') || stripped.startsWith('[')) {
            val parsed = runCatching { Json.parseToJsonElement(stripped) }.getOrNull()
            if (parsed is JsonObject || parsed is JsonArray) invalid()
        }

        // 내부 형식을 걸러낸 뒤 학습 언어가 있는지 확인한다. 다른 언어가 섞인 해설은 허용한다.
        language(language, listOf(stripped), allowMixed = true)
        return stripped
    }

    /** 문구를 합친 결과에 한·일·영 언어별 문자가 있는지 검사한다.
     * 혼용 허용 여부와 관계없이 공백 또는 해당 언어의 문자가 없는 입력은 거절한다.
     */
    fun language(code: String, values: List<String>, allowMixed: Boolean = false) {
        val text = values.filter(String::isNotBlank).joinToString("\n")
        if (text.isBlank()) invalid()
        val hangul = Regex("[가-힣]").containsMatchIn(text)
        val kana = Regex("[ぁ-ヿ]").containsMatchIn(text)
        val cjk = Regex("[㐀-䶿一-鿿]").containsMatchIn(text)
        val ascii = Regex("[A-Za-z]").containsMatchIn(text)

        // 지역 표기를 걷은 기본 언어별로 타 언어 문자 혼입과 요구 문자 누락을 따로 판정한다.
        val (mismatch, absent) = when (code.trim().lowercase().substringBefore('-').substringBefore('_')) {
            "ja" -> hangul to !(kana || cjk)
            "ko" -> kana to !hangul
            "en" -> (hangul || kana || cjk) to !ascii
            else -> false to false
        }
        if ((mismatch && !allowMixed) || absent) invalid()
    }

    fun normalized(value: String) = value.replace(Regex("[^0-9A-Za-zぁ-ヿ㐀-䶿一-鿿가-힣]+"), "").lowercase()
    private fun repairNormalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .replace(Regex("\\s+"), " ").trim().lowercase()

    private fun JsonObject.string(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: invalid()

    private fun JsonObject.integer(key: String) = (get(key) as? JsonPrimitive)?.intOrNull ?: invalid()
    private fun trimStrings(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { trimStrings(it.value) })
        is JsonArray -> JsonArray(value.map(::trimStrings))
        is JsonPrimitive -> if (value.isString) JsonPrimitive(value.content.trim()) else value
    }

    private fun invalid(reason: String? = null): Nothing = throw PracticeFailure("AI_SCHEMA_INVALID", 422, reason)
}
