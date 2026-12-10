package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.application.WritingEvaluationContextBuilder
import jp.co.translacat.languagelearning.features.writing.domain.model.*
import kotlinx.serialization.json.*
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class WritingEvaluationGoldenTest {
    private val golden = Json.parseToJsonElement(
        requireNotNull(javaClass.getResource("/contracts/writing-evaluation-python-golden.json")).readText(),
    ).jsonObject

    /** 공유 쓰기 평가의 기록된 모델 입력과 출력에서 점수와 프롬프트가 기존 Python 계약대로 계산되는지 확인한다. */
    @Test
    fun `Python 원본 합성 점수와 프롬프트를 대조한다`() {
        golden.getValue("scores").jsonArray.forEach { case ->
            val raw = case.jsonObject.getValue("raw").jsonObject
            val result = WritingScoring.score(
                WritingRawScores(
                    raw.getValue("meaning").jsonPrimitive.double,
                    raw.getValue("grammar").jsonPrimitive.double,
                    raw.getValue("vocabulary").jsonPrimitive.double,
                    raw.getValue("naturalness").jsonPrimitive.double,
                    raw.getValue("expression").jsonPrimitive.double,
                ),
            )
            assertEquals(case.jsonObject.getValue("overall").jsonPrimitive.int, result.overall)
            val rounded = case.jsonObject.getValue("rounded").jsonObject
            assertEquals(rounded.getValue("meaning").jsonPrimitive.int, result.meaning)
            assertEquals(rounded.getValue("grammar").jsonPrimitive.int, result.grammar)
            assertEquals(rounded.getValue("vocabulary").jsonPrimitive.int, result.vocabulary)
            assertEquals(rounded.getValue("naturalness").jsonPrimitive.int, result.naturalness)
            assertEquals(rounded.getValue("expression").jsonPrimitive.int, result.expression)
        }
        assertEquals(
            golden.getValue("prompt").jsonPrimitive.content,
            WritingEvaluationAssets.prompt(
                "DAILY", "ko", "en", golden.getValue("compactPayload").jsonPrimitive.content,
            ),
        )
    }

    /** 동일한 저장 세트·문항·응답으로 최소 요청과 근거를 추가한 평가 요청을 각각 만들어 직렬화와 키워드 추출을 비교한다. */
    @Test
    fun `저장된 Writing 상태에서 만든 평가 요청은 Python Pydantic payload와 같다`() {
        val date = LocalDate.parse("2026-09-26")
        val set = WritingSet(
            1, 101, date, WritingType.FREE, "synthetic", 1, WritingSetStatus.READY,
            """{"originLanguage":"ko","learningLanguage":"en"}""", "v1", 0, null, null, null,
        )
        val item = WritingItem(2, 1, 101, 1, WritingDifficulty.NORMAL, "합성 질문", "[]", "[]", "합성 포커스", "[]", "[]", "[]")
        val answer = WritingAnswer(3, 2, 101, date, "A synthetic answer.", WritingEvaluationStatus.PENDING)
        val context =
            WritingEvaluationContextBuilder.build("synthetic-writing-eval", set, item, answer, "ko", "en", date)
        assertEquals(golden.getValue("compactPayload").jsonPrimitive.content, context.compactRequestJson)
        // 최소 요청을 확인한 뒤 키워드와 추가 자료를 넣어 같은 저장 상태에서 만들어지는 확장 요청을 비교한다.
        val rich = WritingEvaluationContextBuilder.build(
            "synthetic-writing-eval",
            // 원본 golden payload는 바꾸지 않고 기존 합성 과제의 알려진 언어를 snapshot에 명시한다.
            set.copy(snapshotJson = JsonObject(
                Json.parseToJsonElement(golden.getValue("richSnapshotJson").jsonPrimitive.content).jsonObject +
                    mapOf("originLanguage" to JsonPrimitive("ko"), "learningLanguage" to JsonPrimitive("en")),
            ).toString()),
            item.copy(keywordsJson = "[\"travel\"]"), answer, "ko", "en", date,
        )
        assertEquals(golden.getValue("richCompactPayload").jsonPrimitive.content, rich.compactRequestJson)
        assertEquals(listOf("travel"), rich.canonicalKeys)
    }
}
