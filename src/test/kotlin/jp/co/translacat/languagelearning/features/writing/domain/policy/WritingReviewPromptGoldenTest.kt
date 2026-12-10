package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals

class WritingReviewPromptGoldenTest {
    private val cases = Json.parseToJsonElement(
        requireNotNull(
            javaClass.getResource(
                "/contracts/writing-review-prompt-python-golden.json",
            ),
        ).readText(),
    ).jsonArray

    /** Python 기준의 일반·재판정 지침과 입력을 대조하고, 승인된 비교 항목과 보정 안내만 프롬프트에 추가됐는지 검증한다. */
    @Test
    fun `ordinary reviewer preserves baseline with approved semantic comparison and calibration additions`() {
        for (entry in cases) {
            val row = entry.jsonObject
            val request = row.getValue("request").jsonObject
            val draft = WritingCandidatePolicy.parse(row.getValue("draft").jsonObject)
            val name = row.getValue("name").jsonPrimitive.content

            // 같은 후보에서 변경을 비교할 수 있도록 프롬프트 생성 전 입력 해시를 먼저 확인한다.
            val expectedHash = row.getValue("contentHash").jsonPrimitive.content
            assertEquals(expectedHash, WritingCandidatePolicy.contentHash(request, draft), name)
            assertEquals(WritingDiversityPromptContract.calibratedInstructions(
                row.getValue("instructions").jsonPrimitive.content,
            ), WritingReviewPrompt.instructions, name)
            assertEquals(
                WritingDiversityPromptContract.calibratedInstructions(
                    row.getValue("adjudicatorInstructions").jsonPrimitive.content,
                ),
                WritingReviewPrompt.adjudicatorInstructions, name,
            )
            val expected = row.getValue("prompt").jsonPrimitive.content
            val actual = WritingReviewPrompt.build(request, draft, "synthetic-candidate", expectedHash)
            // 과거 원문은 그대로 두고 R 비교 ID와 알려지지 않은 안내 null만 명시적으로 추가한다.
            val original = payload(expected).jsonObject
            val audit = original.getValue("diversityAudit").jsonObject
            val retained = audit.getValue("retainedCurrentItems").jsonArray
            val expectedPayload = if (retained.isEmpty()) original else JsonObject(original + (
                "diversityAudit" to JsonObject(audit + (
                    "retainedCurrentItems" to WritingDiversityPromptContract.historicalRows(retained)
                ))
            ))
            val expectedFrame = if (retained.isEmpty()) frame(expected) else frame(expected).replace(
                "<writing-review-data>", WritingDiversityPromptContract.review + "\n<writing-review-data>",
            )

            // JSON 본문과 나머지 안내 문구를 분리해 형식의 차이와 업무 계약의 차이를 가려낸다.
            assertEquals(expectedPayload, payload(actual), name)
            assertEquals(expectedFrame, frame(actual), name)
        }
    }

    private fun payload(prompt: String) = Json.parseToJsonElement(
        prompt.substringAfter("<writing-review-data>\n").substringBefore("\n</writing-review-data>"),
    )

    private fun frame(prompt: String) = prompt.replace(
        Regex("(?s)(<writing-review-data>\\n).*?(\\n</writing-review-data>)"), "$1PAYLOAD$2",
    )
}
