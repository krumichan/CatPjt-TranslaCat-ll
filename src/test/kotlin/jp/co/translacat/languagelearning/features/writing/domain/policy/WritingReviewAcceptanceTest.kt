package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WritingReviewAcceptanceTest {
    private val cases: JsonArray by lazy {
        val text = checkNotNull(javaClass.getResourceAsStream("/contracts/writing-acceptance-python-golden.json"))
            .bufferedReader().use { it.readText() }
        Json.parseToJsonElement(text).jsonObject.getValue("cases").jsonArray
    }

    /** Python 기준 데이터의 16개 응답을 같은 단계와 난이도로 판정하고 각 결정 동작과 이유가 일치하는지 확인한다. */
    @Test
    fun `Python 기존 판정 함수의 합성 golden 16건과 순서 및 이유가 같다`() {
        assertEquals(16, cases.size)

        // 기준 응답을 먼저 실제 파서로 읽어 결정 함수가 받는 입력을 동일하게 구한다.
        for (element in cases) {
            val case = element.jsonObject
            val repaired = case.getValue("repaired").jsonPrimitive.boolean
            val review = WritingReviewParser.parse(case.getValue("review").jsonObject, repaired)
            val decision = WritingReviewAcceptance.decide(
                review = review,
                targetBand = case.getValue("targetBand").jsonPrimitive.int,
                writingType = WritingType.valueOf(case.getValue("writingType").jsonPrimitive.content),
                adjudicated = case.getValue("adjudicated").jsonPrimitive.boolean,
                allowAdjacentRecheck = case.getValue("allowAdjacentRecheck").jsonPrimitive.boolean,
                repaired = repaired,
            )
            assertEquals(
                case.getValue("action").jsonPrimitive.content to case.getValue("reason").jsonPrimitive.content,
                decision.action to decision.reason,
                case.getValue("name").jsonPrimitive.content,
            )
        }
    }

    /** 보존 판정이 PASS인데 실패 사유가 있으면 승인 판단에 들어가기 전에 파서가 서로 모순된 응답으로 거절하는지 확인한다. */
    @Test
    fun `보정 보존 PASS와 실패 issue의 모순은 승인 전에 프로토콜 오류가 된다`() {
        val review = cases.first { it.jsonObject.getValue("name").jsonPrimitive.content == "repair-pass" }
            .jsonObject.getValue("review").jsonObject
        val preservation = review.getValue("revisionPreservation").jsonObject
        val invalid = JsonObject(
            review + ("revisionPreservation" to JsonObject(
                preservation + ("issues" to buildJsonArray { add("COSMETIC_ONLY") }),
            )),
        )
        val failure =
            assertFailsWith<WritingReviewProtocolException> { WritingReviewParser.parse(invalid, repaired = true) }
        assertEquals("REVISION_STATUS_ISSUE_MISMATCH", failure.code)
    }

    /** 결합 해시 누락과 기준 판정·사유 불일치를 실행 가능한 품질 결과로 해석하지 않고 각각 프로토콜 오류로 돌려주는지 확인한다. */
    @Test
    fun `누락 필드와 실패 criterion 불일치는 품질 거부로 둔갑하지 않는다`() {
        val original = cases.first().jsonObject.getValue("review").jsonObject
        val missing = JsonObject(original - "contentHash")
        assertEquals(
            "SCHEMA_FIELDS_INVALID",
            assertFailsWith<WritingReviewProtocolException> { WritingReviewParser.parse(missing) }.code,
        )

        // 해시 누락과 별도로 유효성 기준과 사유의 모순만 넣어 다른 오류를 검사한다.
        val inconsistent = JsonObject(original + ("issues" to buildJsonArray { add("TASK_TYPE") }))
        assertEquals(
            "CRITERION_ISSUE_MISMATCH",
            assertFailsWith<WritingReviewProtocolException> { WritingReviewParser.parse(inconsistent) }.code,
        )
    }

    /** 응답을 기준 수정본의 후보 ID·내용 해시 및 원문 근거 범위에 결합하고, 하나씩 변경한 응답의 오류가 구분되는지 확인한다. */
    @Test
    fun `검증 응답은 실제 수정본의 식별자 해시 세그먼트와 결합한다`() {
        val base = WritingReviewParser.parse(cases.first().jsonObject.getValue("review").jsonObject)
        val draft = WritingDraftEvidence("synthetic origin", emptyList(), emptyList(), emptyList(), "synthetic note")
        fun failure(review: WritingReview) = WritingReviewBinding.failure(
            review, draft, "synthetic-candidate", "a".repeat(64),
        )

        // 기준 응답이 일치함을 확인한 뒤 식별자·해시·근거를 하나씩 바꿔 각 결합 규칙을 대조한다.
        assertEquals(null, failure(base))
        assertEquals("VERIFIER_IDENTITY_MISMATCH", failure(base.copy(candidateId = "other")))
        assertEquals("VERIFIER_CONTENT_HASH_MISMATCH", failure(base.copy(contentHash = "b".repeat(64))))
        assertEquals("VERIFIER_EVIDENCE_SEGMENT_INVALID", failure(base.copy(difficultyEvidenceIds = listOf("F1"))))
        assertEquals("VERIFIER_EVIDENCE_SCOPE_MISMATCH", failure(base.copy(difficultyEvidenceIds = listOf("N1"))))
        assertEquals(
            "VERIFIER_EVIDENCE_SCOPE_MISMATCH",
            failure(
                base.copy(
                    checks = base.checks.map {
                        if (it.criterion == "NOTE_QUALITY") it.copy(
                            evidenceIds = listOf("O1"),
                        ) else it
                    },
                ),
            ),
        )
        assertEquals(
            "VERIFIER_EVIDENCE_SCOPE_MISMATCH",
            failure(
                base.copy(
                    checks = base.checks.map {
                        if (it.criterion == "ANSWER_LEAK") it.copy(
                            evidenceIds = listOf("O1"),
                        ) else it
                    },
                ),
            ),
        )
    }

    /** 보정본의 원문·보존 근거와 수정 해시를 각각 비교해 서로 다른 범위의 근거와 오래된 해시를 거절하는지 확인한다. */
    @Test
    fun `보정 검증의 production 및 preservation 근거와 revision hash를 검사한다`() {
        val repaired = cases.first { it.jsonObject.getValue("name").jsonPrimitive.content == "repair-pass" }
            .jsonObject.getValue("review").jsonObject
        val base = WritingReviewParser.parse(repaired, repaired = true)
        val draft = WritingDraftEvidence("synthetic origin", emptyList(), emptyList(), emptyList(), "synthetic note")
        fun failure(review: WritingReview) = WritingReviewBinding.failure(
            review, draft, "synthetic-candidate", "a".repeat(64), "b".repeat(64),
        )
        assertEquals(null, failure(base))
        assertEquals(
            "VERIFIER_PRODUCTION_EVIDENCE_INVALID",
            failure(
                base.copy(
                    demands = base.demands?.map { it.copy(evidenceIds = listOf("N1")) },
                ),
            ),
        )
        assertEquals(
            "VERIFIER_REVISION_EVIDENCE_INVALID",
            failure(
                base.copy(
                    preservation = base.preservation?.copy(evidenceIds = listOf("B0", "N1")),
                ),
            ),
        )
        assertEquals("VERIFIER_REVISION_HASH_MISMATCH", failure(base.copy(revisionHash = "c".repeat(64))))
    }

    /** 일반·보정 스키마를 Python 기준과 대조해 승인된 demand 조합 외에는 기존 계약이 유지되는지 확인한다. */
    @Test
    fun `업무 Schema는 원본 golden에 승인된 demand 교차 제약만 더한다`() {
        val expected =
            checkNotNull(javaClass.getResourceAsStream("/contracts/writing-review-schema-python-golden.json"))
                .bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
        val draft = WritingDraftEvidence(
            "Synthetic origin", listOf("Synthetic fact"), listOf("Synthetic intent"),
            listOf("Synthetic limit"), "Synthetic focus",
        )
        assertEquals(
            WritingDemandSchemaContract.upgrade(expected.getValue("task")),
            WritingReviewSchema.build(
                draft, "synthetic-candidate", "a".repeat(64),
            ),
        )
        assertEquals(
            WritingDemandSchemaContract.upgrade(expected.getValue("repaired")),
            WritingReviewSchema.build(
                draft, "synthetic-candidate", "a".repeat(64), "b".repeat(64),
            ),
        )
    }
}
