package jp.co.translacat.languagelearning.features.listening.infrastructure.persistence

import jp.co.translacat.languagelearning.features.listening.application.ListeningTransaction
import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ListeningStateIntegrationTestPeriod {
    private val localDay = LocalDate.parse("2026-12-21")
    private val previousUtcEvening = "2026-12-20T15:00"
    private val task = ListeningTaskType.DICTATION

    /** 실제 저장소에서 학습일과 평가일 범위, 사용자·언어 격리 및 원래 세션 순서를 대조한다. */
    @Test
    fun `period queries preserve owner language legacy records and session ordering`() = LocalScratchMysql.use { db ->
        DatabaseFactory(db.settings()).use { factory ->
            runBlocking {
                val work = ExposedListeningUnitOfWork(JdbcTransactionRunner(factory.database, 4))

                // 학습일이 멀리 떨어진 옛 세트와 전일 UTC 평가, 신규 배열에만 있는 평가를 함께 저장한다.
                work.write(801) {
                    seed(100, 801, "ja", localDay.minusDays(40), previousUtcEvening, legacy = true)
                    seed(200, 801, "ja", localDay, previousUtcEvening, legacy = false)
                    seed(300, 801, "en", localDay, previousUtcEvening, legacy = true)
                    seed(400, 801, "ja", localDay.minusDays(20), "2026-11-01T10:00", legacy = true)
                    seed(450, 801, "JA", localDay.minusDays(2), previousUtcEvening, legacy = true)
                }
                work.write(802) { seed(500, 802, "ja", localDay, previousUtcEvening, legacy = true) }

                // 정상 저장된 원본만 대상으로 삼아 SQL 문맥의 JSON 처리 오류를 분리한다.
                db.connect().use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery(
                            "SELECT COUNT(*), SUM(JSON_VALID(state_json)) FROM language_learning_listening_session",
                        ).use { rows ->
                            assertTrue(rows.next())
                            assertEquals(6, rows.getInt(1))
                            assertEquals(6, rows.getInt(2))
                        }
                    }
                }

                // 이력은 모든 언어의 학습일을 쓰고, 평가는 사용자·언어와 실제 기록의 UTC 날짜 범위를 쓴다.
                assertEquals(listOf(300L, 200L), work.read { reportSets(801, localDay, localDay) }.map { it.id })
                assertEquals(listOf(301L, 201L), work.read { reportSessions(801, localDay, localDay) }.map { it.id })
                assertEquals(listOf(201L, 101L), work.read {
                    evaluationCandidates(801, "ja", localDay, localDay)
                }.map { it.id })
                assertEquals(listOf(301L), work.read {
                    evaluationCandidates(801, "en", localDay, localDay)
                }.map { it.id })
                assertEquals(listOf(501L), work.read {
                    evaluationCandidates(802, "ja", localDay, localDay)
                }.map { it.id })
                assertTrue(work.read { evaluationCandidates(801, null, localDay, localDay) }.isEmpty())
                assertTrue(work.read { evaluationCandidates(801, "ja", localDay, localDay.minusDays(1)) }.isEmpty())
            }
        }
    }

    /** 단일 평가 또는 기록 배열 중 한 경로에만 시각을 둬 SQL 전처리가 모두 찾는지 검사한다. */
    private fun ListeningTransaction.seed(
        id: Long, userId: Long, language: String, date: LocalDate, time: String, legacy: Boolean,
    ) {
        insertSet(ListeningSetState(id, userId, date.toString(), "ko", language, "DICTATION", "MY_LEVEL", 1,
            JsonObject(emptyMap())))
        val result = ListeningTaskResult(task, "EVALUATED", true, score = 82, confidence = 0.75)
        val response = if (legacy) {
            ListeningResponseState(id + 4, task, "EVALUATED", evaluation = result, evaluatedAt = time)
        } else {
            ListeningResponseState(id + 4, task, "EVALUATED",
                evaluationRecords = listOf(ListeningEvaluationRecord(id + 5, time, result)))
        }
        val attempt = ListeningAttemptState(id + 2, id + 3, 1, 1, "OFFICIAL", time, listOf(response), "EVALUATED")
        insertSession(ListeningSessionState(id + 1, userId, id, "period-$id", listOf(task), time, time, time,
            status = "COMPLETED", attempts = listOf(attempt)))
    }
}
