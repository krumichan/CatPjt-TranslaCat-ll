package jp.co.translacat.languagelearning.features.settings.infrastructure.persistence

import jp.co.translacat.languagelearning.features.learner.domain.exception.LearnerUnavailableException
import jp.co.translacat.languagelearning.features.settings.application.GetOrCreateUserSettings
import jp.co.translacat.languagelearning.features.settings.application.SettingsTransaction
import jp.co.translacat.languagelearning.features.settings.domain.exception.SettingsPolicyNotInitializedException
import jp.co.translacat.languagelearning.features.settings.domain.model.NewUserSettings
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.support.CurrentSchema
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.*
import java.sql.SQLException
import java.time.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** 일반 test에서는 제외한다. databaseIntegrationTest가 만든 loopback 임시 DB만 사용한다. */
class SettingsPersistenceIntegrationTest {
    private val clock = Clock.fixed(Instant.parse("2026-09-24T03:30:00.123456789Z"), ZoneOffset.UTC)
    private val expectedTime = LocalDateTime.of(2026, 9, 24, 3, 30, 0, 123456000)

    /** 첫 양수 사용자 요청의 DB 초기값·빈 예약·감사 주체와 마이크로초 정밀도, 실제 행 수 및 마이그레이션 상태를 확인한다. */
    @Test
    fun `처음 생성한 설정의 모든 컬럼과 감사 시각을 재조회할 수 있다`() = withDatabase { db, _, work ->
        runBlocking {
            val result = GetOrCreateUserSettings(work).execute(123)
            assertTrue(result.id > 0)
            assertEquals(123L, result.userId)
            assertEquals(5, result.dailySentenceCount)
            assertEquals(5, result.dailySpeakingGoalMinutes)
            assertEquals(5, result.dailyListeningGoalCount)
            assertEquals("Asia/Tokyo", result.timezone)
            assertEquals("marin", result.speakingVoiceId)
            assertEquals("NORMAL", result.speakingPlaybackSpeed)
            assertEquals("[\"DICTATION\"]", result.defaultListeningTaskTypesJson)
            assertNull(result.originLanguage)
            assertNull(result.learningLanguage)
            assertNull(result.pendingOriginLanguage)
            assertNull(result.pendingLearningLanguage)
            assertNull(result.pendingTimezone)
            assertNull(result.pendingDailySentenceCount)
            assertNull(result.pendingDailySpeakingGoalMinutes)
            assertNull(result.pendingDailyListeningGoalCount)
            assertNull(result.pendingEffectiveDate)
            assertFalse(result.configured)

            // 고정 시계의 나노초 입력을 사용해 DB와 일치하는 마이크로초 및 최초 감사 주체를 비교한다.
            assertEquals(expectedTime, result.createdAt)
            assertEquals(expectedTime, result.updatedAt)
            assertEquals("123", result.createdBy)
            assertEquals("123", result.updatedBy)
        }

        // 반환값을 확인한 뒤 별도 SQL에서 learner와 설정 행, 스키마 상태를 읽어 저장을 확인한다.
        assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
        assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
        assertEquals(
            CurrentSchema.TABLE_COUNT,
            scalar(db, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()"),
        )
        assertEquals(
            CurrentSchema.MIGRATION_COUNT.toLong(),
            scalar(db, "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1"),
        )
    }

    /** 이미 저장된 설정을 더 늦은 시각에 재조회해 사용자 설정과 learner 버전·감사 시각이 보존되는지 확인한다. */
    @Test
    fun `재조회는 개인 설정과 learner의 identityVersion 및 시각을 덮어쓰지 않는다`() = withDatabase { db, factory, work ->
        runBlocking {
            val first = GetOrCreateUserSettings(work).execute(123)
            execute(db, "UPDATE language_learning_learner SET identity_version=17 WHERE user_id=123")

            // identity_version만 먼저 수정하고 후속 요청 시계를 옮겨 재초기화 여부를 드러낸다.
            val later = ExposedSettingsUnitOfWork(
                JdbcTransactionRunner(factory.database, 4),
                Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC),
            )
            val second = GetOrCreateUserSettings(later).execute(123)
            assertEquals(first, second)
            val learner = later.execute { learners.ensureAndLock(123, nowUtc) }
            assertEquals(17L, learner.identityVersion)
            assertEquals(expectedTime, learner.createdAt)
            assertEquals(expectedTime, learner.updatedAt)
        }
        assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
    }

    /** 원시 설정 조회는 저장된 현행 값·지난 예약·감사 정보를 범위 보정이나 승격 없이 그대로 읽는지 확인한다. */
    @Test
    fun `저장된 사용자 값과 pending은 초기화 조회에서 변경하지 않는다`() = withDatabase { db, _, work ->
        runBlocking {
            GetOrCreateUserSettings(work).execute(123)
            execute(
                db,
                """
                UPDATE language_learning_user_setting SET
                    origin_language='ko', learning_language='ja', feedback_language='en', timezone='Europe/Paris',
                    daily_sentence_count=40, daily_speaking_goal_minutes=30, daily_listening_goal_count=35,
                    default_listening_task_types='["SUMMARY"]', speaking_voice_id='cedar', speaking_playback_speed='SLOW',
                    pending_origin_language='ja', pending_learning_language='en', pending_feedback_language='fr', pending_timezone='UTC',
                    pending_daily_sentence_count=45, pending_daily_speaking_goal_minutes=40,
                    pending_daily_listening_goal_count=50, pending_effective_date='2000-01-01',
                    updated_by='LOCAL_ADMIN', updated_at='2026-09-25 01:02:03.123456'
                WHERE user_id=123
            """.trimIndent(),
            )

            // 이미 지난 예약과 정책 범위를 벗어난 목표까지 넣었으므로 일반 GET이 대신 호출되면 값이 달라진다.
            val value = GetOrCreateUserSettings(work).execute(123)
            assertTrue(value.configured)
            assertEquals("ko", value.originLanguage)
            assertEquals("ja", value.learningLanguage)
            assertEquals("en", value.feedbackLanguage)
            assertEquals("Europe/Paris", value.timezone)
            assertEquals(40, value.dailySentenceCount)
            assertEquals(30, value.dailySpeakingGoalMinutes)
            assertEquals(35, value.dailyListeningGoalCount)
            assertEquals("[\"SUMMARY\"]", value.defaultListeningTaskTypesJson)
            assertEquals("cedar", value.speakingVoiceId)
            assertEquals("SLOW", value.speakingPlaybackSpeed)

            // 활성 설정을 확인한 뒤 예약, 감사 필드와 반복 조회의 동등성을 비교한다.
            assertEquals("ja", value.pendingOriginLanguage)
            assertEquals("en", value.pendingLearningLanguage)
            assertEquals("fr", value.pendingFeedbackLanguage)
            assertEquals("UTC", value.pendingTimezone)
            assertEquals(45, value.pendingDailySentenceCount)
            assertEquals(40, value.pendingDailySpeakingGoalMinutes)
            assertEquals(50, value.pendingDailyListeningGoalCount)
            assertEquals(LocalDate.of(2000, 1, 1), value.pendingEffectiveDate)
            assertEquals("LOCAL_ADMIN", value.updatedBy)
            assertEquals(LocalDateTime.parse("2026-09-25T01:02:03.123456"), value.updatedAt)
            assertEquals(value, GetOrCreateUserSettings(work).execute(123))
        }
    }

    /** 쓰기·말하기·듣기 기본값을 변경하면 최초 생성에만 새 정책이 쓰이는지 이전 사용자와 새 사용자 사이에서 확인한다. */
    @Test
    fun `관리자 기본값 변경은 새로운 사용자에게만 적용한다`() = withDatabase { db, _, work ->
        runBlocking {
            val service = GetOrCreateUserSettings(work)
            val before = service.execute(1)
            execute(
                db,
                "UPDATE language_learning_admin_setting SET default_daily_sentence_count=7, default_daily_speaking_goal_minutes=8 WHERE id='DEFAULT'",
            )
            execute(db, "UPDATE language_learning_listening_policy_setting SET default_item_count=9 WHERE id='DEFAULT'")

            // 같은 저장소를 쓰는 두 요청을 변경 전 생성 사용자와 변경 후 최초 사용자로 나눠 비교한다.
            assertEquals(before, service.execute(1))
            val after = service.execute(2)
            assertEquals(7, after.dailySentenceCount)
            assertEquals(8, after.dailySpeakingGoalMinutes)
            assertEquals(9, after.dailyListeningGoalCount)
        }
    }

    /** 기본 관리자 정책 삭제 후 기존 설정은 읽히고 처음 요청의 생성 시도만 롤백되는지 확인한다. */
    @Test
    fun `관리자 정책이 없으면 새 learner까지 rollback하고 기존 설정은 유지한다`() = withDatabase { db, _, work ->
        runBlocking {
            val service = GetOrCreateUserSettings(work)
            val first = service.execute(1)
            execute(db, "DELETE FROM language_learning_admin_setting WHERE id='DEFAULT'")

            // 기존 설정은 정책을 다시 요구하지 않는다. 이어 새 ID에서만 초기 정책 조회가 실패해야 한다.
            assertEquals(first, service.execute(1))
            assertFailsWith<SettingsPolicyNotInitializedException> { service.execute(2) }
        }

        // 신규 learner와 설정이 동시에 비어 있고 정책을 임의 값으로 다시 만들지 않았는지 확인한다.
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner WHERE user_id=2"))
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting WHERE user_id=2"))
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_admin_setting"))
    }

    @Test
    fun `Listening 정책이 없어도 임의 기본값을 만들지 않고 rollback한다`() = withDatabase { db, _, work ->
        execute(db, "DELETE FROM language_learning_listening_policy_setting WHERE id='DEFAULT'")
        runBlocking {
            assertFailsWith<SettingsPolicyNotInitializedException> { GetOrCreateUserSettings(work).execute(123) }
        }
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
    }

    @Test
    fun `잘못된 정책을 읽으면 부분 learner와 설정을 남기지 않는다`() = withDatabase { db, _, work ->
        execute(db, "UPDATE language_learning_admin_setting SET default_daily_sentence_count=99 WHERE id='DEFAULT'")
        runBlocking {
            assertFailsWith<IllegalArgumentException> { GetOrCreateUserSettings(work).execute(123) }
        }
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
        assertEquals(99L, scalar(db, "SELECT default_daily_sentence_count FROM language_learning_admin_setting"))
    }

    /** 정지·삭제 예정·삭제·미인식 상태에서 최초 설정 요청이 거절되고 기존 learner가 유지되는지 확인한다. */
    @Test
    fun `비활성 또는 알 수 없는 learner를 재활성화하지 않는다`() = withDatabase { db, _, work ->
        runBlocking {
            for ((index, status) in listOf("SUSPENDED", "DELETION_PENDING", "DELETED", "UNKNOWN").withIndex()) {
                val id = index + 1L
                // 상태값은 이 테스트 내부의 고정 목록이다.
                execute(
                    db,
                    """
                    INSERT INTO language_learning_learner (user_id, status, identity_version, created_at, updated_at)
                    VALUES ($id, '$status', 23, '2020-01-01', '2020-01-01')
                """.trimIndent(),
                )

                // 비활성 상태가 처음 설정 요청으로 바뀌면 안 되므로 저장 후 상태와 버전을 다시 읽는다.
                assertFailsWith<LearnerUnavailableException> { GetOrCreateUserSettings(work).execute(id) }
                assertEquals(
                    23L, scalar(db, "SELECT identity_version FROM language_learning_learner WHERE user_id=$id"),
                )
                assertEquals(status, stringScalar(db, "SELECT status FROM language_learning_learner WHERE user_id=$id"))
            }
        }
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
    }

    /** 같은 ID의 최초 요청을 두 독립 풀로 동시에 보내 동일 응답과 실제 한 행만 생성되는지 확인한다. */
    @Test
    fun `동일 사용자의 동시 최초 요청은 독립 pool 두 개에서도 한 행만 생성한다`() = withDatabase { db, _, work ->
        DatabaseFactory(db.settings()).use { otherFactory ->
            val other = ExposedSettingsUnitOfWork(JdbcTransactionRunner(otherFactory.database, 4), clock)
            val services = listOf(GetOrCreateUserSettings(work), GetOrCreateUserSettings(other))
            runBlocking {
                withTimeout(30_000) {
                    val start = CompletableDeferred<Unit>()
                    val calls = (0 until 32).map { index ->
                        async { start.await(); services[index % 2].execute(123) }
                    }

                    // 준비한 호출들을 한꺼번에 풀어 실제 최초 요청 경합을 만든 뒤 반환값의 ID와 전체 값을 비교한다.
                    start.complete(Unit)
                    val values = calls.awaitAll()
                    assertEquals(1, values.map { it.id }.distinct().size)
                    assertEquals(1, values.distinct().size)
                }
            }
        }
        assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
        assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
    }

    @Test
    fun `다른 사용자들의 동시 생성은 각각의 식별자와 설정으로 분리된다`() = withDatabase { db, _, work ->
        runBlocking {
            val service = GetOrCreateUserSettings(work)
            val results = withTimeout(30_000) { (1L..16L).map { id -> async { service.execute(id) } }.awaitAll() }
            assertEquals((1L..16L).toSet(), results.map { it.userId }.toSet())
            assertEquals(16, results.map { it.id }.distinct().size)
        }
        assertEquals(16L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
    }

    /** 다른 사용자 둘이 비어 있는 인덱스 구간에서 동시에 INSERT해도 첫 시도에서 각자의 설정을 하나씩 만드는지 확인한다. */
    @Test
    fun newOwnersCreateWithoutMissingRowGapDeadlock() = withDatabase { db, factory, _ ->
        // 준비: 서로 다른 owner의 빈 설정 조회가 모두 끝난 뒤 동시에 INSERT한다.
        // 테스트에서는 첫 시도만 관측하여 교착이 재시도로 우연히 숨겨지지 않게 한다.
        val work = ExposedSettingsUnitOfWork(
            JdbcTransactionRunner(factory.database, 2, maximumLockAttempts = 1), clock,
        )
        val missingRowsObserved = CountDownLatch(2)

        // 실행: 실제 MySQL의 동일한 비어 있는 unique-index 구간을 두 owner가 사용한다.
        val results = runBlocking {
            withTimeout(30_000) {
                listOf(101L, 102L).map { userId ->
                    async {
                        work.execute {
                            learners.ensureAndLock(userId, nowUtc).requireActive()
                            assertNull(userSettings.findForUser(userId))
                            missingRowsObserved.countDown()
                            check(missingRowsObserved.await(10, TimeUnit.SECONDS))
                            userSettings.create(NewUserSettings.fromPolicy(userId, policies.loadInitialPolicy(), nowUtc))
                        }
                    }
                }.awaitAll()
            }
        }

        // 검증: owner·생성 ID를 섞지 않고 두 행을 각각 한 번 저장한다.
        assertEquals(setOf(101L, 102L), results.map { it.userId }.toSet())
        assertEquals(2, results.map { it.id }.toSet().size)
        assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
    }

    /** 같은 사용자의 두 읽기·증가·저장이 행 잠금으로 직렬화되고 최종 증가분과 사용자 소유권이 보존되는지 확인한다. */
    @Test
    fun sameOwnerUpdatesRemainSerializedWithoutLostChanges() = withDatabase { db, _, work ->
        // 준비: 같은 owner의 기존 설정을 두 요청이 갱신한다.
        runBlocking { GetOrCreateUserSettings(work).execute(123) }
        val start = CompletableDeferred<Unit>()

        // 실행: learner 행 잠금을 유지한 상태에서 최신 값을 읽고 변경한다.
        val results = runBlocking {
            val calls = (1..2).map {
                async {
                    start.await()
                    work.execute {
                        learners.ensureAndLock(123, nowUtc).requireActive()
                        val current = checkNotNull(userSettings.findForUser(123))
                        userSettings.save(current.copy(dailySentenceCount = current.dailySentenceCount + 1))
                    }
                }
            }
            start.complete(Unit)
            withTimeout(30_000) { calls.awaitAll() }
        }

        // 검증: 두 변경 모두 반영되며 같은 설정 ID/owner가 보존된다.
        assertEquals(setOf(6, 7), results.map { it.dailySentenceCount }.toSet())
        assertEquals(1, results.map { it.id }.toSet().size)
        assertTrue(results.all { it.userId == 123L })
        assertEquals(7L, scalar(db, "SELECT daily_sentence_count FROM language_learning_user_setting WHERE user_id=123"))
    }

    /** 같은 쓰기 트랜잭션에서 learner와 설정의 INSERT 직후 실패해도 둘 다 되돌아가고 재요청이 성공하는지 확인한다. */
    @Test
    fun `설정 INSERT 뒤 실패해도 learner와 설정을 함께 rollback한다`() = withDatabase { db, _, work ->
        runBlocking {
            assertFailsWith<IllegalStateException> {
                work.execute {
                    learners.ensureAndLock(123, nowUtc)
                    userSettings.create(NewUserSettings.fromPolicy(123, policies.loadInitialPolicy(), nowUtc))

                    // 두 INSERT가 실행된 이후에만 오류를 일으켜 부분 저장이 가능한 지점을 검증한다.
                    error("rollback 검증")
                }
            }

            // 실패 직후 두 테이블이 비었음을 확인한 뒤 같은 ID로 정상 재시도를 실행한다.
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
            assertNotNull(GetOrCreateUserSettings(work).execute(123))
        }
    }

    /** 두 Exposed DB를 순서대로 등록한 후 같은 ID가 명시적으로 연결한 DB의 정책만 읽고 각 카탈로그에 하나씩 저장되는지 확인한다. */
    @Test
    fun `다른 DB가 나중에 등록되어도 지정한 DB만 사용한다`() = withDatabase { first, _, firstWork ->
        LocalScratchMysql.use { second ->
            DatabaseFactory(second.settings()).use { secondFactory ->
                execute(
                    second,
                    "UPDATE language_learning_admin_setting SET default_daily_sentence_count=9 WHERE id='DEFAULT'",
                )
                val secondWork = ExposedSettingsUnitOfWork(JdbcTransactionRunner(secondFactory.database, 4), clock)

                // 두 카탈로그를 다른 기본 목표로 맞춘 뒤 첫 실행기도 이후 등록된 두 번째 DB로 옮겨가지 않는지 확인한다.
                runBlocking {
                    assertEquals(5, GetOrCreateUserSettings(firstWork).execute(123).dailySentenceCount)
                    assertEquals(9, GetOrCreateUserSettings(secondWork).execute(123).dailySentenceCount)
                }
                assertEquals(1L, scalar(first, "SELECT COUNT(*) FROM language_learning_user_setting"))
                assertEquals(1L, scalar(second, "SELECT COUNT(*) FROM language_learning_user_setting"))
            }
        }
    }

    @Test
    fun `트랜잭션 종료 후 유출된 Repository 사용은 거부한다`() = withDatabase { _, _, work ->
        runBlocking {
            val escaped: SettingsTransaction = work.execute { this }
            assertFailsWith<IllegalStateException> { escaped.userSettings.findForUser(123) }
            assertFailsWith<IllegalStateException> { escaped.policies.loadInitialPolicy() }
            assertFailsWith<IllegalStateException> { escaped.learners.ensureAndLock(123, expectedTime) }
        }
    }

    /** 기존 쓰기 범위 안에서 별도의 쓰기 호출을 시작하면 중첩을 거부하고 바깥의 learner 추가도 되돌리는지 확인한다. */
    @Test
    fun `중첩 UnitOfWork를 거부하고 바깥 변경도 rollback한다`() = withDatabase { db, _, work ->
        runBlocking {
            assertFailsWith<IllegalStateException> {
                work.execute {
                    learners.ensureAndLock(123, nowUtc)
                    // 비-suspend 블록 안에서 runBlocking으로 우회해도 중첩 실행은 허용하지 않는다.
                    runBlocking { GetOrCreateUserSettings(work).execute(456) }
                }
            }
        }

        // 안쪽 요청만 실패하는 것이 아니라 앞서 실행한 바깥 INSERT도 되돌아가야 한다.
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
    }

    /** 분류 대상 잠금 예외를 첫 쓰기에 주입해 새 트랜잭션에서 재시도하고 최종 한 행만 커밋되는지 확인한다. */
    @Test
    fun `분류된 잠금 실패만 새 트랜잭션에서 제한적으로 재시도한다`() = withDatabase { db, factory, _ ->
        val work = ExposedSettingsUnitOfWork(JdbcTransactionRunner(factory.database, 4), clock)
        var attempts = 0
        runBlocking {
            work.execute {
                learners.ensureAndLock(123, nowUtc)
                attempts += 1
                // 실제 데드락 발생 시험이 아니라 retry 분류와 rollback 경계 시험이다.
                if (attempts == 1) throw SQLException("검증용 데드락", "40001", 1213)
            }
        }

        // 두 호출 시도와 하나의 learner 행을 비교해 첫 시도 저장값이 따로 남지 않았는지 확인한다.
        assertEquals(2, attempts)
        assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
    }

    /** 재시도 가능한 잠금 오류의 최대 시도 횟수와 통신 예외의 즉시 실패를 비교해 부분 행이 남지 않는지 확인한다. */
    @Test
    fun `잠금 재시도 상한은 세 번이고 통신 실패는 재시도하지 않는다`() = withDatabase { db, factory, _ ->
        val work = ExposedSettingsUnitOfWork(JdbcTransactionRunner(factory.database, 4), clock)
        runBlocking {
            // 재시도 대상 잠금 오류를 매번 발생시켜 최대 실행 횟수를 직접 센다.
            var lockAttempts = 0
            assertFailsWith<SQLException> {
                work.execute {
                    learners.ensureAndLock(123, nowUtc)
                    lockAttempts += 1
                    throw SQLException("검증용 잠금 실패", "HY000", 1205)
                }
            }
            assertEquals(3, lockAttempts)

            // 통신 오류는 잠금 오류와 달리 첫 시도에서 전파되어야 한다.
            var networkAttempts = 0
            assertFailsWith<SQLException> {
                work.execute {
                    learners.ensureAndLock(123, nowUtc)
                    networkAttempts += 1
                    throw SQLException("검증용 통신 실패", "08S01", 0)
                }
            }
            assertEquals(1, networkAttempts)
        }
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
    }

    /** 두 INSERT 성공 뒤 커밋 전 코루틴을 취소하면 호출이 취소되고 두 테이블이 계속 비는지 확인한다. */
    @Test
    fun `commit 전에 감지한 취소는 신규 데이터를 남기지 않는다`() = withDatabase { db, _, work ->
        runBlocking {
            val task = async(start = CoroutineStart.LAZY) {
                val job = checkNotNull(currentCoroutineContext()[Job])
                work.execute {
                    learners.ensureAndLock(123, nowUtc)
                    userSettings.create(NewUserSettings.fromPolicy(123, policies.loadInitialPolicy(), nowUtc))

                    // 실제 신규 행이 만들어진 뒤 취소를 보내 커밋 직전의 취소 확인을 통과해야만 검증이 성공하게 한다.
                    job.cancel()
                }
            }

            // 지연 코루틴을 시작하고 취소 완료를 기다린 뒤 아래에서 두 테이블을 확인한다.
            task.start()
            assertFailsWith<CancellationException> { task.await() }
        }
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
        assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
    }

    /** 다수 코루틴에서 동기 JDBC 블록을 요청할 때 풀의 실행 상한과 종료 뒤 카운터 회수가 유지되는지 확인한다. */
    @Test
    fun `동기 JDBC 블록의 최대 동시 실행 수를 제한한다`() = withDatabase { _, factory, _ ->
        val runner = JdbcTransactionRunner(factory.database, 2)
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)

        // 서로 겹치는 블록을 만들고 활성 수를 진입·종료에서 기록해 가장 높았던 동시 실행 수를 계산한다.
        runBlocking {
            withTimeout(30_000) {
                (1..16).map {
                    async {
                        runner.write {
                            val current = active.incrementAndGet()
                            peak.updateAndGet { previous -> maxOf(previous, current) }
                            try {
                                Thread.sleep(20)
                            } finally {
                                active.decrementAndGet()
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        // 모든 작업을 기다린 뒤 관측한 상한과 실제 종료 시 활성 수를 각각 비교한다.
        assertTrue(peak.get() in 1..2)
        assertEquals(0, active.get())
    }

    private fun withDatabase(action: (LocalScratchMysql, DatabaseFactory, ExposedSettingsUnitOfWork) -> Unit) {
        LocalScratchMysql.use { db ->
            DatabaseFactory(db.settings()).use { factory ->
                action(db, factory, ExposedSettingsUnitOfWork(JdbcTransactionRunner(factory.database, 4), clock))
            }
        }
    }

    private fun execute(db: LocalScratchMysql, sql: String) {
        db.connect().use { it.createStatement().use { statement -> statement.executeUpdate(sql) } }
    }

    private fun scalar(db: LocalScratchMysql, sql: String): Long = db.connect().use {
        it.createStatement()
            .use { statement -> statement.executeQuery(sql).use { row -> check(row.next()); row.getLong(1) } }
    }

    private fun stringScalar(db: LocalScratchMysql, sql: String): String = db.connect().use {
        it.createStatement()
            .use { statement -> statement.executeQuery(sql).use { row -> check(row.next()); row.getString(1) } }
    }
}
