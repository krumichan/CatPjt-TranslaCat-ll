package jp.co.translacat.languagelearning.features.practice

import jp.co.translacat.languagelearning.features.practice.application.PracticeGenerationClaim
import jp.co.translacat.languagelearning.features.practice.application.ReadingGenerationExecution
import jp.co.translacat.languagelearning.features.practice.domain.PracticeDifficulty
import jp.co.translacat.languagelearning.features.practice.domain.PracticeDomain
import jp.co.translacat.languagelearning.features.practice.domain.PracticeQuestionContent
import jp.co.translacat.languagelearning.features.practice.domain.PracticeSet
import jp.co.translacat.languagelearning.features.practice.domain.ReadingRequest
import jp.co.translacat.languagelearning.features.practice.domain.ReadingPrompts
import jp.co.translacat.languagelearning.features.practice.domain.ReadingSemantics
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReadingExecutionReplayTest {
    /** 지문에 필요한 단서 수는 실제 배정에서 정하며 모델에 계획 객체를 요구하지 않는다. */
    @Test
    fun scheduledInferenceUsesOneSlotListForEachPassage() {
        // 준비: 다섯 문항까지 1번 지문과 2번 지문으로 나누는 기존 규칙을 사용한다.
        for (count in 1..5) {
            val request = scheduledInference(count)
            val passages = if (count <= 3) listOf(1) else listOf(1, 4)

            // 실행·검증: 두 계획 배열이 해당 지문에 실제 배정된 순서와 개수에 일치한다.
            for (first in passages) {
                val expected = (first..minOf(if (first == 1) 3 else 5, count)).toList()
                val data = payload(ReadingPrompts.passage(request, first, emptyList())).jsonObject
                assertNull(data["upcomingInferenceRequirement"])
                assertEquals(expected.size, data.getValue("distinctUnstatedJudgmentCount").jsonPrimitive.int)
                assertEquals(expected, data.getValue("plannedQuestionSlots").jsonArray.map {
                    it.jsonObject.getValue("globalOrder").jsonPrimitive.int
                })
            }
        }
    }

    /** 잘못된 근거 ID와 약한 오답을 각각 해당 슬롯과 보기 단계에서만 복구한다. */
    @Test
    fun twoQuestionInferenceRepairsAnOversizedPassage() = runBlocking {
        // 준비: 기존 통과 fixture의 처음 두 문항과 검증 결과를 같은 두 슬롯으로 자른다.
        val fixture = Json.parseToJsonElement(checkNotNull(
            javaClass.getResourceAsStream("/contracts/practice-execution-python-golden.json"),
        ).bufferedReader().use { it.readText() }).jsonArray.map { it.jsonObject }.single {
            val request = it.getValue("request").jsonObject
            request.getValue("mode").jsonPrimitive.content == "CONTEXT_INFERENCE" &&
                request.getValue("previousQuestions").jsonArray.isEmpty()
        }
        val outputs = fixture.getValue("calls").jsonArray.map { it.jsonObject.getValue("output").jsonObject }
        val passage = fixedPassage(outputs.first())
        val questions = fixedCandidates(outputs[1], passage).getValue("questions").jsonArray
        val badId = JsonObject(questions[1].jsonObject + ("evidenceSentenceIds" to JsonArray(listOf(JsonPrimitive("p9:s1")))))
        val verdicts = outputs[3].getValue("verdicts").jsonArray.take(2)
        val weak = JsonObject(verdicts.first().jsonObject + ("distractorsPlausible" to JsonPrimitive(false)))
        val original = questions.first().jsonObject
        val correct = original.getValue("correctAnswer").jsonArray.single()
        val wrong = original.getValue("options").jsonArray.filter { it.jsonObject["key"] != correct }
        val repair = buildJsonObject {
            put("wrongOptions", JsonArray(wrong.mapIndexed { index, option ->
                JsonObject(option.jsonObject + ("text" to JsonPrimitive("A different wrong choice ${index + 1}.")))
            }))
        }
        val responses = listOf(
            passage, wrap("questions", listOf(original, badId)), wrap("verdicts", listOf(weak)),
            repair, wrap("questions", listOf(questions[1])), wrap("verdicts", verdicts),
            limitedArray(outputs[4], "explanations"),
        )
        val request = scheduledInference(2)
        val set = PracticeSet(
            1, 101, LocalDate.parse("2026-09-26"), PracticeDomain.READING,
            request.mode, 3, 2, Json.encodeToString(request),
            startedAt = LocalDateTime.of(2026, 9, 26, 0, 0),
        )
        var index = 0
        val provider = ModelExecutionPort { command ->
            if (index in setOf(1, 4)) {
                val data = payload(command.messages.single().content).jsonObject
                assertEquals(passage, data["fixedPassage"])
                assertEquals(
                    if (index == 1) listOf(1, 2) else listOf(2),
                    data.getValue("candidateSlots").jsonArray.map { it.jsonObject.getValue("order").jsonPrimitive.int },
                )
            }
            if (index == 3) assertEquals("practice_repair", command.schemaName)
            ModelExecutionResult(responses[index++], 0, 0, "synthetic", "scheduled-reading")
        }

        // 실행·검증: 지문, 질문과 정답을 보존하며 잘못된 오답과 두 번째 슬롯만 교체한다.
        val result = ReadingGenerationExecution(provider).generate(PracticeGenerationClaim(set, "case", 1, emptyList()))
        assertEquals(responses.size, index)
        assertEquals(listOf(1, 2), result.questions.map { it.order })
        assertEquals(original.getValue("prompt").jsonPrimitive.content, result.questions.first().prompt)
        assertEquals(correct.jsonPrimitive.content, result.questions.first().correctAnswer.single())
        assertEquals(passage.getValue("passageText").jsonPrimitive.content, result.questions.first().passageText)
        assertEquals("A different wrong choice 1.", result.questions.first().options.first {
            it.key != correct.jsonPrimitive.content
        }.text)
    }

    /** 마지막 검증에서 발견된 보기 결함은 지문이나 정답을 다시 생성하지 않고 보정한다. */
    @Test
    fun lastInferenceVerdictCanRepairOnlyTheChoices() = runBlocking {
        // 준비: 같은 지문의 첫 슬롯에서 직접 확인 판정 두 번과 보기 품질 거절을 재생한다.
        val fixture = Json.parseToJsonElement(checkNotNull(
            javaClass.getResourceAsStream("/contracts/practice-execution-python-golden.json"),
        ).bufferedReader().use { it.readText() }).jsonArray.map { it.jsonObject }.single {
            val request = it.getValue("request").jsonObject
            request.getValue("mode").jsonPrimitive.content == "CONTEXT_INFERENCE" &&
                request.getValue("previousQuestions").jsonArray.isEmpty()
        }
        val outputs = fixture.getValue("calls").jsonArray.map { it.jsonObject.getValue("output").jsonObject }
        val passage = fixedPassage(outputs.first())
        val question = fixedCandidates(outputs[1], passage).getValue("questions").jsonArray.first().jsonObject
        val accepted = outputs[3].getValue("verdicts").jsonArray.first().jsonObject
        val direct = JsonObject(accepted + ("readingOperation" to JsonPrimitive("DIRECT_RETRIEVAL")))
        val weak = JsonObject(accepted + ("distractorsPlausible" to JsonPrimitive(false)))
        val correctKey = question.getValue("correctAnswer").jsonArray.single()
        val correctedChoices = buildJsonObject {
            put("wrongOptions", JsonArray(question.getValue("options").jsonArray
                .filter { it.jsonObject["key"] != correctKey }.mapIndexed { index, option ->
                    JsonObject(option.jsonObject + ("text" to JsonPrimitive("A revised distractor ${index + 1}.")))
                }))
        }
        val response = wrap("questions", listOf(question))
        val responses = listOf(
            "passage" to passage,
            "generation" to response, "verification" to wrap("verdicts", listOf(direct)),
            "generation" to response, "verification" to wrap("verdicts", listOf(direct)),
            "generation" to response, "verification" to wrap("verdicts", listOf(weak)),
            "repair" to correctedChoices, "verification" to wrap("verdicts", listOf(accepted)),
            "explanation" to wrap("explanations", outputs[4].getValue("explanations").jsonArray.take(1)),
        ).iterator()
        val request = scheduledInference(1)
        val set = PracticeSet(
            1, 101, LocalDate.parse("2026-09-26"), PracticeDomain.READING,
            request.mode, 3, 1, Json.encodeToString(request),
            startedAt = LocalDateTime.of(2026, 9, 26, 0, 0),
        )
        val model = ModelExecutionPort { command ->
            val (stage, output) = responses.next()
            assertEquals("ll.reading.$stage", command.taskName)
            ModelExecutionResult(output, 0, 0, "synthetic", "scheduled-reading")
        }

        // 실행·검증: 마지막 보기 재검증을 통과한 뒤 한 문항만 게시한다.
        val result = ReadingGenerationExecution(model).generate(PracticeGenerationClaim(set, "case", 1, emptyList()))
            .questions.single()
        assertEquals(false, responses.hasNext())
        assertEquals(question.getValue("prompt").jsonPrimitive.content, result.prompt)
        assertEquals(correctKey.jsonPrimitive.content, result.correctAnswer.single())
        assertEquals("A revised distractor 1.", result.options.first { it.key != result.correctAnswer.single() }.text)
    }

    /** 자동 플랜은 기존 세트의 첫 두 난이도 슬롯을 그대로 재생할 수 있다. */
    private fun scheduledInference(count: Int) = ReadingRequest(
        "scheduled-inference", "CONTEXT_INFERENCE", "ko", "en", 3, emptyList(), emptyList(), emptyList(),
        "2026-09-26", List(count) { if (it == 1) PracticeDifficulty.EASIER else PracticeDifficulty.CURRENT },
    )

    /** 합성 재생에서 같은 지문의 앞 두 슬롯에 해당하는 행만 이용한다. */
    private fun limitedArray(value: JsonObject, field: String): JsonObject =
        JsonObject(value + (field to JsonArray(value.getValue(field).jsonArray.take(2))))

    private fun wrap(field: String, items: List<JsonElement>) = JsonObject(mapOf(field to JsonArray(items)))

    private fun fixedPassage(raw: JsonObject) = JsonObject(raw.filterKeys { it in setOf("passageId", "passageText") })

    /** 원본 fixture의 근거 문장을 새 전송 계약의 서버 ID로 연결한다. */
    private fun fixedCandidates(raw: JsonObject, passage: JsonObject): JsonObject {
        val spans = ReadingSemantics.evidence(
            passage.getValue("passageId").jsonPrimitive.content, passage.getValue("passageText").jsonPrimitive.content,
        )
        val fields = setOf("order", "prompt", "options", "correctAnswer", "explanationLearning", "vocabularyCandidates")
        return wrap("questions", raw.getValue("questions").jsonArray.map {
            val question = it.jsonObject
            val text = question.getValue("evidenceText").jsonPrimitive.content
            val id = spans.single { span -> span.text == text }.id
            JsonObject(question.filterKeys { key -> key in fields } +
                ("evidenceSentenceIds" to JsonArray(listOf(JsonPrimitive(id)))))
        })
    }

    @Test
    fun `원본 Python의 실제 업무 경로와 prompt schema 결과 호출 수를 대조한다`() = runBlocking {
        // 준비: 원본 Python 파이프라인이 실제 실행한 입력·출력만 Provider 경계에서 재생한다.
        val cases = Json.parseToJsonElement(
            checkNotNull(
                javaClass.getResourceAsStream(
                    "/contracts/practice-execution-python-golden.json",
                ),
            ).bufferedReader(Charsets.UTF_8).use { it.readText() },
        ).jsonArray
        for (case in cases) {
            val value = case.jsonObject
            val source = value.getValue("request").jsonObject
            val request = ReadingRequest(
                source.getValue("requestId").jsonPrimitive.content, source.getValue("mode").jsonPrimitive.content,
                "ko", "en", source.getValue("complexityBand").jsonPrimitive.int, emptyList(), emptyList(), emptyList(),
                "2026-09-26",
            )
            val calls = value.getValue("calls").jsonArray.map { it.jsonObject }
            val previous =
                Json.decodeFromJsonElement<List<PracticeQuestionContent>>(source.getValue("previousQuestions"))
            val firstOrder = previous.size + 1
            var index = 0
            val provider = ModelExecutionPort { command ->
                val expected = calls[index++]
                assertEquals(expected.getValue("tier").jsonPrimitive.content, command.tier.name)
                assertEquals(expected.getValue("maxOutputTokens").jsonPrimitive.int, command.maxOutputTokens)
                val expectedPrompt = expected.getValue("prompt").jsonPrimitive.content
                val actualPrompt = command.messages.single().content
                val raw = expected.getValue("output").jsonObject
                val context = request.mode == "CONTEXT_INFERENCE"
                // 문맥 추론의 바뀐 전송 경로도 결과와 기존 후속 검증은 그대로 대조한다.
                val output = when {
                    context && "passageText" in raw -> fixedPassage(raw).also {
                        val fields = checkNotNull(command.responseSchema).getValue("properties").jsonObject
                        assertEquals(setOf("passageId", "passageText"), fields.keys)
                    }
                    context && "questions" in raw -> {
                        val data = payload(actualPrompt).jsonObject
                        val passage = fixedPassage(calls.first().getValue("output").jsonObject)
                        assertEquals(passage, data["fixedPassage"])
                        assertEquals(
                            payload(expectedPrompt).jsonObject.getValue("candidateSlots").jsonArray.map {
                                it.jsonObject["order"]
                            },
                            data.getValue("candidateSlots").jsonArray.map { it.jsonObject["order"] },
                        )
                        fixedCandidates(raw, passage)
                    }
                    else -> {
                        assertEquals<JsonElement?>(expected.getValue("schema"), command.responseSchema)
                        assertEquals(prefix(expectedPrompt), prefix(actualPrompt))
                        assertEquals(payload(expectedPrompt), payload(actualPrompt))
                        raw
                    }
                }
                ModelExecutionResult(output, 0, 0, "synthetic", "synthetic")
            }
            val set = PracticeSet(
                1, 101, LocalDate.parse("2026-09-26"), PracticeDomain.READING,
                request.mode, request.complexityBand, 5, Json.encodeToString(request),
                startedAt = LocalDateTime.of(2026, 9, 26, 0, 0),
            )

            // 실행
            val result = ReadingGenerationExecution(provider).generate(
                PracticeGenerationClaim(set, "synthetic", firstOrder, previous),
            )

            // 검증
            assertEquals(calls.size, index)
            assertEquals(
                value.getValue("response").jsonObject.getValue("promptVersion").jsonPrimitive.content,
                result.promptVersion,
            )
            val expected = Json.decodeFromJsonElement<List<PracticeQuestionContent>>(
                value.getValue("response").jsonObject.getValue("questions"),
            )
                .map { it.copy(order = it.order + firstOrder - 1) }
            assertEquals(expected, result.questions)
        }
    }

    private fun prefix(value: String) = if ("<practice-data>\n" in value) value.substringBefore("<practice-data>\n")
    else value.substringBefore("\n\n")

    private fun payload(value: String): JsonElement = Json.parseToJsonElement(
        if ("<practice-data>\n" in value) value.substringAfter("<practice-data>\n")
            .substringBefore("\n</practice-data>")
        else value.substringAfter("\n\n"),
    )
}
