package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.support.withWritingReviewFixtures
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingCandidatePolicy
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingSourceRecovery
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingReviewProtocolException
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionCommand
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WritingReviewExecutionRetryTest {
    private val golden = Json.parseToJsonElement(
        requireNotNull(
            javaClass.getResource(
                "/contracts/writing-source-recovery-python-golden.json",
            ),
        ).readText(),
    ).jsonObject

    /** 가이드 작문 검증의 시간 초과만 남은 전체 마감 안에서 같은 후보로 재시도한다. */
    @Test
    fun `가이드 후보 검증 시간 초과 시 전체 마감만큼 한 번 더 요청한다`() = runBlocking {
        // 재시도 가능한 작문 유형과 전체 마감의 경계값을 고정 시각에서 각각 비교한다.
        val initial = Instant.parse("2026-12-04T00:00:00Z")
        val firstDeadline = initial.plusSeconds(30)
        val draft = WritingCandidatePolicy.parse(golden.getValue("localized").jsonObject)
        val request = golden.getValue("request").jsonObject
        val cases = listOf(
            Triple("GUIDED", initial.plusSeconds(60), initial.plusSeconds(60)),
            Triple("GUIDED", initial.plusSeconds(240), initial.plusSeconds(75)),
            Triple("GUIDED", firstDeadline, null),
            Triple("TRANSLATION", initial.plusSeconds(240), null),
        )

        // 첫 검증 마감을 재현하고 재호출의 내용과 시간 경계를 모두 확인한다.
        for ((type, overall, expectedRetryDeadline) in cases) {
            var now = initial
            val clock = object : Clock() {
                override fun instant() = now
                override fun getZone(): ZoneId = ZoneOffset.UTC
                override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
            }
            val commands = mutableListOf<ModelExecutionCommand>()
            val execution = WritingReviewExecution(ModelExecutionPort { command ->
                commands += command
                now = command.deadlineUtc
                throw ModelExecutionFailure("MODEL_DEADLINE_EXCEEDED", 504, false)
            }, clock)
            val input = JsonObject(request + ("writingType" to JsonPrimitive(type)))
            val failure = assertFailsWith<ModelExecutionFailure> {
                execution.assess(input, draft, "deadline-case", firstDeadline, recoveryDeadlineUtc = overall)
            }


            // 마감 이외의 요청 내용은 같아야 같은 후보에서 실패를 재검증한다는 계약이 유지된다.
            assertEquals("MODEL_DEADLINE_EXCEEDED", failure.code)
            val first = commands.first()
            assertEquals(firstDeadline, first.deadlineUtc)
            assertEquals(listOfNotNull(first, expectedRetryDeadline?.let { first.copy(deadlineUtc = it) }), commands)
        }
    }

    /** 원본 보존 결과가 서로 모순되면 동일한 추적 ID로 한 번만 재검증하고 유효한 응답을 채택해야 한다. */
    @Test
    fun `일반 복구본의 프로토콜 실패는 같은 후보로 한 번만 재검증한다`() = runBlocking {
        // 준비: 첫 응답의 source 상태·문제 목록만 모순되게 한다.
        val valid = golden.getValue("reviewOutput").jsonObject
        val invalid = JsonObject(
            valid + ("sourcePreservation" to buildJsonObject {
                put("status", "PASS")
                put("issues", JsonArray(listOf(JsonPrimitive("MEANING_CHANGED"))))
                put("evidenceSegmentIds", JsonArray(listOf(JsonPrimitive("S0"), JsonPrimitive("O1"))))
            }),
        )
        val seen = mutableListOf<String>()
        var calls = 0
        val model = ModelExecutionPort { command ->
            seen += command.traceId
            calls++
            ModelExecutionResult(if (calls == 1) invalid else valid, 7, 2, "synthetic", "synthetic")
        }
        val execution = WritingReviewExecution(model.withWritingReviewFixtures())
        val request = golden.getValue("request").jsonObject
        val draft = WritingCandidatePolicy.parse(golden.getValue("localized").jsonObject)
        val evidence = WritingSourceRecovery.Evidence(
            golden.getValue("draft").jsonObject.getValue("originText").jsonPrimitive.content,
            golden.getValue("itemHash").jsonPrimitive.content,
        )

        // 실행: 기존 일반 검증 최대 2회 안에서 두 번째 응답을 검사한다.
        val result = execution.assess(
            request, draft, golden.getValue("reviewId").jsonPrimitive.content,
            Instant.now().plusSeconds(30), sourceRecovery = evidence,
        )

        // 검증: 모순 응답을 임의 보정하지 않았고 두 호출이 같은 결합 ID를 사용했다.
        assertEquals(2, calls)
        assertEquals(
            listOf(
                golden.getValue("reviewId").jsonPrimitive.content,
                golden.getValue("reviewId").jsonPrimitive.content,
            ),
            seen,
        )
        assertEquals("PASS", result.review.sourcePreservation?.status)
    }

    /** 근거 선택이 중복되거나 허용 목록을 벗어나거나 자료형이 틀리면 응답을 거부해야 한다. */
    @Test
    fun `번역 검증은 중복 목록과 알 수 없는 근거 키를 승인하지 않는다`() = runBlocking {
        // 준비: 실제 번역 검증 스키마에서 O1은 값 하나만 가진다.
        val request = golden.getValue("request").jsonObject
        val draft = WritingCandidatePolicy.parse(golden.getValue("localized").jsonObject)
        val valid = golden.getValue("reviewOutput").jsonObject
        val selections = listOf(
            JsonArray(listOf(JsonPrimitive("O1"), JsonPrimitive("O1"))),
            buildJsonObject { put("O1", true); put("N1", false) },
            buildJsonObject { put("O1", "true") },
        )
        val schemaChecks = mutableListOf<JsonElement>()
        for (selection in selections) {
            val execution = WritingReviewExecution(ModelExecutionPort { command ->
                val schema = checkNotNull(command.responseSchema).getValue("properties").jsonObject
                    .getValue("difficultyEvidenceSegmentIds")
                schemaChecks += schema
                ModelExecutionResult(
                    JsonObject(valid + ("difficultyEvidenceSegmentIds" to selection)), 7, 2, "synthetic", "synthetic",
                )
            })
            val source = WritingSourceRecovery.Evidence(
                golden.getValue("draft").jsonObject.getValue("originText").jsonPrimitive.content,
                golden.getValue("itemHash").jsonPrimitive.content,
            )

            // 실행·검증: 기존 두 번 한도 안에서 구조가 잘못된 응답은 항상 거부한다.
            assertEquals("EVIDENCE_SELECTION_INVALID", assertFailsWith<WritingReviewProtocolException> {
                execution.assess(request, draft, "bad-evidence", Instant.now().plusSeconds(30), sourceRecovery = source)
            }.code)
        }
        assertEquals(6, schemaChecks.size)
        for (schema in schemaChecks.map { it.jsonObject }) {
            assertEquals(JsonPrimitive("object"), schema["type"])
            assertEquals(JsonArray(listOf(JsonPrimitive("O1"))), schema["required"])
            assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        }
    }

    /** 일반 평가의 명시적 거부와 독립 재판정의 제공자 오류가 각각 한 호출로 끝나는지 확인한다. */
    @Test
    fun `합법적 Provider 거부와 재판정 실패는 추가 호출하지 않는다`() = runBlocking {
        // 준비: 출력 대신 명시적 거부와 재시도 가능한 Provider 실패를 각각 반환한다.
        val request = golden.getValue("request").jsonObject
        val draft = WritingCandidatePolicy.parse(golden.getValue("localized").jsonObject)
        var refusalCalls = 0
        val refusal = WritingReviewExecution(
            ModelExecutionPort {
                refusalCalls++
                throw ModelExecutionFailure("REFUSAL", 422, false)
            },
        )
        var adjudicationCalls = 0
        val adjudication = WritingReviewExecution(
            ModelExecutionPort {
                adjudicationCalls++
                throw ModelExecutionFailure("PROVIDER_TIMEOUT", 503, true)
            },
        )

        // 실행: 일반 거부와 독립 재판정 실패를 각각 호출한다.
        assertFailsWith<ModelExecutionFailure> {
            refusal.assess(request, draft, "synthetic-refusal", Instant.now().plusSeconds(30))
        }
        assertFailsWith<ModelExecutionFailure> {
            adjudication.assess(
                request, draft, "synthetic-adjudication",
                Instant.now().plusSeconds(30), adjudicator = true,
            )
        }

        // 검증: 두 실패 모두 기존 정책상 한 번의 모델 호출로 종료된다.
        assertEquals(1, refusalCalls)
        assertEquals(1, adjudicationCalls)
    }
}
