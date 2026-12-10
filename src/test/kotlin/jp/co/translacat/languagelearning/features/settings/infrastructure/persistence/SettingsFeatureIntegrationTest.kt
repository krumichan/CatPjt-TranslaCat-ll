package jp.co.translacat.languagelearning.features.settings.infrastructure.persistence

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.config.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import jp.co.translacat.languagelearning.bootstrap.configureInternalAuthentication
import jp.co.translacat.languagelearning.bootstrap.configureSerialization
import jp.co.translacat.languagelearning.bootstrap.configureStatusPages
import jp.co.translacat.languagelearning.features.learner.domain.exception.LearnerUnavailableException
import jp.co.translacat.languagelearning.features.settings.api.settingsRoutes
import jp.co.translacat.languagelearning.features.settings.application.*
import jp.co.translacat.languagelearning.features.settings.domain.model.AdminSettingsChange
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettingsChange
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.shared.security.InternalApiSettings
import jp.co.translacat.languagelearning.support.CurrentSchema
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.flywaydb.core.Flyway
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.*
import kotlin.test.*

/** 실제 loopback MySQL의 별도 임시 DB에서만 실행한다. 앱 DB를 입력받지 않는다. */
class SettingsFeatureIntegrationTest {
    private val now = Instant.parse("2026-09-24T03:30:00.123456Z")
    private fun operations(factory: DatabaseFactory, at: Instant = now): SettingsOperations {
        val runner = JdbcTransactionRunner(factory.database, 4);
        val clock = Clock.fixed(at, ZoneOffset.UTC)
        val work = ExposedSettingsUnitOfWork(runner, clock);
        val admin = ExposedAdminSettingsUnitOfWork(runner, clock)
        return DefaultSettingsOperations(
            GetUserSettings(work), UpdateUserSettings(work), GetAdminSettings(admin), UpdateAdminSettings(admin),
        )
    }

    /** 실제 저장소에서 최초 언어쌍은 즉시 적용되고 다음 PATCH의 언어·목표는 예약되며 적용일에 같은 행에서 승격되는지 확인한다. */
    @Test
    fun `빈 DB에서 최초 설정과 예약 및 다음날 승격이 실제 저장된다`() = db { db, factory ->
        runBlocking {
            val ops = operations(factory)
            assertFalse(ops.getUser(123).settings.configured)
            val first = ops.updateUser(
                123, UserSettingsChange(originLanguage = "ko", learningLanguage = "ja", dailySentenceCount = 7),
            ).settings
            assertEquals("ko", first.feedbackLanguage)
            assertTrue(first.configured); assertEquals(
            7, first.dailySentenceCount,
        ); assertNull(first.pendingEffectiveDate)

            // 활성 언어쌍을 만든 후 즉시 변경 가능한 음성과 날짜 예약을 한 번에 요청해 두 경계를 비교한다.
            val pending = ops.updateUser(
                123,
                UserSettingsChange(
                    learningLanguage = "en", feedbackLanguage = "fr", dailySentenceCount = 9,
                    speakingPlaybackSpeed = "slow",
                ),
            ).settings
            assertEquals("ja", pending.learningLanguage); assertEquals("en", pending.pendingLearningLanguage)
            assertEquals("ko", pending.feedbackLanguage)
            assertEquals("fr", pending.pendingFeedbackLanguage)
            assertEquals("SLOW", pending.speakingPlaybackSpeed); assertEquals(
            LocalDate.of(2026, 9, 25), pending.pendingEffectiveDate,
        )
            assertEquals(pending, ops.getUser(123).settings)

            // 같은 DB를 다음 도쿄 날짜의 시각으로 열어 예약이 새 행 생성 없이 적용됐는지 확인한다.
            val after = operations(factory, Instant.parse("2026-09-24T15:00:00Z")).getUser(123).settings
            assertEquals("fr", after.feedbackLanguage)
            assertNull(after.pendingFeedbackLanguage)
            assertEquals("en", after.learningLanguage); assertEquals(
            9, after.dailySentenceCount,
        ); assertNull(after.pendingEffectiveDate)
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
        }
    }

    /** 최초 요청에 학습 언어가 없으면 시작 시 생성한 learner와 사용자 설정 모두 롤백되는지 실제 DB에서 확인한다. */
    @Test
    fun `최초 잘못된 PATCH는 learner도 남기지 않는다`() = db { db, factory ->
        runBlocking {
            assertFailsWith<LearningBusinessException> {
                operations(factory).updateUser(
                    123, UserSettingsChange(originLanguage = "ko"),
                )
            }

            // 요청 오류가 반환된 뒤 두 테이블을 직접 읽어 한 쪽만 커밋되지 않았는지 확인한다.
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
        }
    }

    /** 과거 예약을 승격할 대상에서 잘못된 목표 PATCH를 실행하고 활성값과 기존 예약값·적용일이 유지되는지 확인한다. */
    @Test
    fun `잘못된 PATCH는 앞에서 수행한 승격과 감사 시각 변경을 롤백한다`() = db { db, factory ->
        runBlocking {
            val ops = operations(factory); ops.updateUser(
            123, UserSettingsChange(originLanguage = "ko", learningLanguage = "ja"),
        )

            // 이미 적용일을 지난 예약을 DB에 넣어 다음 PATCH가 검증보다 먼저 승격을 시도하도록 한다.
            sql(
                db,
                "UPDATE language_learning_user_setting SET pending_daily_sentence_count=8,pending_effective_date='2000-01-01' WHERE user_id=123",
            )
            assertFailsWith<LearningBusinessException> {
                ops.updateUser(
                    123, UserSettingsChange(dailySentenceCount = 999),
                )
            }

            // 같은 행에서 예약값·날짜와 활성 쓰기 목표를 비교해 선행 계산이 커밋되지 않았는지 본다.
            assertEquals(
                8L,
                scalar(db, "SELECT pending_daily_sentence_count FROM language_learning_user_setting WHERE user_id=123"),
            )
            assertEquals(
                "2000-01-01",
                string(db, "SELECT pending_effective_date FROM language_learning_user_setting WHERE user_id=123"),
            )
            assertEquals(
                5L, scalar(db, "SELECT daily_sentence_count FROM language_learning_user_setting WHERE user_id=123"),
            )
        }
    }

    /** 저장된 듣기 과제 JSON이 손상되어 GET 응답을 만들 수 없으면 같은 작업의 예정된 승격도 커밋하지 않는지 확인한다. */
    @Test
    fun `저장 Task JSON이 손상된 GET은 pending 승격을 커밋하지 않는다`() = db { db, factory ->
        runBlocking {
            val ops = operations(factory)
            ops.updateUser(123, UserSettingsChange(originLanguage = "ko", learningLanguage = "ja"))
            sql(
                db,
                "UPDATE language_learning_user_setting SET default_listening_task_types='not-json', pending_daily_sentence_count=8, pending_effective_date='2000-01-01' WHERE user_id=123",
            )

            // 손상된 설정과 지난 예약을 함께 제공한 뒤 GET 실패 시 활성 목표와 예약 목표가 유지되는지 읽는다.
            assertFails { ops.getUser(123) }
            assertEquals(
                5L, scalar(db, "SELECT daily_sentence_count FROM language_learning_user_setting WHERE user_id=123"),
            )
            assertEquals(
                8L,
                scalar(db, "SELECT pending_daily_sentence_count FROM language_learning_user_setting WHERE user_id=123"),
            )
        }
    }

    /** 쓰기 목표의 허용 상한을 낮춘 뒤 첫 GET이 활성값·예약값과 노출 정책을 함께 보정하는지 확인한다. */
    @Test
    fun `관리자 범위 변경은 조회 시 활성과 pending 모두 보정한다`() = db { db, factory ->
        runBlocking {
            val ops = operations(factory); ops.updateUser(
            123, UserSettingsChange(originLanguage = "ko", learningLanguage = "ja", dailySentenceCount = 18),
        )
            ops.updateUser(123, UserSettingsChange(dailySentenceCount = 20))

            // 범위를 바꾸기 전에 둘 다 기존 정책상 유효한 목표로 저장해 GET의 보정 자체를 검증한다.
            ops.updateAdmin(900, AdminSettingsChange(maxDailySentenceCount = 10))
            val result = ops.getUser(123)
            assertEquals(10, result.settings.dailySentenceCount); assertEquals(
            10, result.settings.pendingDailySentenceCount,
        )
            assertEquals(10, result.policy.writing.maximum)

            // 반환된 보정값이 응답에만 남지 않고 실제 행에도 저장됐는지 읽는다.
            assertEquals(
                10L, scalar(db, "SELECT daily_sentence_count FROM language_learning_user_setting WHERE user_id=123"),
            )
        }
    }

    @Test
    fun `관리자 기본값 변경은 새 사용자에게만 적용한다`() = db { _, factory ->
        runBlocking {
            val ops = operations(factory); ops.getUser(123); ops.updateAdmin(
            900, AdminSettingsChange(defaultDailySentenceCount = 7),
        )
            assertEquals(5, ops.getUser(123).settings.dailySentenceCount); assertEquals(
            7, ops.getUser(456).settings.dailySentenceCount,
        )
        }
    }

    /** 관리자 PATCH 이후 실제 감사 행의 관리자 ID와 변경 전후 30개 JSON 필드 및 설정의 updated_by를 비교한다. */
    @Test
    fun `관리자 변경 감사는 주체와 before after의 30개 필드를 보존한다`() = db { db, factory ->
        runBlocking {
            val ops = operations(factory); ops.updateAdmin(900, AdminSettingsChange(dailyKeywordMaxCount = 8))
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_admin_setting_audit"))
            assertEquals(900L, scalar(db, "SELECT admin_user_id FROM language_learning_admin_setting_audit"))

            // 행의 수와 주체를 확인한 뒤 변경 전후 JSON을 펼쳐 실제 값과 필드 수를 대조한다.
            val before = Json.parseToJsonElement(
                string(
                    db, "SELECT before_json FROM language_learning_admin_setting_audit",
                ),
            ).jsonObject
            val after = Json.parseToJsonElement(
                string(
                    db, "SELECT after_json FROM language_learning_admin_setting_audit",
                ),
            ).jsonObject
            assertEquals(30, before.size); assertEquals(30, after.size)
            assertEquals(5, before.getValue("dailyKeywordMaxCount").jsonPrimitive.int)
            assertEquals(8, after.getValue("dailyKeywordMaxCount").jsonPrimitive.int)
            assertEquals("900", string(db, "SELECT updated_by FROM language_learning_admin_setting WHERE id='DEFAULT'"))
        }
    }

    @Test
    fun `빈 관리자 PATCH도 원본처럼 감사를 한 번 기록한다`() = db { db, factory ->
        runBlocking {
            operations(factory).updateAdmin(900, AdminSettingsChange())
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_admin_setting_audit"))
            assertEquals(
                string(db, "SELECT before_json FROM language_learning_admin_setting_audit"),
                string(db, "SELECT after_json FROM language_learning_admin_setting_audit"),
            )
        }
    }

    /** 임시 DB에서 감사 INSERT가 실패하면 앞서 수행한 관리자 설정 변경도 되돌아가는지 확인한다. */
    @Test
    fun `감사 기록 실패는 관리자 설정 변경도 롤백한다`() = db { db, factory ->
        runBlocking {
            // 이 테스트가 만든 임시 DB의 감사 테이블만 제거해 저장 실패를 재현한다.
            sql(db, "DROP TABLE language_learning_admin_setting_audit")
            assertFails { operations(factory).updateAdmin(900, AdminSettingsChange(dailyKeywordMaxCount = 8)) }

            // 실패 확인 후 다른 연결로 기본값을 읽어 저장과 감사가 같은 트랜잭션인지 비교한다.
            assertEquals(
                5L,
                scalar(db, "SELECT daily_keyword_max_count FROM language_learning_admin_setting WHERE id='DEFAULT'"),
            )
        }
    }

    /** 별도 풀의 관리자 동시 부분 수정에서 두 필드가 모두 남고 두 감사 기록의 이전·이후 값이 이어지는지 확인한다. */
    @Test
    fun `동시 관리자 부분 PATCH는 갱신 유실 없이 직렬화되고 감사가 연결된다`() = db { db, firstFactory ->
        DatabaseFactory(db.settings()).use { secondFactory ->
            runBlocking {
                withTimeout(30_000) {
                    val a = operations(firstFactory);
                    val b = operations(secondFactory)

                    // 별개 필드를 두 연결이 동시에 수정하게 해 서로의 변경을 덮어쓸 여지를 만든다.
                    listOf(
                        async { a.updateAdmin(900, AdminSettingsChange(dailyKeywordMaxCount = 8)) },
                        async { b.updateAdmin(901, AdminSettingsChange(reviewAvailableDays = 10)) },
                    ).awaitAll()
                    val value = a.getAdmin(); assertEquals(8, value.dailyKeywordMaxCount); assertEquals(
                    10, value.reviewAvailableDays,
                )

                    // 커밋 순서와 상관없이 첫 after가 다음 before와 같아야 직렬 적용임을 확인할 수 있다.
                    assertEquals(2L, scalar(db, "SELECT COUNT(*) FROM language_learning_admin_setting_audit"))
                    assertEquals(
                        string(db, "SELECT after_json FROM language_learning_admin_setting_audit ORDER BY id LIMIT 1"),
                        string(
                            db,
                            "SELECT before_json FROM language_learning_admin_setting_audit ORDER BY id LIMIT 1 OFFSET 1",
                        ),
                    )
                }
            }
        }
    }

    /** 같은 사용자가 독립 풀에서 쓰기 목표와 듣기 목표를 예약하면 후속 조회에서 두 예약을 모두 얻는지 확인한다. */
    @Test
    fun `동시 사용자 부분 PATCH는 서로의 pending을 잃지 않는다`() = db { db, factory ->
        DatabaseFactory(db.settings()).use { second ->
            runBlocking {
                withTimeout(30_000) {
                    val a = operations(factory);
                    val b = operations(second)
                    a.updateUser(123, UserSettingsChange(originLanguage = "ko", learningLanguage = "ja"))

                    // 초기 언어쌍 생성 후 두 풀에서 다른 필드를 예약해 사용자 잠금과 부분 병합을 확인한다.
                    listOf(
                        async { a.updateUser(123, UserSettingsChange(dailySentenceCount = 8)) },
                        async { b.updateUser(123, UserSettingsChange(dailyListeningGoalCount = 9)) },
                    ).awaitAll()

                    // 두 요청 완료 뒤 활성 시각은 바꾸지 않고 같은 행의 예약값 두 개를 읽는다.
                    val value = a.getUser(123).settings
                    assertEquals(8, value.pendingDailySentenceCount); assertEquals(
                    9, value.pendingDailyListeningGoalCount,
                )
                }
            }
        }
    }

    /** 기존 사용자를 정지시킨 뒤 GET과 PATCH가 모두 진행되지 않고 저장 상태가 정지로 유지되는지 확인한다. */
    @Test
    fun `정지한 learner는 GET PATCH 모두 데이터 변경 없이 거부한다`() = db { db, factory ->
        runBlocking {
            val ops = operations(factory); ops.getUser(123)

            // 최초 조회가 만든 활성 learner를 정지해 접근 시 상태가 다시 활성으로 바뀌지 않는지 검사한다.
            sql(db, "UPDATE language_learning_learner SET status='SUSPENDED' WHERE user_id=123")
            assertFailsWith<LearnerUnavailableException> { ops.getUser(123) }
            assertFailsWith<LearnerUnavailableException> {
                ops.updateUser(
                    123, UserSettingsChange(originLanguage = "ko", learningLanguage = "ja"),
                )
            }
            assertEquals("SUSPENDED", string(db, "SELECT status FROM language_learning_learner WHERE user_id=123"))
        }
    }

    /** 기본값보다 작은 상한 변경을 거부하고 관리자 기준과 감사 로그에 부작용이 없는지 확인한다. */
    @Test
    fun `잘못된 관리자 업데이트는 설정과 감사 모두 변경하지 않는다`() = db { db, factory ->
        runBlocking {
            val ops = operations(factory);
            val before = ops.getAdmin()

            // 기존 기본값을 먼저 읽고 허용 범위를 깨는 PATCH를 제출한 뒤 저장값과 감사 행을 비교한다.
            assertFailsWith<LearningBusinessException> {
                ops.updateAdmin(
                    900, AdminSettingsChange(maxDailySentenceCount = 2),
                )
            }
            assertEquals(before, ops.getAdmin()); assertEquals(
            0L, scalar(db, "SELECT COUNT(*) FROM language_learning_admin_setting_audit"),
        )
        }
    }

    /** V002에 기록한 learner와 관리자 기본값을 최신 마이그레이션 뒤에도 읽을 수 있고 다시 열 때 마이그레이션이 없음을 확인한다. */
    @Test
    fun `V002 DB를 최신 버전으로 올려도 기존 사용자 설정을 보존한다`() = LocalScratchMysql.use { db ->
        val settings = db.settings()
        val migrated = Flyway.configure()
            .dataSource(settings.jdbcUrl, settings.username, settings.password)
            .locations("classpath:db/migration")
            .defaultSchema(db.name)
            .schemas(db.name)
            .createSchemas(false)
            .baselineOnMigrate(false)
            .cleanDisabled(true)
            .target("002")
            .load()
            .migrate()
        assertEquals(2, migrated.migrationsExecuted)

        // 초기 마이그레이션까지만 적용한 상태에서 실제 값을 넣어 업그레이드 전후를 비교한다.
        sql(db, "UPDATE language_learning_admin_setting SET default_daily_sentence_count=7 WHERE id='DEFAULT'")
        sql(
            db,
            "INSERT INTO language_learning_learner(user_id,created_at,updated_at) VALUES(123,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
        )

        // 최신 버전을 적용한 뒤 레거시 행을 다시 읽어 사라지거나 초기화되지 않았는지 확인한다.
        DatabaseFactory(settings).use { factory ->
            assertEquals(CurrentSchema.MIGRATION_COUNT - 2, factory.migrationReport.migrationsExecuted); assertEquals(
            CurrentSchema.VERSION, factory.migrationReport.schemaVersion.toInt(),
        )
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
            assertEquals(
                7L,
                scalar(
                    db, "SELECT default_daily_sentence_count FROM language_learning_admin_setting WHERE id='DEFAULT'",
                ),
            )
        }
        DatabaseFactory(settings).use { assertEquals(0, it.migrationReport.migrationsExecuted) }
    }

    /** 실제 Ktor 인증과 MySQL을 연결해 익명 요청의 저장 방지, 활성·예약 PATCH와 오류 응답을 확인한다. */
    @Test
    fun `실제 HTTP 인증부터 개인 설정 DB 저장까지 연결된다`() = db { db, factory ->
        testApplication {
            environment { config = MapApplicationConfig() }
            val secret = ByteArray(32) { (it + 1).toByte() }
            val auth = InternalApiSettings(
                enabled = true, secretBase64 = Base64.getEncoder().encodeToString(secret),
            )
            application {
                configureSerialization(); configureStatusPages(); configureInternalAuthentication(auth); routing {
                settingsRoutes(
                    operations(factory),
                )
            }
            }
            val path = "/internal/v1/language-learning/settings"
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))

            // 익명 GET이 행을 만들지 않는 것을 확인한 뒤 동일 주소를 검증된 주체로 호출한다.
            val token = internalToken(secret, 123, false)
            assertEquals(HttpStatusCode.OK, client.get(path) { bearerAuth(token) }.status)
            assertEquals(
                HttpStatusCode.OK,
                client.patch(path) {
                    bearerAuth(token); contentType(ContentType.Application.Json)
                    setBody("""{"originLanguage":"ko","learningLanguage":"ja"}""")
                }.status,
            )

            // 최초 언어쌍 저장 후 다시 PATCH해 즉시 적용되는 재생 속도와 예약하는 일일 목표를 함께 검사한다.
            val result = client.patch(path) {
                bearerAuth(token); contentType(ContentType.Application.Json)
                setBody("""{"dailySentenceCount":9,"speakingPlaybackSpeed":"slow"}""")
            }
            assertEquals(HttpStatusCode.OK, result.status)
            val body = Json.parseToJsonElement(result.bodyAsText()).jsonObject
            assertEquals("2026-09-25", body.getValue("pendingEffectiveDate").jsonPrimitive.content)
            assertEquals(
                9L,
                scalar(db, "SELECT pending_daily_sentence_count FROM language_learning_user_setting WHERE user_id=123"),
            )
            assertEquals(
                "SLOW",
                string(db, "SELECT speaking_playback_speed FROM language_learning_user_setting WHERE user_id=123"),
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.patch(path) {
                    bearerAuth(token); contentType(ContentType.Application.Json)
                    setBody("""{"defaultListeningTaskTypes":["INTERPRETATION"]}""")
                }.status,
            )
        }
    }

    /** 동일 PATCH를 일반 사용자와 관리자 토큰으로 보내 HTTP 권한이 실제 감사 기록 생성과 연결되는지 확인한다. */
    @Test
    fun `관리자 HTTP 권한과 감사 저장은 연결되고 일반 사용자는 수정할 수 없다`() = db { db, factory ->
        testApplication {
            environment { config = MapApplicationConfig() }
            val secret = ByteArray(32) { (it + 1).toByte() }
            val auth = InternalApiSettings(
                enabled = true, secretBase64 = Base64.getEncoder().encodeToString(secret),
            )
            application {
                configureSerialization(); configureStatusPages(); configureInternalAuthentication(auth); routing {
                settingsRoutes(
                    operations(factory),
                )
            }
            }

            // 호출 경로와 본문은 같게 두고 JWT 역할만 바꾸어 저장 효과가 권한 확인 뒤에 일어나는지 본다.
            val path = "/internal/v1/admin/language-learning/settings"
            assertEquals(
                HttpStatusCode.Forbidden,
                client.patch(path) {
                    bearerAuth(internalToken(secret, 900, false)); contentType(ContentType.Application.Json)
                    setBody("""{"dailyKeywordMaxCount":8}""")
                }.status,
            )
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_admin_setting_audit"))
            assertEquals(
                HttpStatusCode.OK,
                client.patch(path) {
                    bearerAuth(internalToken(secret, 900, true)); contentType(ContentType.Application.Json)
                    setBody("""{"dailyKeywordMaxCount":8}""")
                }.status,
            )
            assertEquals(900L, scalar(db, "SELECT admin_user_id FROM language_learning_admin_setting_audit"))
        }
    }

    /** 격리 HTTP 테스트의 합성 서명 키로 사용자 ID와 관리자 여부가 다른 짧은 수명의 내부 JWT를 발급한다. */
    private fun internalToken(secret: ByteArray, userId: Long, admin: Boolean): String {
        val instant = Instant.now()
        return JWT.create()
            .withIssuer("translacat-be")
            .withAudience("translacat-ll")
            .withSubject(userId.toString())
            .withClaim("service", "translacat-be")
            .withClaim("tokenUse", "ll-internal")
            .withArrayClaim("roles", arrayOf(if (admin) "ADMIN" else "USER"))
            .withIssuedAt(Date.from(instant))
            .withExpiresAt(Date.from(instant.plusSeconds(60)))
            .sign(Algorithm.HMAC256(secret))
    }

    private fun db(action: (LocalScratchMysql, DatabaseFactory) -> Unit) = LocalScratchMysql.use { db ->
        DatabaseFactory(db.settings()).use { action(db, it) }
    }

    private fun sql(db: LocalScratchMysql, value: String) {
        db.connect().use {
            it.createStatement().use { s -> s.executeUpdate(value) }
        }
    }

    private fun scalar(db: LocalScratchMysql, value: String): Long = db.connect().use {
        it.createStatement().use { s ->
            s.executeQuery(value).use { r -> check(r.next()); r.getLong(1) }
        }
    }

    private fun string(db: LocalScratchMysql, value: String): String = db.connect().use {
        it.createStatement().use { s ->
            s.executeQuery(value).use { r -> check(r.next()); r.getString(1) }
        }
    }
}
