package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WritingCandidatePolicyGoldenTest {
    private val cases = Json.parseToJsonElement(
        requireNotNull(
            javaClass.getResource(
                "/contracts/writing-candidate-policy-python-golden.json",
            ),
        ).readText(),
    ).jsonArray

    /** Python의 쓰기 후보 검사 사례를 읽어 입력이 겹쳐 위반하는 경우에도 첫 거절과 현지화된 설명을 동일하게 처리하는지 검사한다. */
    @Test
    fun `current Python draft checks retain rejection order and note localization`() {
        // 동일한 요청과 후보를 기준 결과와 비교해 정규화 후 품질 검사의 첫 거절 순서를 확인한다.
        for (entry in cases) {
            val row = entry.jsonObject
            val request = row.getValue("request").jsonObject
            val draft = WritingCandidatePolicy.parse(row.getValue("draft").jsonObject)
            val type = WritingType.valueOf(request.getValue("writingType").jsonPrimitive.content)
            val name = row.getValue("name").jsonPrimitive.content
            assertEquals(
                row.getValue("reason").takeUnless { it == JsonNull }?.jsonPrimitive?.content,
                WritingCandidatePolicy.reason(request, type, 3, draft), name,
            )
            assertEquals(
                row.getValue("noteNeedsLocalization").jsonPrimitive.boolean,
                WritingCandidatePolicy.noteNeedsLocalization("ko", draft), name,
            )
        }
    }

    /** 정상 후보의 미정의 필드와 잘못된 다양성 분류를 각각 추가해 업무상 거절과 구분되는 스키마 실패를 확인한다. */
    @Test
    fun `unknown fields and malformed classification remain candidate schema errors`() {
        val valid = cases.first().jsonObject.getValue("draft").jsonObject
        assertFailsWith<WritingCandidateProtocolException> {
            WritingCandidatePolicy.parse(JsonObject(valid + ("answer" to JsonPrimitive("not allowed"))))
        }
        // 첫 실패와 별도로 내부 메타데이터의 분류가 어긋나는 경우를 검사한다.
        val metadata = valid.getValue("diversityMetadata").jsonObject
        assertFailsWith<WritingCandidateProtocolException> {
            WritingCandidatePolicy.parse(
                JsonObject(
                    valid + ("diversityMetadata" to
                        JsonObject(metadata + ("requiresBackgroundKnowledge" to JsonPrimitive("false")))),
                ),
            )
        }
    }
}
