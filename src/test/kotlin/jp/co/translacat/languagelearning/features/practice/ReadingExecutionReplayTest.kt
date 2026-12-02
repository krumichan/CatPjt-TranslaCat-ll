package jp.co.translacat.languagelearning.features.practice

import jp.co.translacat.languagelearning.features.practice.application.PracticeGenerationClaim
import jp.co.translacat.languagelearning.features.practice.application.ReadingGenerationExecution
import jp.co.translacat.languagelearning.features.practice.domain.PracticeDifficulty
import jp.co.translacat.languagelearning.features.practice.domain.PracticeDomain
import jp.co.translacat.languagelearning.features.practice.domain.PracticeQuestionContent
import jp.co.translacat.languagelearning.features.practice.domain.PracticeSet
import jp.co.translacat.languagelearning.features.practice.domain.ReadingRequest
import jp.co.translacat.languagelearning.features.practice.domain.ReadingPrompts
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
    /** 같은 지문의 실제 슬롯을 프롬프트 두 곳에 전달하는지 모든 자동 계획 수량에서 확인한다. */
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
                val guidance = data.getValue("upcomingInferenceRequirement").jsonObject
                assertEquals(expected, guidance.getValue("samePassageQuestionOrders").jsonArray.map { it.jsonPrimitive.int })
                assertEquals(expected.size, guidance.getValue("distinctUnstatedJudgmentCount").jsonPrimitive.int)
                assertEquals(expected, data.getValue("plannedQuestionSlots").jsonArray.map {
                    it.jsonObject.getValue("globalOrder").jsonPrimitive.int
                })
            }
        }
    }

    /** 예전 세 문항 응답은 거부하고 이후 두 문항이 검증·해설을 모두 통과하는지 확인한다. */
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
        val oversized = limitedArray(outputs[0], "questionPlans")
        val valid = limitedArray(oversized, "inferencePlans")
        val responses = listOf(
            oversized, valid, outputs[1],
            limitedArray(outputs[3], "verdicts"), limitedArray(outputs[4], "explanations"),
        )
        val request = scheduledInference(2)
        val set = PracticeSet(
            1, 101, LocalDate.parse("2026-09-26"), PracticeDomain.READING,
            request.mode, 3, 2, Json.encodeToString(request),
            startedAt = LocalDateTime.of(2026, 9, 26, 0, 0),
        )
        var index = 0
        val provider = ModelExecutionPort { command ->
            if (index < 2) {
                val data = payload(command.messages.single().content).jsonObject
                val fields = checkNotNull(command.responseSchema).getValue("properties").jsonObject
                for ((name, orderField) in listOf("questionPlans" to "globalOrder", "inferencePlans" to "questionOrder")) {
                    val field = fields.getValue(name).jsonObject
                    assertEquals(2, field.getValue("minItems").jsonPrimitive.int)
                    assertEquals(2, field.getValue("maxItems").jsonPrimitive.int)
                    val order = field.getValue("items").jsonObject.getValue("properties").jsonObject
                        .getValue(orderField).jsonObject
                    assertEquals(listOf(1, 2), order.getValue("enum").jsonArray.map { it.jsonPrimitive.int })
                }
                if (index == 0) assertNull(data["passageRetryFeedback"])
                else assertEquals(
                    "Match the inferencePlans orders and count exactly to plannedQuestionSlots.",
                    data.getValue("passageRetryFeedback").jsonPrimitive.content,
                )
            }
            ModelExecutionResult(responses[index++], 0, 0, "synthetic", "scheduled-reading")
        }

        // 실행·검증: 복구에 지문 호출 한 번만 추가되며 검증된 두 문항만 반환한다.
        val result = ReadingGenerationExecution(provider).generate(PracticeGenerationClaim(set, "case", 1, emptyList()))
        assertEquals(responses.size, index)
        assertEquals(listOf(1, 2), result.questions.map { it.order })
    }

    /** 자동 플랜은 기존 세트의 첫 두 난이도 슬롯을 그대로 재생할 수 있다. */
    private fun scheduledInference(count: Int) = ReadingRequest(
        "scheduled-inference", "CONTEXT_INFERENCE", "ko", "en", 3, emptyList(), emptyList(), emptyList(),
        "2026-09-26", List(count) { if (it == 1) PracticeDifficulty.EASIER else PracticeDifficulty.CURRENT },
    )

    /** 합성 재생에서 같은 지문의 앞 두 슬롯에 해당하는 행만 이용한다. */
    private fun limitedArray(value: JsonObject, field: String): JsonObject =
        JsonObject(value + (field to JsonArray(value.getValue(field).jsonArray.take(2))))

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
                assertEquals<JsonElement?>(expected.getValue("schema"), command.responseSchema)
                val expectedPrompt = expected.getValue("prompt").jsonPrimitive.content
                val actualPrompt = command.messages.single().content
                assertEquals(prefix(expectedPrompt), prefix(actualPrompt))
                assertEquals(payload(expectedPrompt), payload(actualPrompt))
                ModelExecutionResult(expected.getValue("output"), 0, 0, "synthetic", "synthetic")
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
