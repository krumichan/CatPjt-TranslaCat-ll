package jp.co.translacat.languagelearning.features.practice.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class ReadingRequest(
    val requestId: String,
    val mode: String,
    val originLanguage: String,
    val learningLanguage: String,
    val complexityBand: Int,
    val selectedKeywords: List<String>,
    val weakSignals: List<String>,
    val recentMistakes: List<String>,
    val generationDate: String,
    val scheduledDifficulties: List<PracticeDifficulty>? = null,
    val autoPracticeJobId: Long? = null,
    val feedbackLanguage: String? = null,
    val furiganaQuestionIds: Set<Long> = emptySet(),
    val reviewTranslations: Map<String, List<String>> = emptyMap(),
    val reviewTranslationLeases: Map<String, String> = emptyMap(),
)

internal data class ReadingPassage(
    val id: String,
    val text: String,
    val plans: List<JsonObject>,
    val sentences: List<ReadingEvidenceSpan> = emptyList(),
)

internal object ReadingPrompts {
    private val json = Json { encodeDefaults = true }
    private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
    private fun wrapped(prefix: String, payload: JsonObject) = "$prefix\n<practice-data>\n$payload\n</practice-data>"

    /** 지문의 추론 단서 요구와 문항 계획을 같은 배정으로 만들고, 재시도에는 직전 검증 사유를 전달한다. */
    fun passage(
        request: ReadingRequest,
        firstOrder: Int,
        previous: List<PracticeQuestionContent>,
        retryFeedback: String? = null,
    ): String {
        // 요청 난이도와 지문 번호로 템플릿을 고른 뒤 배정된 문항의 요구 조건을 묶는다.
        val number = if (firstOrder == 1) 1 else 2
        val template = ReadingAssets.template("passage:${request.mode}:${request.complexityBand}:$number")
        val payload = template.getValue("payload").jsonObject.toMutableMap()
        val passageSlots = slots(request, firstOrder)

        // 문맥 추론은 문항 계획을 모델에 함께 요청하지 않는다. 필요한 단서 수는 배정으로부터 확정한다.
        if (request.mode == "CONTEXT_INFERENCE") {
            payload.remove("questionPlanContract")
            payload.remove("upcomingInferenceRequirement")
            payload["distinctUnstatedJudgmentCount"] = JsonPrimitive(passageSlots.size)
        }
        retryFeedback?.let { payload["passageRetryFeedback"] = JsonPrimitive(it) }

        // 문항별 난이도와 유형은 원본 요청으로부터 서버가 확정한 값을 전달한다.
        payload.putAll(
            buildJsonObject {
                put("requestId", request.requestId)
                put("learningLanguage", request.learningLanguage)
                put("selectedKeywords", strings(request.selectedKeywords))
                put("weakSignals", strings(request.weakSignals))
                put("recentMistakes", strings(request.recentMistakes))
                put("generationDate", request.generationDate)
                put(
                    "previousPassages",
                    buildJsonObject {
                        previous.filter { it.passageId != null && it.passageText != null }
                            .forEach { put(it.passageId!!, it.passageText!!) }
                    },
                )
                put(
                    "plannedQuestionSlots",
                    JsonArray(
                        passageSlots.map { slot ->
                            buildJsonObject {
                                put("globalOrder", slot.globalOrder)
                                put("skillTag", slot.skillTag)
                                put("difficulty", slot.difficulty.name)
                                put("complexityBand", slot.complexityBand)
                                put(
                                    "questionDemand",
                                    ReadingAssets.questionRecipe(request.mode, slot.complexityBand, slot.skillTag),
                                )
                            }
                        },
                    ),
                )
            },
        )
        return template.getValue("prefix").jsonPrimitive.content + "<practice-data>\n${
            JsonObject(
                payload,
            )
        }\n</practice-data>"
    }

    /** 실패한 슬롯만 전달하고, 문맥 추론은 지문과 근거 ID를 한 번만 제공한다. */
    fun candidates(
        request: ReadingRequest, firstOrder: Int, passage: ReadingPassage, selected: List<ReadingSlot>,
        previous: List<PracticeQuestionContent>, feedback: Map<Int, String>,
    ): String = wrapped(
        "Generate candidates for exactly the supplied candidateSlots.",
        buildJsonObject {
            put("requestId", request.requestId)
            put("domain", "READING")
            put("mode", request.mode)
            put("originLanguage", request.originLanguage)
            put("learningLanguage", request.learningLanguage)
            put("selectedKeywords", strings(request.selectedKeywords))
            put("weakSignals", strings(request.weakSignals))
            put("recentMistakes", strings(request.recentMistakes))
            put("generationDate", request.generationDate)
            // 문맥 추론은 공통 지문과 문장 ID를 한 번만 보내 각 슬롯의 요청 자료를 공유한다.
            if (request.mode == "CONTEXT_INFERENCE") {
                put("fixedPassage", buildJsonObject {
                    put("passageId", passage.id)
                    put("passageText", passage.text)
                })
                put("readingEvidenceSpans", JsonArray(passage.sentences.map { span ->
                    buildJsonObject {
                        put("id", span.id)
                        put("text", span.text)
                    }
                }))
            }

            // 전체 순서를 현재 지문의 상대 번호로 바꾸고, 재시도 대상과 그 사유만 후보로 보낸다.
            put(
                "candidateSlots",
                JsonArray(
                    selected.map { slot ->
                        buildJsonObject {
                            put("order", slot.globalOrder - firstOrder + 1)
                            put("difficulty", slot.difficulty.name)
                            put("complexityBand", slot.complexityBand)
                            put("skillTag", slot.skillTag)
                            put("reviewTarget", false)
                            put(
                                "difficultyRecipe",
                                ReadingAssets.questionRecipe(request.mode, slot.complexityBand, slot.skillTag),
                            )
                            if (request.mode != "CONTEXT_INFERENCE") {
                                put("passageId", passage.id)
                                put("passageText", passage.text)
                                put("currentQuestionPlan", passage.plans.single {
                                    it.getValue("globalOrder").jsonPrimitive.int == slot.globalOrder
                                })
                                put("samePassageQuestionPlans", JsonArray(passage.plans))
                            }
                            if (request.mode in setOf("STRUCTURE", "CONTEXT_INFERENCE")) {
                                put(
                                    "samePassageTaskPosition",
                                    if (slot.globalOrder <= 3) slot.globalOrder else slot.globalOrder - 3,
                                )
                                put("samePassageTaskCount", slots(request, if (slot.globalOrder <= 3) 1 else 4).size)
                            }
                            feedback[slot.globalOrder]?.let { put("retryFeedback", it.take(600)) }
                        }
                    },
                ),
            )
            put("excludedCanonicalKeys", JsonArray(emptyList()))
            put("excludedTargetExpressions", JsonArray(emptyList()))
            put("previousQuestions", JsonArray(previous.map { prior(it, true) }))
        },
    )

    /** 확인할 문항과 지문 근거 ID를 모아 모드별 판정 요청을 만든다. 질문의 실제 근거가 없으면 실패한다. */
    fun verification(
        request: ReadingRequest, firstOrder: Int, questions: List<PracticeQuestionContent>,
        previous: List<PracticeQuestionContent>,
    ): String {
        val payload = buildJsonObject {
            put("domain", "READING")
            put("mode", request.mode)
            put("originLanguage", request.originLanguage)
            put("learningLanguage", request.learningLanguage)
            put(
                "questions",
                JsonArray(
                    questions.map { question ->
                        buildJsonObject {
                            put("order", question.order)
                            put("passageId", question.passageId?.let(::JsonPrimitive) ?: JsonNull)
                            put("passageText", question.passageText?.let(::JsonPrimitive) ?: JsonNull)
                            put("prompt", question.prompt)
                            put("options", json.encodeToJsonElement(question.options))
                            put("skillTag", question.skillTag)
                            put(
                                "questionDemand",
                                ReadingAssets.questionRecipe(
                                    request.mode, question.complexityBand, question.skillTag,
                                )["questionDemand"] ?: JsonNull,
                            )
                            if (request.mode == "STRUCTURE") {
                                val global = firstOrder + question.order - 1
                                put("samePassageTaskPosition", if (global <= 3) global else global - 3)
                                put("samePassageTaskCount", slots(request, if (global <= 3) 1 else 4).size)
                            }
                        }
                    },
                ),
            )

            // 검증 응답에 들어올 ID를 실제 지문에서 구해 각 판정을 원본 문장에 연결한다.
            put(
                "readingEvidenceSpans",
                JsonArray(
                    ReadingSemantics.evidence(questions).map { span ->
                        buildJsonObject {
                            put("id", span.id)
                            put("passageId", span.passageId)
                            put("text", span.text)
                        }
                    },
                ),
            )
            put("previousReadingQuestions", JsonArray(previous.map { prior(it, false) }))
        }

        // 준비된 자료를 해당 모드의 판정 지시문 뒤에 붙여 반환한다.
        return ReadingAssets.template("verification:${request.mode}").getValue("prefix").jsonPrimitive.content + payload
    }

    /** 검증된 단일 정답과 교체할 오답을 구분한 수정 요청을 만든다. 정답 키에 대응하는 보기 하나가 있어야 한다. */
    fun repair(request: ReadingRequest, question: PracticeQuestionContent): String = wrapped(
        "Repair exactly the supplied wrong options while preserving every immutable field.",
        buildJsonObject {
            put("learningLanguage", request.learningLanguage)
            put("mode", request.mode)
            put("passageId", question.passageId?.let(::JsonPrimitive) ?: JsonNull)
            put("passageText", question.passageText?.let(::JsonPrimitive) ?: JsonNull)
            put("prompt", question.prompt)
            // 바꿀 수 없는 정답을 먼저 표시해 뒤에 보낸 오답 집합만 다시 작성하도록 한다.
            put(
                "correctOption",
                json.encodeToJsonElement(question.options.single { it.key == question.correctAnswer.single() }),
            )
            put(
                "wrongOptions",
                json.encodeToJsonElement(question.options.filter { it.key != question.correctAnswer.single() }),
            )
            put("evidenceText", question.evidenceText?.let(::JsonPrimitive) ?: JsonNull)
            put("skillTag", question.skillTag)
            put("difficulty", question.difficulty.name)
            put("complexityBand", question.complexityBand)
            put("questionType", question.questionType.name)
            put(
                "difficultyRecipe",
                ReadingAssets.questionRecipe(request.mode, question.complexityBand, question.skillTag),
            )
        },
    )

    /** 검증된 문항의 모국어 해설 요청을 만든다. 각 문항은 이미 판정된 단일 정답을 가진다. */
    fun explanation(request: ReadingRequest, questions: List<PracticeQuestionContent>): String = wrapped(
        "Create explanationOrigin for exactly these validated questions.",
        buildJsonObject {
            put("originLanguage", request.originLanguage)
            put("learningLanguage", request.learningLanguage)
            put(
                "questions",
                JsonArray(
                    questions.map { question ->
                        buildJsonObject {
                            put("order", question.order)
                            put("passageText", question.passageText?.let(::JsonPrimitive) ?: JsonNull)
                            put("prompt", question.prompt)
                            put("targetExpression", question.targetExpression?.let(::JsonPrimitive) ?: JsonNull)
                            // 검증된 정답과 기존 학습 언어 해설을 함께 주어 모국어 해설의 근거를 고정한다.
                            put(
                                "correctAnswerText",
                                question.options.single { it.key == question.correctAnswer.single() }.text,
                            )
                            put("evidenceText", question.evidenceText?.let(::JsonPrimitive) ?: JsonNull)
                            put("explanationLearning", question.explanationLearning)
                        }
                    },
                ),
            )
        },
    )

    /** 1번과 4번 지문에 해당하는 기존 슬롯에서 확정한 난이도만 꺼낸다. */
    fun slots(request: ReadingRequest, firstOrder: Int) =
        PracticePolicy.slots(request.mode, request.complexityBand, request.scheduledDifficulties)
        .filter { it.globalOrder in if (firstOrder == 1) 1..3 else 4..5 }

    private fun prior(question: PracticeQuestionContent, withTarget: Boolean) = buildJsonObject {
        put("order", question.order)
        put("passageId", question.passageId?.let(::JsonPrimitive) ?: JsonNull)
        put("prompt", question.prompt)
        put("options", json.encodeToJsonElement(question.options))
        put("skillTag", question.skillTag)
        if (withTarget) put("targetExpression", question.targetExpression?.let(::JsonPrimitive) ?: JsonNull)
    }
}
