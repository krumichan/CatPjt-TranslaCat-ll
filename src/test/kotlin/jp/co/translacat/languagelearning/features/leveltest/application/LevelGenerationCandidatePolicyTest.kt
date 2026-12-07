package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelGenerationCandidatePolicy
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals

class LevelGenerationCandidatePolicyTest {
    /** 문항별 요청과 후보를 주면 허용 여부와 첫 거절 사유가 이전 Python 기준과 일치함을 확인한다. */
    @Test
    fun `Python 후보 내용 검사와 첫 거절 이유를 모든 문항 유형에서 보존한다`() {
        // 준비: 원본의 모든 문항 유형 정상 사례와 표시·정답·언어·참조 오류를 실행한 45개 golden이다.
        val cases = Json.parseToJsonElement(
            checkNotNull(
                javaClass.getResource(
                    "/contracts/leveltest-candidate-policy-python-golden.json",
                ),
            ).readText(),
        ).jsonArray
        for (element in cases) {
            val fixture = element.jsonObject

            // 정규화된 후보를 요청 슬롯에 대조한다. 여러 조건이 위반되어도 원본의 첫 사유를 비교 대상으로 삼는다.
            val reason = LevelGenerationCandidatePolicy.rejection(
                fixture.getValue("request").jsonObject,
                fixture.getValue("candidate").jsonObject,
            )

            // 검증
            assertEquals(
                fixture.getValue("reason").jsonPrimitive.contentOrNull, reason,
                fixture.getValue("name").jsonPrimitive.content,
            )
        }
    }
}
