package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class WritingDiversityPlanGoldenTest {
    /** 기록된 Python 프롬프트에 포함된 자유 범위·키워드 집중 정책의 다양성 입력이 같은 구조로 계산되는지 확인한다. */
    @Test
    fun `Python 생성 프롬프트의 선택 키워드 없는 다양성 계획을 재현한다`() {
        val golden = Json.parseToJsonElement(
            requireNotNull(javaClass.getResource("/contracts/writing-generation-python-golden.json")).readText(),
        ).jsonObject
        val request = golden.getValue("request").jsonObject
        val prompt = golden.getValue("prompt").jsonPrimitive.content
        val payload = Json.parseToJsonElement(
            prompt.substringAfter("<learning-data>\n")
                .substringBefore("\n</learning-data>"),
        ).jsonObject
        assertEquals(payload.getValue("writingDiversityPlan"), WritingDiversityPolicy.plan(request).payload())
        // 기본 요청을 검증한 뒤 선택 상태가 다른 두 정책에서도 별도 다양성 계획을 확인한다.
        for (name in listOf("unconstrainedWindow", "keywordFocused")) {
            val case = golden.getValue(name).jsonObject
            assertEquals(
                case.getValue("plan"), WritingDiversityPolicy.plan(case.getValue("request").jsonObject).payload(),
            )
        }
    }
}
