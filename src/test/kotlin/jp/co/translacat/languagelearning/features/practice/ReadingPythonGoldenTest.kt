package jp.co.translacat.languagelearning.features.practice

import jp.co.translacat.languagelearning.features.practice.domain.PracticePolicy
import jp.co.translacat.languagelearning.features.practice.domain.ReadingSemantics
import jp.co.translacat.languagelearning.features.practice.domain.ReadingVerdict
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals

class ReadingPythonGoldenTest {
    private val golden = Json.parseToJsonElement(
        checkNotNull(
            javaClass.getResourceAsStream(
                "/contracts/practice-python-golden.json",
            ),
        ).bufferedReader(Charsets.UTF_8).use { it.readText() },
    ).jsonObject

    /** Python에서 고정한 모든 모드·band에 대해 Kotlin의 슬롯 순서, 난이도와 skill 태그가 동일한지 검사한다. */
    @Test
    fun `Python 전체 Reading 모드 band curriculum과 동일하다`() {
        // Kotlin 출력으로 기대값을 만들지 않고 기존 Python 고정 결과를 가져온다.
        val cases = golden.getValue("slots").jsonArray

        // 각 모드와 band를 실행해 위치별 슬롯 순서 및 필드를 비교한다.
        cases.forEach { item ->
            val value = item.jsonObject
            val actual = PracticePolicy.slots(
                value.getValue("mode").jsonPrimitive.content, value.getValue("band").jsonPrimitive.int,
            )
            val expected = value.getValue("slots").jsonArray.map { it.jsonObject }
            assertEquals(expected.map { it.getValue("globalOrder").jsonPrimitive.int }, actual.map { it.globalOrder })
            assertEquals(
                expected.map { it.getValue("difficulty").jsonPrimitive.content }, actual.map { it.difficulty.name },
            )
            assertEquals(
                expected.map { it.getValue("complexityBand").jsonPrimitive.int }, actual.map { it.complexityBand },
            )
            assertEquals(expected.map { it.getValue("skillTag").jsonPrimitive.content }, actual.map { it.skillTag })
        }
    }

    /** Python의 복합 품질 실패 입력을 적용해 여러 사유가 동시에 해당될 때 같은 처분과 사유를 반환하는지 확인한다. */
    @Test
    fun `Python semantic 판정의 복합 실패 우선순위를 유지한다`() {
        // 거절 사유가 겹치는 입력과 채택 입력을 기존 고정 데이터에서 읽는다.
        val cases = golden.getValue("semantics").jsonArray

        // 먼저 판정 입력을 복원한 뒤 실제 도메인 거절 규칙을 실행한다. 사유뿐 아니라 채택 여부도 확인한다.
        cases.forEach { item ->
            val value = item.jsonObject
            val input = value.getValue("assessment").jsonObject
            fun flag(key: String) = input.getValue(key).jsonPrimitive.boolean
            val verdict = ReadingVerdict(
                1, input.getValue("best_answer_key").jsonPrimitive.content,
                flag("ambiguous"), flag("supported"), flag("mode_fit"), flag("answer_leakage"),
                flag("distractors_plausible"),
                flag("stem_presuppositions_supported"), flag("distinct_reading_task"),
                input.getValue("reading_operation").jsonPrimitive.content,
                listOf("p1:s1"),
            )
            val reason = ReadingSemantics.rejection(
                verdict, "A", value.getValue("mode").jsonPrimitive.content,
                value.getValue("skill").jsonPrimitive.content, value.getValue("position").jsonPrimitive.int,
            )
            assertEquals(value.getValue("action").jsonPrimitive.content, if (reason == null) "ACCEPT" else "REJECT")
            assertEquals(
                value.getValue("reason").jsonPrimitive.content, reason ?: "semantic verifier accepted candidate",
            )
        }
    }
}
