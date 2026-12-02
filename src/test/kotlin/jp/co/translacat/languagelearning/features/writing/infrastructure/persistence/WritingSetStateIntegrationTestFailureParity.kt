package jp.co.translacat.languagelearning.features.writing.infrastructure.persistence

import jp.co.translacat.languagelearning.support.withWritingReviewFixtures
import jp.co.translacat.languagelearning.features.writing.application.*
import jp.co.translacat.languagelearning.features.writing.domain.model.*
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionResult
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.time.LocalDate
import kotlin.test.*

class WritingSetStateIntegrationTestFailureParity {
    /** 번역 난이도 보정이 빗나가도 네 번 이내에서 새 방향을 반영하고 검증된 문항만 게시한다. */
    @Test
    fun translationCanRecoverAfterTheFirstDirectionalAttemptMisses() = LocalScratchMysql.use { db ->
        // 준비: 기존 검증 계약에 맞는 번역 후보와 독립 검증 서식을 사용한다.
        val fixture = Json.parseToJsonElement(checkNotNull(
            javaClass.getResourceAsStream("/contracts/writing-failure-python-golden.json"),
        ).bufferedReader().use { it.readText() }).jsonObject
        val draft = fixture.getValue("draft").jsonObject
        val template = Json.parseToJsonElement(checkNotNull(
            javaClass.getResourceAsStream("/contracts/writing-acceptance-python-golden.json"),
        ).bufferedReader().use { it.readText() }).jsonObject.getValue("cases").jsonArray.first().jsonObject
            .getValue("review").jsonObject
        val texts = listOf(
            "약속 시간이 앞당겨지면 지하철을 타기 전에 친구에게 알려 주세요.",
            "기차가 오후에 도착하면 다음 날 아침으로 회의 시간을 바꿀게요.",
            "비가 올 경우 예약한 체험을 미루기 전에 강사에게 연락해 주세요.",
            "병원 접수가 일찍 끝난다면 약속을 다음 주로 옮기는 게 좋겠어요.",
            "수업이 끝나는 시간이 바뀌면 오늘 저녁까지 안내문을 수정해 주세요.",
            "새 일정을 정하기 전에 가족이 모두 참석할 수 있는 날을 확인할게요.",
            "미술관이 임시 휴관하면 예매한 관람 일정을 금요일로 변경해 주세요.",
            "출발 시간이 늦춰졌다면 택시를 부르기 전에 손님에게 먼저 알려 주세요.",
        )
        val today = LocalDate.parse("2026-09-26")
        DatabaseFactory(db.settings()).use { database ->
            val work = ExposedWritingSetUnitOfWork(JdbcTransactionRunner(database.database, 4))
            runBlocking {
                for (recovers in listOf(true, false)) {
                    val userId = if (recovers) 970L else 971L
                    val request = JsonObject(fixture.getValue("request").jsonObject +
                        ("requestId" to JsonPrimitive("translation-retarget-$userId")))
                    val state = WritingGenerationState(work)
                    val set = state.getOrCreate(NewWritingSet(
                        userId, today, WritingType.TRANSLATION, "translation-retarget-$userId", 1, request.toString(),
                    ))
                    val directions = mutableListOf<String?>()
                    val model = ModelExecutionPort { command ->
                        val prompt = command.messages.single().content
                        val output = if (command.schemaName == "writing_candidate_batch") {
                            val data = Json.parseToJsonElement(
                                prompt.substringAfter("<learning-data>\n").substringBefore("\n</learning-data>"),
                            ).jsonObject
                            val direction = (data["difficultyRecovery"] as? JsonObject)
                                ?.get("direction")?.jsonPrimitive?.contentOrNull
                            if (direction != null) assertContains(prompt, "Apply the server-selected difficulty recovery")
                            val candidates = texts.drop(directions.size * 2).take(2).map { text ->
                                JsonObject(draft + ("originText" to JsonPrimitive(text)))
                            }
                            directions += direction
                            buildJsonObject { put("items", JsonArray(candidates)) }
                        } else {
                            val data = Json.parseToJsonElement(
                                prompt.substringAfter("<writing-review-data>\n").substringBefore("\n</writing-review-data>"),
                            ).jsonObject
                            val band = when {
                                directions.size == 1 -> 2
                                directions.size == 3 && recovers -> 3
                                else -> 4
                            }
                            JsonObject(template + mapOf(
                                "candidateId" to data.getValue("candidateId"),
                                "contentHash" to data.getValue("contentHash"),
                                "observedWritingType" to JsonPrimitive("TRANSLATION"),
                                "estimatedBand" to JsonPrimitive(band),
                            ))
                        }
                        ModelExecutionResult(output, 0, 0, "synthetic", "translation-retarget")
                    }

                    // 실행: 합성 Provider만 교체하고 실제 worker·독립 판정·MySQL 게시를 거친다.
                    val result = WritingGenerationWorker(
                        state, work, WritingGenerationExecution(model), WritingReviewExecution(model.withWritingReviewFixtures()),
                    ).process(userId, set.id, request)

                    // 검증: 둘째 시도 뒤 방향을 바꾸며, 끝까지 틀린 난이도는 저장하지 않는다.
                    val expected = listOf(null, "INCREASE_PRODUCTION_DEMAND", "DECREASE_PRODUCTION_DEMAND")
                    assertEquals(if (recovers) expected else expected + "DECREASE_PRODUCTION_DEMAND", directions)
                    assertEquals(if (recovers) 3 else 4, result.generationCalls)
                    assertEquals(if (recovers) 1 else 0, work.read { items.count(userId, set.id) })
                    assertEquals(if (recovers) null else "WRITING_GENERATION_VALIDATION_EXHAUSTED", result.failureCode)
                }
            }
        }
    }

    @Test
    fun `원본 평가의 열한 실패는 두 번 시도와 실패 답변 보존 의미를 유지한다`() = LocalScratchMysql.use { db ->
        // 준비: 원본 Python 평가 함수를 직접 실행한 오류 골든과 실제 저장소를 연결한다.
        val fixture = Json.parseToJsonElement(
            checkNotNull(
                javaClass.getResource(
                    "/contracts/writing-evaluation-failure-python-golden.json",
                ),
            ).readText(),
        ).jsonObject
        DatabaseFactory(db.settings()).use { database ->
            val work = ExposedWritingSetUnitOfWork(JdbcTransactionRunner(database.database, 4))
            runBlocking {
                for ((index, entry) in fixture.getValue("cases").jsonArray.withIndex()) {
                    val case = entry.jsonObject
                    val name = case.getValue("name").jsonPrimitive.content
                    val code = case.getValue("code").jsonPrimitive.content
                    val userId = 910L + index
                    val today = LocalDate.parse("2026-09-26")
                    val generation = WritingGenerationState(work)
                    val set = generation.getOrCreate(
                        NewWritingSet(
                            userId, today, WritingType.FREE,
                            "evaluation-failure-$name", 1,
                            """{"originLanguage":"ko","learningLanguage":"en"}""",
                        ),
                    )
                    val claim = assertNotNull(generation.claimNext(userId, set.id))
                    assertTrue(
                        generation.publishItem(
                            userId, set.id, claim,
                            NewWritingItem(
                                1, WritingDifficulty.NORMAL, "합성 평가 실패 검사 문항입니다.", emptyList(),
                                listOf("MEANING"), "합성 검사",
                            ),
                            "synthetic",
                        ),
                    )
                    val item = work.read { items.list(userId, set.id).single() }
                    val answer = WritingAnswerState(work).submit(
                        userId, item.id, "Synthetic answer",
                        null, today, 7, true,
                    )
                    var calls = 0
                    val model = ModelExecutionPort {
                        calls++
                        if (code == "EVALUATION_SCHEMA_INVALID") {
                            ModelExecutionResult(
                                if (name == "non_object") JsonPrimitive("invalid")
                                else JsonObject(emptyMap()),
                                0, 0, "synthetic", "fixed",
                            )
                        } else throw ModelExecutionFailure(
                            code, case.getValue("httpStatus").jsonPrimitive.int,
                            false, failureKind = case["failureKind"]?.jsonPrimitive?.contentOrNull,
                            providerStatus = case["providerStatus"]?.jsonPrimitive?.intOrNull,
                        )
                    }

                    // 실행: 실제 평가 worker가 원본 상한 안에서 실패를 처리하고 상태를 저장한다.
                    val worker = WritingEvaluationWorker(
                        WritingEvaluationState(work),
                        WritingEvaluationExecution(model),
                    )
                    assertFalse(worker.process(userId, answer.id, "ko", "en", today), name)

                    // 검증: 실패를 성공으로 삼키지 않으며 답변·상태·재호출 방지가 유지된다.
                    assertEquals(case.getValue("calls").jsonPrimitive.int, calls, name)
                    val saved = assertNotNull(work.read { answers.findById(userId, answer.id) })
                    assertEquals("Synthetic answer", saved.text, name)
                    assertEquals(WritingEvaluationStatus.FAILED, saved.evaluationStatus, name)
                    assertFalse(worker.process(userId, answer.id, "ko", "en", today), name)
                    assertEquals(case.getValue("calls").jsonPrimitive.int, calls, name)
                }
            }
        }
    }

    @Test
    fun `원본 Python의 일곱 실패 흐름은 호출 수와 외부 오류를 보존한다`() = LocalScratchMysql.use { db ->
        // 준비: 보존된 원본을 직접 실행해 만든 입력·응답·호출 수와 실제 MySQL을 사용한다.
        val fixture = Json.parseToJsonElement(
            checkNotNull(
                javaClass.getResource(
                    "/contracts/writing-failure-python-golden.json",
                ),
            ).readText(),
        ).jsonObject
        val draft = fixture.getValue("draft").jsonObject
        val template = Json.parseToJsonElement(
            checkNotNull(
                javaClass.getResource(
                    "/contracts/writing-acceptance-python-golden.json",
                ),
            ).readText(),
        ).jsonObject
            .getValue("cases").jsonArray.first().jsonObject.getValue("review").jsonObject
        DatabaseFactory(db.settings()).use { database ->
            val work = ExposedWritingSetUnitOfWork(JdbcTransactionRunner(database.database, 4))
            runBlocking {
                for ((index, entry) in fixture.getValue("cases").jsonArray.withIndex()) {
                    val case = entry.jsonObject
                    val name = case.getValue("case").jsonPrimitive.content
                    val request = JsonObject(
                        fixture.getValue("request").jsonObject +
                            ("requestId" to JsonPrimitive("failure-parity-$name")),
                    )
                    val userId = 810L + index
                    val state = WritingGenerationState(work)
                    val set = state.getOrCreate(
                        NewWritingSet(
                            userId, LocalDate.parse("2026-09-11"),
                            WritingType.TRANSLATION, "failure-parity-$name", 1, request.toString(),
                        ),
                    )
                    val calls = mutableMapOf<String, Int>()
                    val model = ModelExecutionPort { command ->
                        val task = checkNotNull(command.taskName)
                        calls[task] = (calls[task] ?: 0) + 1
                        val generation = command.schemaName == "writing_candidate_batch"
                        val fail = if (generation) name.startsWith("generator_") &&
                            !(name == "generator_refusal_then_valid" && calls[task]!! > 1)
                        else name.startsWith("review_")
                        if (fail) throw when {
                            "configuration" in name -> ModelExecutionFailure("PROVIDER_CONFIGURATION_ERROR", 502, false)
                            "dependency" in name -> ModelExecutionFailure("PROVIDER_UNAVAILABLE", 503, true)
                            else -> ModelExecutionFailure("REFUSAL", 502, false)
                        }
                        val output = if (generation) buildJsonObject { put("items", JsonArray(listOf(draft))) }
                        else {
                            val payload = Json.parseToJsonElement(
                                command.messages.single().content
                                    .substringAfter("<writing-review-data>\n")
                                    .substringBefore("\n</writing-review-data>"),
                            )
                                .jsonObject
                            JsonObject(
                                template + mapOf(
                                    "candidateId" to payload.getValue("candidateId"),
                                    "contentHash" to payload.getValue("contentHash"),
                                    "observedWritingType" to JsonPrimitive("TRANSLATION"),
                                    "estimatedBand" to JsonPrimitive(3),
                                ),
                            )
                        }
                        ModelExecutionResult(output, 0, 0, "synthetic", "fixed-fixture")
                    }

                    // 실행: 모델 출력만 고정하고 실제 생성 worker·검증·상태 게시를 통과한다.
                    val result = WritingGenerationWorker(
                        state, work, WritingGenerationExecution(model),
                        WritingReviewExecution(model.withWritingReviewFixtures()),
                    ).process(userId, set.id, request)

                    // 검증: 생성 거부와 필수 검증 실패의 호출 수·HTTP 코드·기존 오류 코드를 대조한다.
                    val expectedCalls = case.getValue("calls").jsonObject.mapValues { it.value.jsonPrimitive.int }
                    assertEquals(expectedCalls, calls, name)
                    val outcome = case.getValue("outcome").jsonObject
                    if (outcome.getValue("status").jsonPrimitive.int == 200) {
                        assertEquals(null, result.failureCode, name)
                        assertEquals(1, work.read { items.count(userId, set.id) }, name)
                    } else {
                        val failure = writingPublicFailure(assertNotNull(result.failureCode), result.failureStage)
                        assertEquals(outcome.getValue("status").jsonPrimitive.int, failure.status, name)
                        assertEquals(
                            outcome.getValue("detail").jsonObject.getValue("code").jsonPrimitive.content,
                            failure.code, name,
                        )
                        assertEquals(0, work.read { items.count(userId, set.id) }, name)
                    }
                }
            }
        }
    }
}
