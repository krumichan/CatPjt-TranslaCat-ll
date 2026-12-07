package jp.co.translacat.languagelearning.features.practice

import jp.co.translacat.languagelearning.features.practice.domain.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReadingVerifierContractTest {
    /** 형식이 유효하지만 근거가 부족한 응답을 파싱하고 해당 문항의 품질 거절 사유로 전달하는지 확인한다. */
    @Test
    fun `합법적인 품질 거부는 parser 실패로 바뀌지 않는다`() {
        // 응답 구조는 그대로 두고 근거 판정만 false로 바꾼다.
        val raw = response("supported" to JsonPrimitive(false))

        // 형식을 먼저 파싱하고 나서 근거 부족을 업무 규칙에 전달한다.
        val verdict = ReadingSemantics.parse(raw, listOf(question()), "COMPREHENSION").single()

        // 검증
        assertEquals(
            "answer is not sufficiently supported",
            ReadingSemantics.rejection(verdict, "A", "COMPREHENSION", "CONTENT", 1),
        )
    }

    /** 엄격한 진릿값 세 필드가 문자열, 숫자 또는 null을 받으면 프로토콜 오류를 반환하는지 확인한다. */
    @Test
    fun `Reading StrictBool은 문자열과 숫자를 허용하지 않는다`() {
        // 일반 JavaScript에서 참으로 해석할 수 있는 값과 null을 구별해 준비한다.
        val values = listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonNull)

        // 실행 및 검증: 원본 Pydantic의 StrictBool 세 필드 계약을 유지한다.
        for (key in listOf("stemPresuppositionsSupported", "distinctReadingTask", "boundedStructureScope")) {
            for (value in values) {
                val error = assertFailsWith<PracticeFailure> {
                    ReadingSemantics.parse(response(key to value), listOf(question()), "STRUCTURE")
                }
                assertEquals("VERIFIER_SCHEMA_INVALID", error.code)
            }
        }
    }

    /** 지문 근거 목록이 비어 있거나 다른 지문 ID 및 중복이 들어간 판정을 형식 오류로 거절하는지 확인한다. */
    @Test
    fun `잘못된 지문 근거 연결과 중복 verdict는 프로토콜 실패다`() {
        // 근거 ID 위반 세 가지와 중복 판정 레코드를 각각 독립 응답으로 만든다.
        val cases = listOf(
            response("stemEvidenceSpanIds" to JsonArray(emptyList())),
            response("stemEvidenceSpanIds" to JsonArray(listOf(JsonPrimitive("p2:s1")))),
            response("stemEvidenceSpanIds" to JsonArray(listOf(JsonPrimitive("p1:s1"), JsonPrimitive("p1:s1")))),
            JsonObject(mapOf("verdicts" to JsonArray(List(2) { response().getValue("verdicts").jsonArray.single() }))),
        )

        // 같은 질문을 연결한 상태에서 근거 목록과 판정 건수 위반이 같은 프로토콜 오류로 처리되는지 검사한다.
        for (raw in cases) {
            val error =
                assertFailsWith<PracticeFailure> { ReadingSemantics.parse(raw, listOf(question()), "COMPREHENSION") }
            assertEquals("VERIFIER_SCHEMA_INVALID", error.code)
        }
    }

    // 유효한 판정 하나에서 지정한 속성만 교체한 raw JSON을 반환한다. 파싱은 테스트 본문에서 실행한다.
    private fun response(vararg changes: Pair<String, JsonElement>): JsonObject {
        val verdict = Json.parseToJsonElement(
            """
            {"order":1,"bestAnswerKey":"A","ambiguous":false,"supported":true,"reason":"합성 판정",
             "modeFit":true,"answerLeakage":false,"contextDependent":true,"distractorsPlausible":true,
             "stemPresuppositionsSupported":true,"distinctReadingTask":true,"readingOperation":"INFERENCE",
             "stemEvidenceSpanIds":["p1:s1"],"boundedStructureScope":true}
        """,
        ).jsonObject

        // 변경 필드를 덮어쓴 뒤에만 실제 HTTP 응답과 같은 배열 구조로 감싼다.
        return buildJsonObject { put("verdicts", JsonArray(listOf(JsonObject(verdict + changes)))) }
    }

    private fun question() = PracticeQuestionContent(
        order = 1, questionType = PracticeQuestionType.SINGLE_CHOICE, difficulty = PracticeDifficulty.CURRENT,
        complexityBand = 3, passageId = "p1", passageText = "Mina brought an umbrella.", prompt = "Synthetic question",
        options = listOf("A", "B", "C", "D").map { PracticeOption(it, "Option $it") }, correctAnswer = listOf("A"),
        skillTag = "CONTENT", explanationOrigin = "합성 해설", explanationLearning = "Synthetic explanation",
    )
}
