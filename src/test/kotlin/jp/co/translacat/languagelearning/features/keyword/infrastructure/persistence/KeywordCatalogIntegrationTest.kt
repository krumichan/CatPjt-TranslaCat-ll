package jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence

import jp.co.translacat.languagelearning.features.keyword.application.DefaultKeywordOperations
import jp.co.translacat.languagelearning.features.keyword.application.KeywordLearningDate
import jp.co.translacat.languagelearning.features.keyword.domain.model.KeywordChange
import jp.co.translacat.languagelearning.features.keyword.domain.model.KeywordType
import jp.co.translacat.languagelearning.features.learner.domain.exception.LearnerUnavailableException
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.support.CurrentSchema
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.flywaydb.core.Flyway
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 일반 test에서는 제외한다. LL_TEST_MYSQL_*의 loopback 임시 DB만 사용한다. */
class KeywordCatalogIntegrationTest {
    private val today = LocalDate.of(2026, 9, 24)
    private val clock = Clock.fixed(Instant.parse("2026-09-24T03:00:00Z"), ZoneOffset.UTC)
    private fun service(factory: DatabaseFactory) = DefaultKeywordOperations(
        ExposedKeywordUnitOfWork(JdbcTransactionRunner(factory.database, 4), clock), KeywordLearningDate { today },
    )

    private fun db(block: (LocalScratchMysql, DatabaseFactory, DefaultKeywordOperations) -> Unit) {
        LocalScratchMysql.use { db ->
            DatabaseFactory(db.settings()).use { factory ->
                block(
                    db, factory, service(factory),
                )
            }
        }
    }

    private fun sql(db: LocalScratchMysql, sql: String) {
        db.connect().use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun number(db: LocalScratchMysql, sql: String): Long = db.connect().use { connection ->
        connection.createStatement().use { it.executeQuery(sql).use { row -> check(row.next()); row.getLong(1) } }
    }

    /** 키워드 테이블 도입 전의 임시 DB를 최신 버전까지 올려 기존 관리자 값과 배달 이력, 마이그레이션 재실행 계약을 확인한다. */
    @Test
    fun `V004에서 V005로 올려도 Settings와 수신 이력을 변경하지 않는다`() {
        LocalScratchMysql.use { db ->
            val settings = db.settings()
            Flyway.configure()
                .dataSource(settings.jdbcUrl, settings.username, settings.password)
                .locations("classpath:db/migration")
                .schemas(db.name)
                .defaultSchema(db.name)
                .createSchemas(false)
                .cleanDisabled(true)
                .baselineOnMigrate(false)
                .target("004")
                .load()
                .migrate()

            // V004에서 이미 사용 중인 설정과 수신 이벤트를 먼저 기록해 키워드 도입이 기존 데이터에 미치는 영향을 비교한다.
            sql(db, "UPDATE language_learning_admin_setting SET daily_keyword_max_count=6 WHERE id='DEFAULT'")
            sql(
                db,
                "INSERT INTO language_learning_learner(user_id,status,identity_version,created_at,updated_at) VALUES(123,'ACTIVE',0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
            )
            sql(
                db,
                "INSERT INTO language_learning_settings_selection_delivery(user_id,last_event_id,base_revision,applied_revision) VALUES(123,99,UTC_TIMESTAMP(6),NULL)",
            )

            // 최신 버전이 확인된 뒤 보존된 행과 테이블 수를 확인하고 같은 DB를 다시 열어 추가 작업이 없는지도 본다.
            DatabaseFactory(settings).use { factory ->
                assertEquals(CurrentSchema.MIGRATION_COUNT - 4, factory.migrationReport.migrationsExecuted)
                assertEquals(CurrentSchema.VERSION, factory.migrationReport.schemaVersion.toInt())
            }
            assertEquals(
                6L,
                number(db, "SELECT daily_keyword_max_count FROM language_learning_admin_setting WHERE id='DEFAULT'"),
            )
            assertEquals(
                99L,
                number(db, "SELECT last_event_id FROM language_learning_settings_selection_delivery WHERE user_id=123"),
            )
            assertEquals(
                CurrentSchema.TABLE_COUNT,
                number(db, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()"),
            )
            DatabaseFactory(settings).use { assertEquals(0, it.migrationReport.migrationsExecuted) }
        }
    }

    /** 마이그레이션된 빈 DB에서 새 키워드가 학습일에만 후보가 되고 DB에 승격과 감사 주체가 기록되는지 확인한다. */
    @Test
    fun `빈 DB에는 키워드 데이터가 없고 생성 및 예약 승격을 재조회한다`() {
        db { db, _, ops ->
            runBlocking {
                assertEquals(0L, number(db, "SELECT COUNT(*) FROM language_learning_system_keyword"))

                // 합성 카탈로그가 비어 있음을 확인한 뒤 최초 사용자 키워드를 만들고 적용 전후 후보를 각각 요청한다.
                val row = ops.createCustom(123, true, KeywordChange(text = "IT", type = KeywordType.TOPIC))
                assertEquals(today.plusDays(1), row.pendingEffectiveDate)
                assertTrue(ops.candidates(123, true, today).isEmpty())
                assertEquals("IT", ops.candidates(123, true, today.plusDays(1)).single().text)

                // 후보 응답뿐 아니라 예약 해제와 감사 주체를 실제 행에서 확인한다.
                assertEquals(
                    1L,
                    number(
                        db,
                        "SELECT COUNT(*) FROM language_learning_custom_keyword WHERE pending_effective_date IS NULL AND active=1",
                    ),
                )
                assertEquals(
                    1L,
                    number(
                        db,
                        "SELECT COUNT(*) FROM language_learning_custom_keyword WHERE created_by='123' AND updated_by='123'",
                    ),
                )
            }
        }
    }

    /** 서로 다른 실제 커넥션 풀에 같은 사용자와 정규화 키의 생성 요청을 보내 성공 하나와 저장 행 하나를 확인한다. */
    @Test
    fun `두 pool에서 동시에 같은 사용자 키워드를 생성해도 한 행만 남는다`() {
        db { db, _, ops ->
            DatabaseFactory(db.settings()).use { other ->
                runBlocking {
                    val second = service(other)

                    // 두 풀에 요청을 나눠 같은 저장소의 동시 쓰기를 유발하며 패자는 업무 중복 오류여야 한다.
                    val successes = withTimeout(30_000) {
                        (0 until 16).map { index ->
                            async {
                                try {
                                    (if (index % 2 == 0) ops else second).createCustom(
                                        123, false, KeywordChange(text = "IT", type = KeywordType.TOPIC),
                                    ); true
                                } catch (error: LearningBusinessException) {
                                    assertEquals("KEYWORD_DUPLICATED", error.code); false
                                }
                            }
                        }.awaitAll()
                    }

                    // 성공한 호출 수와 실제 learner·키워드 행 수가 각각 하나인지 확인한다.
                    assertEquals(1, successes.count { it })
                    assertEquals(1L, number(db, "SELECT COUNT(*) FROM language_learning_custom_keyword"))
                    assertEquals(1L, number(db, "SELECT COUNT(*) FROM language_learning_learner"))
                }
            }
        }
    }

    /** 동일 공용 키워드에 대한 두 풀의 사용자 선택 요청이 완료되어도 실제 선택 행과 문제 후보가 하나인지 확인한다. */
    @Test
    fun `동시 시스템 선택은 사용자당 한 행을 유지한다`() {
        db { db, _, ops ->
            DatabaseFactory(db.settings()).use { other ->
                runBlocking {
                    val id = ops.createSystem(900, KeywordChange(text = "IT", type = KeywordType.TOPIC)).id
                    val second = service(other)

                    // 동일 키워드 ID로 두 연결 풀에서 선택을 반복해 쓰기를 견줄 수 있게 한다.
                    withTimeout(30_000) {
                        (0 until 16).map { i ->
                            async {
                                (if (i % 2 == 0) ops else second).selectSystem(123, false, id, true)
                            }
                        }.awaitAll()
                    }

                    // 작업이 모두 끝난 뒤 중복 행과 중복 후보가 생겼는지 따로 비교한다.
                    assertEquals(1L, number(db, "SELECT COUNT(*) FROM language_learning_user_system_keyword"))
                    assertEquals(1, ops.candidates(123, false, today).size)
                }
            }
        }
    }

    /** MySQL의 악센트 무시 비교로 발생하는 DB 중복이 업무 오류로 변환되고 새 행이 남지 않는지 확인한다. */
    @Test
    fun `DB collation unique 위반은 업무 중복 오류로 변환한다`() {
        db { db, _, ops ->
            runBlocking {
                ops.createCustom(123, false, KeywordChange(text = "café", type = KeywordType.TOPIC))

                // 기존 utf8mb4_unicode_ci에서는 악센트 차이가 같은 unique 값일 수 있다.
                assertEquals(
                    "KEYWORD_DUPLICATED",
                    assertFailsWith<LearningBusinessException> {
                        ops.createCustom(123, false, KeywordChange(text = "cafe", type = KeywordType.TOPIC))
                    }.code,
                )
                assertEquals(1L, number(db, "SELECT COUNT(*) FROM language_learning_custom_keyword"))
            }
        }
    }

    /** 참조되는 LL 토픽을 SQL로 직접 삭제해 DB의 외래키 제약과 외부 스키마 참조 부재를 확인한다. */
    @Test
    fun `실제 FK는 부모 삭제와 Core 사용자 참조를 허용하지 않는다`() {
        db { db, _, ops ->
            runBlocking {
                val parent = ops.createSystem(900, KeywordChange(text = "IT", type = KeywordType.TOPIC))
                ops.createCustom(
                    123,
                    false,
                    KeywordChange(text = "deploy", type = KeywordType.VOCABULARY, parentKeywordId = parent.id),
                )

                // 애플리케이션의 삭제 검증을 통과하지 않는 직접 SQL로 DB 수준의 부모 보호를 확인한다.
                assertFailsWith<java.sql.SQLException> {
                    sql(
                        db, "DELETE FROM language_learning_system_keyword WHERE id=${parent.id}",
                    )
                }

                // 외래키 메타데이터를 직접 조회해 이 격리 카탈로그 바깥을 참조하는 제약이 없는지 검사한다.
                assertEquals(
                    0L,
                    number(
                        db,
                        "SELECT COUNT(*) FROM information_schema.key_column_usage WHERE table_schema=DATABASE() AND referenced_table_schema IS NOT NULL AND referenced_table_schema<>DATABASE()",
                    ),
                )
            }
        }
    }

    /** 정지된 기존 학습자의 새 키워드 요청을 거부하고 learner 상태와 빈 키워드 집합을 그대로 유지하는지 확인한다. */
    @Test
    fun `비활성 learner를 다시 활성화하거나 키워드를 만들지 않는다`() {
        db { db, _, ops ->
            runBlocking {
                ops.list(123, false, "ko")

                // 이미 저장된 learner를 정지한 후 생성으로 상태가 활성으로 덮이는지 확인한다.
                sql(db, "UPDATE language_learning_learner SET status='SUSPENDED' WHERE user_id=123")
                assertFailsWith<LearnerUnavailableException> {
                    ops.createCustom(
                        123, false, KeywordChange(text = "IT", type = KeywordType.TOPIC),
                    )
                }

                // 새 키워드가 없고 정지 행이 그대로 남았는지 실제 쿼리로 읽는다.
                assertEquals(0L, number(db, "SELECT COUNT(*) FROM language_learning_custom_keyword"))
                assertEquals(1L, number(db, "SELECT COUNT(*) FROM language_learning_learner WHERE status='SUSPENDED'"))
            }
        }
    }

    /** 실제 DB 지역화 이름을 화면에서 읽고 예약 중인 개인 어휘의 부모도 비활성화할 수 없는지 확인한다. */
    @Test
    fun `실제 locale 매핑과 부모 예약 참조 보호를 확인한다`() {
        db { db, _, ops ->
            runBlocking {
                val parent = ops.createSystem(900, KeywordChange(text = "IT", type = KeywordType.TOPIC))
                val id = parent.id
                sql(
                    db,
                    "INSERT INTO language_learning_system_keyword_locale(system_keyword_id,locale,display_name) VALUES($id,'ko-KR','아이티'),($id,'ja-JP','IT分野')",
                )

                // 로케일 저장이 완료된 뒤 혼합 표시의 기본·보조 이름을 비교한다.
                val view = ops.list(123, false, "learning").systemKeywords.single()
                assertEquals("IT分野", view.displayName); assertEquals("아이티", view.secondaryDisplayName)

                // 아직 활성 후보가 아닌 예약으로만 참조되는 부모도 비활성화를 거부해야 한다.
                ops.createCustom(
                    123, true, KeywordChange(text = "deploy", type = KeywordType.VOCABULARY, parentKeywordId = id),
                )
                assertFailsWith<LearningBusinessException> { ops.updateSystem(900, id, KeywordChange(active = false)) }
                assertEquals(1L, number(db, "SELECT COUNT(*) FROM language_learning_system_keyword WHERE active=1"))
            }
        }
    }
}
