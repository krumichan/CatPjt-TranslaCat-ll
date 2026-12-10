package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals

class WritingDiversityValidatorGoldenTest {
    private val golden = Json.parseToJsonElement(
        requireNotNull(javaClass.getResource("/contracts/writing-diversity-python-golden.json")).readText(),
    ).jsonObject

    /** Python의 텍스트 정규화와 문자 3-gram 유사도를 합성 사례로 각각 비교한다. */
    @Test
    fun `Python 정규화와 3 gram cosine을 재현한다`() {
        for (case in golden.getValue("normalization").jsonArray) {
            val value = case.jsonObject
            assertEquals(
                value.getValue("normalized").jsonPrimitive.content,
                WritingDiversityValidator.normalize(value.getValue("input").jsonPrimitive.content),
            )
        }
        // 정규화 결과를 비교한 다음 별도 유사도 사례를 사용해 수치 계산의 차이를 확인한다.
        for (case in golden.getValue("cosine").jsonArray) {
            val value = case.jsonObject
            assertEquals(
                value.getValue("value").jsonPrimitive.double,
                WritingDiversityValidator.cosine(
                    value.getValue("left").jsonPrimitive.content,
                    value.getValue("right").jsonPrimitive.content,
                ),
                1e-10,
            )
        }
    }

    /** 세션·최근 이력이 포함된 후보마다 승인 여부와 거절 사유, 근거 해시가 기록된 결과와 일치하는지 확인한다. */
    @Test
    fun `Python 현재 이력 다양성 판정과 hash 증거를 재현한다`() {
        for (case in golden.getValue("cases").jsonArray) {
            val value = case.jsonObject
            val accepted = value.getValue("accepted").jsonArray.map { entry ->
                entry.jsonObject.let {
                    it.getValue("content").jsonPrimitive.content to it.getValue(
                        "metadata",
                    ).jsonObject
                }
            }
            val decision = WritingDiversityValidator(
                value.getValue("context").jsonObject,
                value.getValue("relaxed").jsonPrimitive.boolean,
            ).validate(
                value.getValue("content").jsonPrimitive.content,
                value.getValue("metadata").jsonObject, accepted,
            )
            val name = value.getValue("name").jsonPrimitive.content
            assertEquals(value.getValue("acceptedDecision").jsonPrimitive.boolean, decision.accepted, name)
            assertEquals(
                value.getValue("reason").let { if (it is JsonNull) null else it.jsonPrimitive.content },
                decision.reason, name,
            )
            assertEquals(value.getValue("finalizedMetadata"), decision.metadata, name)
        }
    }
}
