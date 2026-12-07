package jp.co.translacat.languagelearning.features.practice

import jp.co.translacat.languagelearning.features.practice.domain.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ReadingCandidateContractTest {
    private val request = ReadingRequest(
        "synthetic", "COMPREHENSION", "ko", "en", 3,
        emptyList(), emptyList(), emptyList(), "2026-09-26",
    )
    private val source = Json.parseToJsonElement(
        checkNotNull(
            javaClass.getResourceAsStream(
                "/contracts/practice-execution-python-golden.json",
            ),
        ).bufferedReader().use { it.readText() },
    ).jsonArray
        .map { it.jsonObject }.first {
            it.getValue("request").jsonObject.let { value ->
                value.getValue("mode").jsonPrimitive.content == "COMPREHENSION" &&
                    value.getValue("complexityBand").jsonPrimitive.int == 3
            }
        }
    private val calls = source.getValue("calls").jsonArray.map { it.jsonObject }
    private val passage = ReadingContentPolicy.passage(request, 1, calls.first().getValue("output"))
    private val candidate = calls[1].getValue("output").jsonObject.getValue("questions").jsonArray.first().jsonObject
    private val slot = PracticePolicy.slots("COMPREHENSION", 3).first()

    /** 공통 후보 검증기가 미등록 필드, 공백만 있는 문장, 최대 길이를 초과한 값을 스키마 오류로 거절하는지 확인한다. */
    @Test
    fun `Pydantic extra forbid와 빈 문자열 길이 제한을 보존한다`() {
        // Python 원본 후보의 필드를 한 가지씩 바꿔 어떤 제약이 거절을 일으키는지 분리한다.
        val cases = listOf(
            JsonObject(candidate + ("unknownMetadata" to JsonPrimitive("extra"))),
            JsonObject(candidate + ("prompt" to JsonPrimitive("   "))),
            JsonObject(candidate + ("explanationLearning" to JsonPrimitive("x".repeat(3001)))),
        )

        // 같은 문항·지문 조건에서 실행해 모든 위반의 공개 오류 코드가 같은지 확인한다.
        for (raw in cases) {
            assertEquals(
                "AI_SCHEMA_INVALID",
                assertFailsWith<PracticeFailure> {
                    ReadingContentPolicy.candidate(request, 1, slot, passage, raw, emptyList())
                }.code,
            )
        }
    }

    /** 유효 후보의 질문 앞뒤 공백을 제거하고 같은 지문의 중복이 전용 보정 피드백을 내는지 확인한다. */
    @Test
    fun `원본의 문자열 trim과 중복 질문 피드백을 보존한다`() {
        // 앞뒤 공백이 있는 유효한 질문을 입력한다.
        val raw = JsonObject(candidate + ("prompt" to JsonPrimitive("  Synthetic question?  ")))

        // 먼저 첫 후보를 받아 정규화한 뒤 같은 원문 후보를 입력해 중복 비교가 정규화 이후 일어나는지 검사한다.
        val question = ReadingContentPolicy.candidate(request, 1, slot, passage, raw, emptyList())
        val duplicate = assertFailsWith<PracticeFailure> {
            ReadingContentPolicy.candidate(request, 1, slot, passage, raw, listOf(question))
        }

        // 정규화된 문장과 모델 재질문에 쓰는 중복 피드백을 대조한다.
        assertEquals("Synthetic question?", question.prompt)
        assertEquals("reading candidate repeats a normalized prompt on the same passage", duplicate.policyReason)
        assertTrue(
            ReadingAssets.retryFeedback(checkNotNull(duplicate.policyReason)).startsWith("REPAIR_READING_DUPLICATE:"),
        )
    }
}
