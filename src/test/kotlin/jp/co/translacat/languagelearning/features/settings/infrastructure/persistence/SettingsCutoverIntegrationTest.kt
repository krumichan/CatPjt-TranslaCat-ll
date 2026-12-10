package jp.co.translacat.languagelearning.features.settings.infrastructure.persistence

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.config.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import jp.co.translacat.languagelearning.bootstrap.configureInternalAuthentication
import jp.co.translacat.languagelearning.bootstrap.configureSerialization
import jp.co.translacat.languagelearning.bootstrap.configureStatusPages
import jp.co.translacat.languagelearning.features.settings.api.settingsRoutes
import jp.co.translacat.languagelearning.features.settings.api.settingsServiceRoutes
import jp.co.translacat.languagelearning.features.settings.application.*
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettingsChange
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.shared.security.InternalApiSettings
import jp.co.translacat.languagelearning.support.CurrentSchema
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** LL_TEST_MYSQL_*의 loopback 임시 DB만 사용한다. 기존 LL/Core DB에는 접속하지 않는다. */
class SettingsCutoverIntegrationTest {
    private val instant = Instant.parse("2026-09-24T00:30:00Z")
    private val clock = Clock.fixed(instant, ZoneOffset.UTC)

    private class Services(factory: DatabaseFactory, clock: Clock) {
        val runner = JdbcTransactionRunner(factory.database, 4)
        val work = ExposedSettingsUnitOfWork(runner, clock)
        val queries = ExposedSettingsReadQueries(runner)
        val reads = DefaultSettingsServiceOperations(
            work, queries, GetAdminSettings(ExposedAdminSettingsUnitOfWork(runner, clock)), clock,
        )
        val update = UpdateUserSettings(work)
        val operations = DefaultSettingsOperations(
            GetUserSettings(work),
            update,
            GetAdminSettings(ExposedAdminSettingsUnitOfWork(runner, clock)),
            UpdateAdminSettings(ExposedAdminSettingsUnitOfWork(runner, clock)),
        )

        suspend fun configured(userId: Long = 123) =
            update.execute(userId, UserSettingsChange(originLanguage = "ko", learningLanguage = "ja")).settings
    }

    private fun db(block: (LocalScratchMysql, DatabaseFactory, Services) -> Unit) = LocalScratchMysql.use { db ->
        DatabaseFactory(db.settings()).use { factory -> block(db, factory, Services(factory, clock)) }
    }

    @Test
    fun `빈 DB의 날짜 조회는 행이나 정책을 생성하지 않는다`() = db { db, _, s ->
        runBlocking {
            assertEquals(LocalDate.of(2026, 9, 24), s.reads.learningDate(123))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_user_setting"))
        }
    }

    /** 읽기 전용 학습일 조회로 예약을 보존하고 snapshot이 새 시간대를 적용한 뒤 현지 학습일을 사용하는지 확인한다. */
    @Test
    fun `수동 날짜 조회와 snapshot 승격의 동작을 구분한다`() = db { db, _, s ->
        runBlocking {
            s.configured()
            sql(
                db,
                "UPDATE language_learning_user_setting SET pending_timezone='America/New_York', pending_effective_date='2026-09-24' WHERE user_id=123",
            )

            // 읽기만 하는 날짜 계산으로는 예정된 시간대가 DB에 남아 있어야 한다.
            assertEquals(LocalDate.of(2026, 9, 24), s.reads.learningDate(123))
            assertEquals(
                "America/New_York",
                string(db, "SELECT pending_timezone FROM language_learning_user_setting WHERE user_id=123"),
            )

            // 이어 snapshot을 조회해 같은 예약의 승격과 새 시간대 날짜 계산을 검증한다.
            val snapshot = s.reads.userSnapshot(123)
            assertEquals(LocalDate.of(2026, 9, 23), snapshot.learningDate)
            assertEquals("America/New_York", snapshot.result.settings.timezone)
            assertNull(snapshot.result.settings.pendingEffectiveDate)
        }
    }

    /** 현재 활성 언어쌍의 중복만 제거하며 미설정 사용자와 예약 언어를 제외하고 저장값을 보존하는지 확인한다. */
    @Test
    fun `언어쌍은 DISTINCT 활성 언어이며 pending을 승격하지 않는다`() = db { db, _, s ->
        runBlocking {
            s.configured(123); s.configured(456); GetUserSettings(s.work).execute(789)
            sql(
                db,
                "UPDATE language_learning_user_setting SET pending_learning_language='en', pending_effective_date='2000-01-01' WHERE user_id=123",
            )

            // 같은 활성 쌍이 여러 개 있고 이미 적용일을 지난 예약도 있어야 읽기 전용 동작과 구별된다.
            val pairs = s.reads.configuredLanguagePairs()
            assertEquals(1, pairs.size); assertEquals("ko", pairs.single().originLanguage); assertEquals(
            "ja", pairs.single().learningLanguage,
        )
            assertEquals(
                "en",
                string(db, "SELECT pending_learning_language FROM language_learning_user_setting WHERE user_id=123"),
            )
        }
    }

    @Test
    fun `Listening 정책은 원격 조회마다 최신 DB 값을 반환한다`() = db { db, _, s ->
        runBlocking {
            assertEquals(5, s.reads.listeningPolicy().defaultItemCount)
            sql(db, "UPDATE language_learning_listening_policy_setting SET default_item_count=8 WHERE id='DEFAULT'")
            assertEquals(8, s.reads.listeningPolicy().defaultItemCount)
            assertEquals("listening-profile", s.reads.listeningPolicy().profilePolicyVersion)
        }
    }

    /** V003 기준의 관리자 설정과 테스트 감사 행을 최신 스키마에서 다시 읽어 보존 여부를 확인한다. */
    @Test
    fun `V003에서 최신 버전으로 올려도 관리자 변경값과 감사 데이터가 보존된다`() = LocalScratchMysql.use { db ->
        val settings = db.settings()
        Flyway.configure()
            .dataSource(settings.jdbcUrl, settings.username, settings.password)
            .locations("classpath:db/migration")
            .defaultSchema(db.name)
            .schemas(db.name)
            .createSchemas(false)
            .baselineOnMigrate(false)
            .cleanDisabled(true)
            .target("003")
            .load()
            .migrate()

        // 업그레이드 전에 합성 값과 감사 레코드를 따로 저장해야 초기화 또는 손실을 확인할 수 있다.
        sql(db, "UPDATE language_learning_admin_setting SET daily_keyword_max_count=6 WHERE id='DEFAULT'")
        sql(
            db,
            "INSERT INTO language_learning_admin_setting_audit(admin_user_id,before_json,after_json,created_at) VALUES(900,'{}','{}',UTC_TIMESTAMP(6))",
        )

        // 마이그레이션을 최신까지 실행하고 기존 기준값과 감사 행 수를 읽는다.
        DatabaseFactory(settings).use { factory ->
            assertEquals(CurrentSchema.MIGRATION_COUNT - 3, factory.migrationReport.migrationsExecuted); assertEquals(
            CurrentSchema.VERSION, factory.migrationReport.schemaVersion.toInt(),
        )
            assertEquals(
                6L,
                scalar(db, "SELECT daily_keyword_max_count FROM language_learning_admin_setting WHERE id='DEFAULT'"),
            )
            assertEquals(1L, scalar(db, "SELECT COUNT(*) FROM language_learning_admin_setting_audit"))
        }
    }

    /** 서비스 JWT는 공용 듣기 정책만 읽고 관리자 수정과 폐기된 설정 전달 주소는 계속 거부되는지 확인한다. */
    @Test
    fun `서비스 JWT 조회와 관리자 권한을 유지하고 옛 전달 경로는 없다`() = db { db, _, s ->
        testApplication {
            environment { config = MapApplicationConfig() }
            val key = ByteArray(32) { (it + 1).toByte() }
            val auth = InternalApiSettings(enabled = true, secretBase64 = Base64.getEncoder().encodeToString(key))
            application {
                configureSerialization(); configureStatusPages(); configureInternalAuthentication(auth)
                routing {
                    settingsRoutes(s.operations); settingsServiceRoutes(s.reads)
                }
            }

            // 발급자와 서명은 공유하고 용도와 권한만 다른 두 JWT로 서비스·관리자 경계를 비교한다.
            val userToken = token(key, false);
            val serviceToken = token(key, true)
            val servicePath = "/internal/v1/service/language-learning/settings/listening-policy"
            assertEquals(HttpStatusCode.Unauthorized, client.get(servicePath) { bearerAuth(userToken) }.status)
            val get = client.get(servicePath) { bearerAuth(serviceToken) }
            assertEquals(HttpStatusCode.OK, get.status)
            assertEquals(0L, scalar(db, "SELECT COUNT(*) FROM language_learning_learner"))
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.patch("/internal/v1/admin/language-learning/settings") {
                    bearerAuth(serviceToken); contentType(ContentType.Application.Json); setBody("{}")
                }.status,
            )

            // 사용자가 활성 설정을 가진 뒤에도 공용 조회는 동작하고 옛 사용자 경로가 열리지 않아야 한다.
            s.configured()
            val snapshot = client.get(servicePath) { bearerAuth(serviceToken) }
            assertEquals(HttpStatusCode.OK, snapshot.status)

            // 검증: 옛 Core 전달 경로는 더 이상 등록하지 않는다.
            val delivery = client.post("/internal/v1/language-learning/settings/listening-selection") {
                bearerAuth(userToken); contentType(ContentType.Application.Json); setBody("{}")
            }
            assertEquals(HttpStatusCode.NotFound, delivery.status)
            for (path in listOf("users/123", "users/123/learning-date", "admin", "language-pairs")) {
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.get("/internal/v1/service/language-learning/settings/$path") {
                        bearerAuth(
                            serviceToken,
                        )
                    }.status,
                )
            }
        }
    }

    /** 같은 합성 키로 듣기 정책용 read scope JWT 또는 개인 설정용 USER JWT를 만든다. */
    private fun token(key: ByteArray, service: Boolean): String {
        val now = Instant.now()
        val builder = JWT.create()
            .withIssuer("translacat-be")
            .withAudience("translacat-ll")
            .withSubject(if (service) "translacat-be" else "123")
            .withClaim("service", "translacat-be")
            .withClaim("tokenUse", if (service) "ll-settings-service" else "ll-internal")
            .withIssuedAt(Date.from(now))
            .withExpiresAt(Date.from(now.plusSeconds(120)))

        // 서비스 scope와 사용자 역할을 서로 대체하지 않도록 토큰 용도별로 하나만 넣는다.
        if (service) builder.withArrayClaim("scopes", arrayOf("settings:read"))
        else builder.withArrayClaim("roles", arrayOf("USER"))
        return builder.sign(Algorithm.HMAC256(key))
    }

    private fun sql(db: LocalScratchMysql, value: String) =
        db.connect().use { it.createStatement().use { s -> s.executeUpdate(value) } }

    private fun scalar(db: LocalScratchMysql, value: String): Long = db.connect()
        .use { it.createStatement().use { s -> s.executeQuery(value).use { r -> check(r.next()); r.getLong(1) } } }

    private fun string(db: LocalScratchMysql, value: String): String = db.connect()
        .use { it.createStatement().use { s -> s.executeQuery(value).use { r -> check(r.next()); r.getString(1) } } }
}
