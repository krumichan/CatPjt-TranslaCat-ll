package jp.co.translacat.languagelearning.shared.ai

import jp.co.translacat.languagelearning.support.withWritingReviewFixtures
import jp.co.translacat.languagelearning.features.writing.application.WritingEvaluationExecution
import jp.co.translacat.languagelearning.features.writing.application.WritingGenerationExecution
import jp.co.translacat.languagelearning.features.writing.application.WritingNoteLocalizationExecution
import jp.co.translacat.languagelearning.features.writing.application.WritingReviewExecution
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.features.writing.domain.policy.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 별도 aiHttpIntegrationTest에서만 실행한다. 실제 FastAPI route/auth/provider adapter를 통과한다. */
class ModelExecutionHttpIntegrationTest {
    /** 저장된 작문 후보와 별도 Mini 검증 응답을 사용해 안내 문구만 바뀌고 원문은 유지되는지 확인한다. */
    @Test
    fun `LL note 제안은 Python 범용 HTTP 뒤의 별도 Mini 검사 없이는 승인하지 않는다`() {
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val golden = Json.parseToJsonElement(
            requireNotNull(
                javaClass.getResource(
                    "/contracts/writing-note-python-golden.json",
                ),
            ).readText(),
        ).jsonObject
        val request = golden.getValue("request").jsonObject
        val draft = WritingCandidatePolicy.parse(golden.getValue("draft").jsonObject)

        // 동일한 후보 ID와 검토 ID를 넘겨 새 제안이 기존 검토에 묶여야 하는 경로를 실행한다.
        HttpModelExecution(url, "synthetic-local-model-key").use { model ->
            val result = runBlocking {
                WritingNoteLocalizationExecution(model).localize(
                    request, draft, golden.getValue("candidateId").jsonPrimitive.content,
                    3, Instant.now().plusSeconds(15),
                    golden.getValue("reviewId").jsonPrimitive.content,
                )
            }

            // 검사 완료 이유와 수정 범위를 대조한다. 원문을 다시 생성한 결과는 통과할 수 없다.
            assertEquals("VERIFIED_NOTE_LOCALIZED", result.reason)
            assertEquals(
                golden.getValue("localized").jsonObject.getValue("focusReason").jsonPrimitive.content,
                result.draft?.focusReason,
            )
            assertEquals(draft.originText, result.draft?.originText)
        }
    }

    /** 목표 보정 후보를 HTTP로 만든 뒤 보존 필드 불일치와 실제 B4 판정을 각각 거절하는지 확인한다. */
    @Test
    fun `TARGETED_REPAIR 수정본은 실제 HTTP에서 보존 교차 필드를 재검증하고 B4를 승격하지 않는다`() {
        // 준비: 일정과 이유를 직접 고르는 FREE 입력으로 기존 보정 검증 경계를 유지한다.
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val golden = Json.parseToJsonElement(
            requireNotNull(
                javaClass.getResource(
                    "/contracts/writing-repair-choice-http.json",
                ),
            ).readText(),
        ).jsonObject
        val request = golden.getValue("request").jsonObject
        val original = WritingCandidatePolicy.parse(golden.getValue("original").jsonObject)
        val revised = WritingCandidatePolicy.parse(golden.getValue("revised").jsonObject)
        val plan = WritingDifficultyRepairPlan(
            original, WritingCandidatePolicy.contentHash(request, original), 1, WritingType.FREE,
            listOf(WritingRepairObservation("SCOPE_INTERACTION", listOf("O1"))),
            listOf(WritingRepairObservation("SCOPE_TOO_ROUTINE", listOf("O1"))),
        )
        // 실행 / 검증: 정상 보존·잘못된 교차 필드·B4 불일치를 각각 같은 HTTP 경로로 확인한다.
        HttpModelExecution(url, "synthetic-local-model-key").use { client ->
            val repairedBatch = runBlocking {
                WritingGenerationExecution(client).repair(
                    request, plan, Instant.now().plusSeconds(15),
                )
            }
            assertEquals(emptyMap(), repairedBatch.rejections)
            assertEquals(revised, repairedBatch.drafts.single())

            // 후보 생성이 고정 수정본과 일치한 뒤 별도 검토 경로에서 채택 여부를 판정한다.
            val execution = WritingReviewExecution(client.withWritingReviewFixtures())
            val accepted = runBlocking {
                execution.assess(
                    request, repairedBatch.drafts.single(), "synthetic-repaired", Instant.now().plusSeconds(15), plan,
                )
            }
            assertEquals(
                "ACCEPT",
                WritingReviewAcceptance.decide(
                    accepted.review, 5, WritingType.FREE, repaired = true,
                ).action,
            )

            // 채택 사례를 기준으로 잘못 연결된 보존 필드가 프로토콜 오류를 내는지 확인한다.
            val invalid = assertFailsWith<WritingReviewProtocolException> {
                runBlocking {
                    execution.assess(
                        request, revised, "synthetic-repaired-malformed", Instant.now().plusSeconds(15), plan,
                    )
                }
            }
            assertEquals("REVISION_STATUS_ISSUE_MISMATCH", invalid.code)

            // 구조가 올바른 B4 응답도 목표 B5에 자동으로 승격하지 않는지 확인한다.
            val b4 = runBlocking {
                execution.assess(
                    request, revised, "synthetic-repaired-b4", Instant.now().plusSeconds(15), plan,
                )
            }
            assertEquals(
                "VERIFIED_BAND_MISMATCH",
                WritingReviewAcceptance.decide(
                    b4.review, 5, WritingType.FREE, repaired = true,
                ).reason,
            )
        }
    }

    /** 과거 FREE 수정본을 현재 검토·채택 기준으로 다시 실행해 의미상 선택지를 제공하지 않는 후보를 거절하는지 확인한다. */
    @Test
    fun `선택 없이 의미가 고정된 과거 FREE repair fixture는 현재 계약에서 거부한다`() {
        // 준비: 기존 원문은 수정하지 않고, 현재의 명시적 내용 선택 계약에 대조한다.
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val historical = Json.parseToJsonElement(
            requireNotNull(javaClass.getResource("/contracts/writing-repair-python-golden.json")).readText(),
        ).jsonObject
        val request = historical.getValue("request").jsonObject
        val original = WritingCandidatePolicy.parse(historical.getValue("original").jsonObject)
        val revised = WritingCandidatePolicy.parse(historical.getValue("revised").jsonObject)
        val plan = WritingDifficultyRepairPlan(
            original, historical.getValue("baseContentHash").jsonPrimitive.content, 1, WritingType.FREE,
            listOf(WritingRepairObservation("SCOPE_INTERACTION", listOf("O1"))),
            listOf(WritingRepairObservation("SCOPE_TOO_ROUTINE", listOf("O1"))),
        )

        // 실행: 실제 HTTP와 typed parser를 거치며, 구 fixture의 양성 판정을 재사용하지 않는다.
        HttpModelExecution(url, "synthetic-local-model-key").use { client ->
            val result = runBlocking {
                WritingReviewExecution(client.withWritingReviewFixtures()).assess(
                    request, revised, "synthetic-repaired", Instant.now().plusSeconds(15), plan,
                )
            }

            // 검증: 의미 선택이 없는 과제는 band와 관계없이 TASK_TYPE으로 거부한다.
            assertEquals("EXPRESSION_ONLY", result.review.contentChoice?.status)
            val acceptance = WritingReviewAcceptance.decide(result.review, 5, WritingType.FREE, repaired = true)
            assertEquals("REJECT", acceptance.action)
            assertEquals("QUALITY_TASK_TYPE", acceptance.reason)
        }
    }

    /** 같은 작문 요청에서 정상 후보, 후보 스키마 실패, 모델 공급자 거절이 서로 다른 결과로 전달되는지 확인한다. */
    @Test
    fun `LL Writing 후보 생성은 실제 Python 실행 HTTP 뒤에서 후보 오류와 Provider 거부를 구분한다`() {
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val cases = Json.parseToJsonElement(
            requireNotNull(
                javaClass.getResource(
                    "/contracts/writing-candidate-policy-python-golden.json",
                ),
            ).readText(),
        ).jsonArray
        val request = cases.first().jsonObject.getValue("request").jsonObject
        HttpModelExecution(url, "synthetic-local-model-key").use { client ->
            val execution = WritingGenerationExecution(client)
            val batch = runBlocking {
                execution.generate(
                    request, WritingType.FREE, 3, 1, Instant.now().plusSeconds(15),
                )
            }
            assertEquals(1, batch.drafts.size)
            assertEquals(emptyMap(), batch.rejections)
            assertEquals(null, WritingCandidatePolicy.reason(request, WritingType.FREE, 3, batch.drafts.single()))

            // 같은 입력에서 fixture 선택용 ID만 바꿔 후보 파싱 실패의 집계 결과를 확인한다.
            val malformed = runBlocking {
                execution.generate(
                    JsonObject(request + ("requestId" to JsonPrimitive("synthetic-generation-malformed"))),
                    WritingType.FREE, 3, 1, Instant.now().plusSeconds(15),
                )
            }
            assertEquals(emptyList(), malformed.drafts)
            assertEquals(mapOf("CANDIDATE_SCHEMA" to 1), malformed.rejections)

            // 후보가 없는 성공 응답과 공급자가 실행을 거절한 예외를 구별한다.
            val refusal = assertFailsWith<ModelExecutionFailure> {
                runBlocking {
                    execution.generate(
                        JsonObject(request + ("requestId" to JsonPrimitive("synthetic-generation-refusal"))),
                        WritingType.FREE, 3, 1, Instant.now().plusSeconds(15),
                    )
                }
            }
            assertEquals("REFUSAL", refusal.code)
        }
    }

    /** 같은 후보를 별도 검토 HTTP에 전달해 내용 해시의 결합, 공급자 거절 및 검토 파싱 오류를 확인한다. */
    @Test
    fun `LL 독립 Writing review가 실제 Python 실행 HTTP와 테스트 Provider 응답을 구분한다`() {
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val cases = Json.parseToJsonElement(
            requireNotNull(
                javaClass.getResource(
                    "/contracts/writing-candidate-policy-python-golden.json",
                ),
            ).readText(),
        ).jsonArray
        val baseline = cases.first().jsonObject
        val request = baseline.getValue("request").jsonObject
        val draft = WritingCandidatePolicy.parse(baseline.getValue("draft").jsonObject)
        HttpModelExecution(url, "synthetic-local-model-key").use { client ->
            val execution = WritingReviewExecution(client.withWritingReviewFixtures())
            val success = runBlocking {
                execution.assess(
                    request, draft, "synthetic-candidate", Instant.now().plusSeconds(15),
                )
            }
            assertEquals("ACCEPT", WritingReviewAcceptance.decide(success.review, 3, WritingType.FREE).action)
            assertEquals(WritingCandidatePolicy.contentHash(request, draft), success.contentHash)

            // 정상 후보와 해시가 연결된 뒤, 같은 요청의 공급자 실패가 보존되는지 확인한다.
            val refusal = assertFailsWith<ModelExecutionFailure> {
                runBlocking {
                    execution.assess(
                        request, draft, "synthetic-refusal", Instant.now().plusSeconds(15),
                    )
                }
            }
            assertEquals("REFUSAL", refusal.code)
            assertEquals(
                // 검토 본문 형식 오류는 공급자 거절과 다른 타입으로 전달된다.
                "SCHEMA_FIELDS_INVALID",
                assertFailsWith<WritingReviewProtocolException> {
                    runBlocking {
                        execution.assess(
                            request, draft, "synthetic-malformed", Instant.now().plusSeconds(15),
                        )
                    }
                }.code,
            )
        }
    }

    /** 고정된 일일 작문 입력을 실제 평가 HTTP로 보내고 검증된 응답에서 종합·의미 점수를 읽는지 확인한다. */
    @Test
    fun `LL Writing 평가 프롬프트와 Schema가 실제 Python HTTP 테스트 Provider를 통과한다`() {
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val golden = Json.parseToJsonElement(
            requireNotNull(javaClass.getResource("/contracts/writing-evaluation-python-golden.json")).readText(),
        ).jsonObject
        HttpModelExecution(url, "synthetic-local-model-key").use { client ->
            // 저장한 compact payload를 사용해 Kotlin 호출이 실제 평가 스키마 경로를 통과하게 한다.
            val evaluated = runBlocking {
                WritingEvaluationExecution(client).evaluate(
                    requestId = "synthetic-writing-eval", context = "DAILY", originLanguage = "ko",
                    learningLanguage = "en",
                    compactRequestJson = golden.getValue("compactPayload").jsonPrimitive.content,
                    deadlineUtc = Instant.now().plusSeconds(15),
                )
            }

            // 응답을 읽은 뒤 서로 다른 두 점수 항목이 섞이지 않았는지 확인한다.
            assertEquals(69, evaluated.scores.overall)
            assertEquals(49, evaluated.scores.meaning)
        }
    }

    /** 실제 HTTP의 검토 출력을 LL이 파싱하고 후보에 결합한 뒤 채택하는지 확인하며, 서로 모순되는 응답은 파서가 거절해야 한다. */
    @Test
    fun `실제 Python HTTP와 테스트 Provider 뒤에서 LL Writing Schema 파서 결합 판정이 실행된다`() {
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val draft = WritingDraftEvidence("Synthetic origin", emptyList(), emptyList(), emptyList(), "Synthetic focus")
        val command = ModelExecutionCommand(
            traceId = "synthetic-writing-review",
            instructions = "Synthetic instruction",
            messages = listOf(ModelMessage("user", "Synthetic writing review")),
            tier = ModelTier.MINI,
            maxOutputTokens = 2048,
            deadlineUtc = Instant.now().plusSeconds(15),
            responseSchema = WritingReviewSchema.build(draft, "synthetic-candidate", "a".repeat(64)),
            schemaName = "writing_task_review",
            strict = true,
            taskName = "LANGUAGE_LEARNING_WRITING_TASK_VERIFICATION",
        )
        HttpModelExecution(url, "synthetic-local-model-key").use { client ->
            // 정상 응답의 파싱, 후보 연결, 채택을 순서대로 검증한다. HTTP 성공만으로는 충분하지 않다.
            val result = runBlocking { client.execute(command) }
            val review = WritingReviewParser.parse(result.output.jsonObject)
            assertEquals(
                null,
                WritingReviewBinding.failure(
                    review, draft, "synthetic-candidate", "a".repeat(64),
                ),
            )
            assertEquals("ACCEPT", WritingReviewAcceptance.decide(review, 5, WritingType.FREE).action)

            // 같은 스키마로 모순된 판정을 받아 교차 필드 검증이 계속 적용되는지 확인한다.
            val contradiction = runBlocking {
                client.execute(
                    command.copy(
                        messages = listOf(ModelMessage("user", "Synthetic writing contradiction")),
                        deadlineUtc = Instant.now().plusSeconds(15),
                    ),
                )
            }
            assertEquals(
                "CRITERION_ISSUE_MISMATCH",
                assertFailsWith<WritingReviewProtocolException> {
                    WritingReviewParser.parse(contradiction.output.jsonObject)
                }.code,
            )
        }
    }

    /** 고정 입력을 범용 실행 경로에 보내 성공, 공급자 거절, 스키마 실패, 기한 만료 및 인증 실패의 표준 오류를 확인한다. */
    @Test
    fun `LL adapter가 실제 Python 실행 HTTP와 테스트 Provider를 통과한다`() {
        val url = requireNotNull(System.getenv("LL_TEST_AI_URL"))
        val command = ModelExecutionCommand(
            traceId = "synthetic-integration-1",
            instructions = "Synthetic instruction",
            messages = listOf(ModelMessage("user", "Synthetic input")),
            tier = ModelTier.MINI,
            maxOutputTokens = 2048,
            deadlineUtc = Instant.now().plusSeconds(15),
            taskName = "LANGUAGE_LEARNING_WRITING_TASK_VERIFICATION",
        )
        HttpModelExecution(url, "synthetic-local-model-key").use { client ->
            val response = runBlocking { client.execute(command) }
            assertEquals("synthetic", response.output.jsonObject.getValue("result").jsonPrimitive.content)
            assertEquals("test-provider", response.provider)
            val refusal = assertFailsWith<ModelExecutionFailure> {
                runBlocking {
                    client.execute(
                        command.copy(
                            messages = listOf(ModelMessage("user", "Synthetic refusal")),
                            deadlineUtc = Instant.now().plusSeconds(15),
                        ),
                    )
                }
            }
            assertEquals("REFUSAL", refusal.code)
            assertEquals(502, refusal.status)

            // 공급자가 요청을 거절한 경우와 출력 계약 검증에 실패한 경우를 분리한다.
            val schemaFailure = assertFailsWith<ModelExecutionFailure> {
                runBlocking {
                    client.execute(
                        command.copy(
                            messages = listOf(ModelMessage("user", "Synthetic schema")),
                            deadlineUtc = Instant.now().plusSeconds(15),
                        ),
                    )
                }
            }
            assertEquals("EXECUTION_SCHEMA_INVALID", schemaFailure.code)
            assertEquals(422, schemaFailure.status)

            // 기한은 이 요청만 짧게 적용해 다른 오류가 시간 초과로 가려지지 않게 한다.
            val timeout = assertFailsWith<ModelExecutionFailure> {
                runBlocking {
                    client.execute(
                        command.copy(
                            messages = listOf(ModelMessage("user", "Synthetic timeout")),
                            deadlineUtc = Instant.now().plusMillis(500),
                        ),
                    )
                }
            }
            // Provider와 HTTP client는 동일한 남은 deadline을 받으므로 어느 쪽이 먼저 만료될 수 있다.
            assertTrue(timeout.code in setOf("MODEL_DEADLINE_EXCEEDED", "PROVIDER_TIMEOUT"))
            assertEquals(504, timeout.status)
        }

        // 같은 명령을 새 기한과 잘못된 키로 보내 인증 단계에서 거절되는지 확인한다.
        HttpModelExecution(url, "invalid-test-key").use { client ->
            val failure = assertFailsWith<ModelExecutionFailure> {
                runBlocking { client.execute(command.copy(deadlineUtc = Instant.now().plusSeconds(15))) }
            }
            assertEquals(401, failure.status)
            assertEquals("MODEL_EXECUTION_UNAUTHORIZED", failure.code)
        }
    }
}
