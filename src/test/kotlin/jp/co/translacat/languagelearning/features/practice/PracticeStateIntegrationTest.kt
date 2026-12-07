package jp.co.translacat.languagelearning.features.practice

import jp.co.translacat.languagelearning.features.practice.application.*
import jp.co.translacat.languagelearning.features.practice.domain.*
import jp.co.translacat.languagelearning.features.practice.infrastructure.ExposedPracticeUnitOfWork
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionResult
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import java.time.*
import kotlin.test.*

class PracticeStateIntegrationTest {
    private val clock = Clock.fixed(Instant.parse("2026-09-26T04:00:00Z"), ZoneOffset.UTC)

    /** 두 읽기 묶음을 실제 DB로 게시하고 동시 중복 제출 중 한 건과 공식 학습 성장만 반영되는지 확인한다. */
    @Test
    fun `지문 공개 답변과 Growth 완료는 실제 DB에서 단 한 번 반영된다`() = LocalScratchMysql.use { db ->
        DatabaseFactory(db.settings()).use { factory ->
            runBlocking {
                // 준비: 실제 테이블에 작업을 만들고 두 지문 묶음을 게시한다.
                val work = work(factory)
                val state = PracticeGenerationState(work)
                val set = seed(work, 101)
                assertTrue(state.publish(assertNotNull(state.claim(101, set.id)), bundle(1)))
                assertTrue(state.publish(assertNotNull(state.claim(101, set.id)), bundle(4)))
                val questions = work.read { records.questions(set.id) }
                val answers = PracticeAnswerService(work)

                // 실행: 동일한 정답 동시 제출은 한 건만 성공한다.
                val duplicate = listOf(
                    async { runCatching { answers.submit(101, questions[0].id, listOf("A")) } },
                    async { runCatching { answers.submit(101, questions[0].id, listOf("A")) } },
                ).awaitAll()
                questions.drop(1).forEach { answers.submit(101, it.id, listOf("A")) }

                // 검증: 첫 시도와 Activity·완료점수가 같은 트랜잭션으로 저장된다.
                assertEquals(1, duplicate.count { it.isSuccess })
                assertEquals(
                    "LANGUAGE_LEARNING_ANSWER_NOT_ALLOWED",
                    (duplicate.single { it.isFailure }.exceptionOrNull() as PracticeFailure).code,
                )
                work.read {
                    assertEquals(5, records.attempts(set.id).size)
                    assertEquals(100.0, records.find(101, set.id)?.officialScore)
                    assertEquals(PracticeStatus.COMPLETED, records.find(101, set.id)?.status)
                    assertEquals(100.0, growth.activity(101, "READING", "ll-practice-${set.id}")?.overallScore)
                    assertTrue(records.metrics(set.id).all { it.score == 100.0 })
                }
                assertFailsWith<PracticeFailure> { answers.submit(202, questions[0].id, listOf("A")) }
            }
        }
    }

    /** 만료 전 획득한 작업을 새 pool로 회수한다. 이전 결과를 거절하고 새 시도가 실패해도 이미 제출한 답변을 보존하는지 확인한다. */
    @Test
    fun `독해 보조 사용은 첫 제출 전 한 번만 반영되고 번역 조회는 재생성하지 않는다`() = LocalScratchMysql.use { db ->
        DatabaseFactory(db.settings()).use { factory ->
            runBlocking {
                // 준비: 일본어 풀이를 저장하고 설명 언어 번역 호출을 합성 응답으로 기록한다.
                val work = work(factory)
                val state = PracticeGenerationState(work)
                val set = seed(work, 102, "ja")
                assertTrue(state.publish(assertNotNull(state.claim(102, set.id)), bundle(1)))
                assertTrue(state.publish(assertNotNull(state.claim(102, set.id)), bundle(4)))
                val questions = work.read { records.questions(set.id) }
                val first = questions.first().id
                val second = questions[1].id
                var translated = 0
                val support = ReadingStudySupport(work, null, ModelExecutionPort {
                    translated++
                    ModelExecutionResult(Json.parseToJsonElement("""{"paragraphs":["합성 문단"]}"""), 0, 0, "mock", "mock")
                })

                // 실행: 첫 제출 전 도움 사용을 반복하고 제출 뒤에만 같은 문단 번역을 다시 조회한다.
                assertFailsWith<PracticeFailure> { support.get(999, set.id, first) }
                assertFailsWith<PracticeFailure> { support.prepareTranslation(102, set.id, first) }
                assertEquals("true", support.markFurigana(102, set.id, first).getValue("furiganaUsed").jsonPrimitive.content)
                support.markFurigana(102, set.id, first)
                val answers = PracticeAnswerService(work)
                questions.forEach { answers.submit(102, it.id, listOf("A")) }
                assertEquals("false", support.markFurigana(102, set.id, second).getValue("furiganaUsed").jsonPrimitive.content)
                val review = support.prepareTranslation(102, set.id, first)

                // 검증: 5문항 중 한 문항의 5%만 감점되고, 정오답·저장된 결과는 그대로 유지된다.
                assertEquals(review["paragraphs"], support.get(102, set.id, first)["paragraphs"])
                assertEquals(review["paragraphs"], support.prepareTranslation(102, set.id, second)["paragraphs"])
                assertEquals(1, translated)
                work.read {
                    assertEquals(99.0, records.find(102, set.id)?.officialScore)
                    assertEquals(5, records.attempts(set.id).count { it.official && it.correct })
                }
            }
        }
    }

    @Test
    fun `재기동 lease 회수는 늦은 결과를 거부하고 실패해도 기존 답변을 보존한다`() = LocalScratchMysql.use { db ->
        var setId = 0L
        var old: PracticeGenerationClaim? = null
        DatabaseFactory(db.settings()).use { factory ->
            runBlocking {
                // 첫 pool에서 첫 지문과 답변을 먼저 저장한 뒤 두 번째 지문의 진행 lease를 남긴다.
                val work = work(factory)
                val state = PracticeGenerationState(work)
                setId = seed(work, 303).id
                assertTrue(state.publish(assertNotNull(state.claim(303, setId)), bundle(1)))
                val question = work.read { records.questions(setId).first() }
                PracticeAnswerService(work).submit(303, question.id, listOf("B"))
                old = assertNotNull(state.claim(303, setId))
            }
        }
        DatabaseFactory(db.settings()).use { factory ->
            runBlocking {
                // 실행: 새 pool과 만료된 시각으로 진행 중 지문의 작업 소유권을 회수한다.
                val work = work(factory, Clock.offset(clock, Duration.ofMinutes(31)))
                val state = PracticeGenerationState(work)
                val current = assertNotNull(state.claim(303, setId))
                val late = state.publish(assertNotNull(old), bundle(4))
                state.fail(current, "AI_SCHEMA_INVALID", false)

                // 검증
                assertFalse(late)
                work.read {
                    assertEquals(PracticeGenerationStatus.PARTIAL, records.find(303, setId)?.generationStatus)
                    assertEquals(3, records.questions(setId).size)
                    assertEquals(listOf("B"), records.attempts(setId).single().answer)
                }
                assertEquals(PracticeGenerationStatus.PENDING, state.retry(303, setId).generationStatus)
            }
        }
    }

    /** 세 번째 문항의 정답을 잘못 구성해 게시를 실패시킨 뒤 DB에 앞 문항이 남지 않고 동일 lease로 유효한 묶음을 게시할 수 있는지 확인한다. */
    @Test
    fun `잘못된 묶음은 부분 문항을 남기지 않고 rollback된다`() = LocalScratchMysql.use { db ->
        DatabaseFactory(db.settings()).use { factory ->
            runBlocking {
                // 마지막 문항만 깨뜨려 앞선 정상 문항이 일부 저장되는 경우를 재현한다.
                val work = work(factory)
                val state = PracticeGenerationState(work)
                val set = seed(work, 404)
                val claim = assertNotNull(state.claim(404, set.id))
                val valid = bundle(1)
                val broken = valid.copy(
                    questions = valid.questions.mapIndexed { index, question ->
                        if (index == 2) question.copy(correctAnswer = listOf("Z")) else question
                    },
                )

                // 실패 직후 빈 상태를 조회한 다음 같은 lease로 원래 묶음을 게시한다.
                assertFailsWith<PracticeFailure> { state.publish(claim, broken) }
                assertTrue(work.read { records.questions(set.id).isEmpty() })
                assertTrue(state.publish(claim, valid))
                assertEquals(3, work.read { records.questions(set.id).size })
            }
        }
    }

    /** 실제 게시·재시도가 읽는 요청 형식으로 기존 읽기 세트를 준비한다. */
    private suspend fun seed(work: PracticeUnitOfWork, userId: Long, language: String = "en") = work.write(userId) {
        val date = LocalDate.parse("2026-09-26")
        val request = ReadingRequest(
            requestId = "reading-state-$userId",
            mode = "COMPREHENSION",
            originLanguage = "ko",
            learningLanguage = language,
            complexityBand = 3,
            selectedKeywords = emptyList(),
            weakSignals = emptyList(),
            recentMistakes = emptyList(),
            generationDate = date.toString(),
        )

        // 실제 요청 형식으로 직렬화한 값을 세트에 저장해야 재시도가 같은 생성 조건을 복원할 수 있다.
        records.save(
            PracticeSet(
                0, userId, date, PracticeDomain.READING,
                request.mode, request.complexityBand, 5, Json.encodeToString(ReadingRequest.serializer(), request),
                startedAt = nowUtc,
            ),
        )
    }

    private fun work(factory: DatabaseFactory, at: Clock = clock) =
        ExposedPracticeUnitOfWork(JdbcTransactionRunner(factory.database, 4), at)

    // 첫 순서 1이면 p1 세 문항, 나머지는 p2 두 문항을 반환한다. 실제 커리큘럼의 슬롯 순서와 난이도를 유지한다.
    private fun bundle(first: Int): ReadingGeneratedBundle {
        val slots =
            PracticePolicy.slots("COMPREHENSION", 3).filter { it.globalOrder in (if (first == 1) 1..3 else 4..5) }

        // 게시할 구간의 슬롯을 고른 후 각 슬롯의 난이도와 skill을 생성 결과에 복사한다.
        return ReadingGeneratedBundle(
            "reading-vocabulary-generation",
            slots.map { slot ->
                PracticeQuestionContent(
                    slot.globalOrder, PracticeQuestionType.SINGLE_CHOICE, slot.difficulty,
                    slot.complexityBand, if (first == 1) "p1" else "p2", "Synthetic passage.",
                    "Synthetic question ${slot.globalOrder}",
                    listOf("A", "B", "C", "D").map { PracticeOption(it, "Option $it") }, listOf("A"), slot.skillTag,
                    explanationOrigin = "합성 해설", explanationLearning = "Synthetic explanation",
                )
            },
        )
    }
}
