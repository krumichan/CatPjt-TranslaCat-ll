package jp.co.translacat.languagelearning.shared.persistence

import jp.co.translacat.languagelearning.support.CurrentSchema
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.net.URI
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.DriverManager
import java.sql.SQLException
import java.util.*
import kotlin.test.*

/** Runs ONLY via databaseIntegrationTest, never as part of test/check. No Docker required. */
class DatabaseMigrationIntegrationTest {
    /** 루프백의 새 DB에 전체 마이그레이션을 적용해 버전과 테이블 수를 확인한다. 설정 기본값은 한 행씩 있고 학습자 및 개인 설정은 비어 있어야 한다. */
    @Test
    fun `fresh database has all source columns exact seeds and no learners`() = withScratchDatabase { db ->
        DatabaseFactory(db.settings()).use { factory ->
            assertEquals(CurrentSchema.MIGRATION_COUNT, factory.migrationReport.migrationsExecuted)
            assertEquals(CurrentSchema.VERSION, factory.migrationReport.schemaVersion.toInt())
            db.connect().use { connection ->
                assertEquals(CurrentSchema.TABLE_COUNT, countTables(connection))
                assertEquals(0L, count(connection, "language_learning_learner"))
                assertEquals(0L, count(connection, "language_learning_user_setting"))
                assertEquals(1L, count(connection, "language_learning_admin_setting"))
                assertEquals(1L, count(connection, "language_learning_listening_policy_setting"))
                assertSourceColumnsAndSeeds(connection, db.name)
            }
        }
    }

    /** 초기 마이그레이션 뒤 관리자 기본값을 바꾸고 기동·검증을 다시 실행한다. 초기 데이터가 재적용되지 않고 수정한 값과 이력 개수가 유지돼야 한다. */
    @Test
    fun `second startup does not reset administrator changes or rerun seed`() = withScratchDatabase { db ->
        DatabaseFactory(db.settings()).use { }
        db.connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                    UPDATE language_learning_admin_setting
                    SET default_daily_sentence_count = 6, updated_by = 'LOCAL_ADMIN'
                    WHERE id = 'DEFAULT'
                """.trimIndent(),
                )
            }
        }

        // 설정을 바꾼 뒤 재기동과 검증 모드를 실행해 어느 경로도 초기값을 다시 쓰지 않는지 검사한다.
        DatabaseFactory(db.settings()).use { second ->
            assertEquals(0, second.migrationReport.migrationsExecuted)
            second.close() // repeated close must be safe (also closed by use)
        }
        DatabaseFactory(db.settings().copy(migrationMode = MigrationMode.VALIDATE)).use { validated ->
            assertEquals(0, validated.migrationReport.migrationsExecuted)
        }
        db.connect().use { connection ->
            assertEquals(
                6L,
                scalar(
                    connection,
                    "SELECT default_daily_sentence_count FROM language_learning_admin_setting WHERE id='DEFAULT'",
                ),
            )
            assertEquals(
                CurrentSchema.MIGRATION_COUNT.toLong(),
                scalar(connection, "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1"),
            )
        }
    }

    /** 학습자 생성 전후로 사용자 설정 INSERT를 시도한다. 학습자 참조와 1인 1행 제약이 적용되며 부모 삭제가 제한되는지 실제 DB에서 확인한다. */
    @Test
    fun `user settings reference only LL learner and enforce one row per user`() = withScratchDatabase { db ->
        DatabaseFactory(db.settings()).use { }
        db.connect().use { connection ->
            val missingLearner = assertFailsWith<SQLException> { insertUserSetting(connection, 123L) }
            assertTrue(missingLearner.sqlState.orEmpty().startsWith("23"))
            connection.createStatement().use {
                it.executeUpdate(
                    """
                    INSERT INTO language_learning_learner (user_id, created_at, updated_at)
                    VALUES (123, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """.trimIndent(),
                )
            }
            insertUserSetting(connection, 123L)
            val duplicate = assertFailsWith<SQLException> { insertUserSetting(connection, 123L) }
            assertTrue(duplicate.sqlState.orEmpty().startsWith("23"))
            val deleteParent = assertFailsWith<SQLException> {
                connection.createStatement()
                    .use { it.executeUpdate("DELETE FROM language_learning_learner WHERE user_id=123") }
            }
            assertTrue(deleteParent.sqlState.orEmpty().startsWith("23"))
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM language_learning_user_setting WHERE user_id=123").use { row ->
                    assertTrue(row.next())
                    assertNull(row.getString("origin_language"))
                    assertNull(row.getString("learning_language"))
                    assertNull(row.getDate("pending_effective_date"))
                    assertEquals("[\"DICTATION\"]", row.getString("default_listening_task_types"))
                }
            }

            // 쓰기 제약을 실제로 확인한 뒤 JDBC 메타데이터에서도 같은 DB의 참조 대상인지 대조한다.
            connection.metaData.getImportedKeys(db.name, null, "language_learning_user_setting").use { keys ->
                assertTrue(keys.next())
                assertEquals(db.name, keys.getString("PKTABLE_CAT"))
                assertEquals("language_learning_learner", keys.getString("PKTABLE_NAME"))
                assertEquals("user_id", keys.getString("PKCOLUMN_NAME"))
                assertTrue(!keys.next())
            }
        }
    }

    /** 버전 이력이 없는 스키마에 기존 증표를 넣고 기동을 시도한다. 마이그레이션이 거부돼도 기존 값은 그대로 남아 있어야 한다. */
    @Test
    fun `unversioned nonempty DB is refused without baselining or deleting data`() = withScratchDatabase { db ->
        db.connect().use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE preserved_marker (id INT PRIMARY KEY)")
                it.executeUpdate("INSERT INTO preserved_marker VALUES (42)")
            }
        }
        assertFails { DatabaseFactory(db.settings()).use { } }
        db.connect().use { connection ->
            assertEquals(42L, scalar(connection, "SELECT id FROM preserved_marker"))
            assertEquals(
                0L,
                scalar(
                    connection,
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='language_learning_admin_setting'",
                ),
            )
        }
    }

    @Test
    fun `validate mode rejects an empty DB without applying pending migrations`() = withScratchDatabase { db ->
        assertFails { DatabaseFactory(db.settings().copy(migrationMode = MigrationMode.VALIDATE)).use { } }
        db.connect().use { assertEquals(0L, countTables(it)) }
    }

    /** 설정이 가리키는 DB와 테스트 연결이 가리키는 DB를 다르게 둔다. 검사에서 실패할 때 연결한 DB에 마이그레이션 테이블을 만들면 안 된다. */
    @Test
    fun `selected catalog mismatch is rejected before any migration DDL`() = withScratchDatabase { db ->
        val other = db.settings().copy(
            jdbcUrl = db.url.replace(db.name, "translacat_ll"),
            expectedCatalog = "translacat_ll",
        )
        val dataSource = object : javax.sql.DataSource {
            override fun getConnection(): Connection = db.connect()
            override fun getConnection(username: String?, password: String?): Connection = db.connect()
            override fun getLogWriter(): java.io.PrintWriter? = null
            override fun setLogWriter(out: java.io.PrintWriter?) = Unit
            override fun setLoginTimeout(seconds: Int) = Unit
            override fun getLoginTimeout(): Int = 0
            override fun getParentLogger(): java.util.logging.Logger = java.util.logging.Logger.getGlobal()
            override fun <T : Any?> unwrap(iface: Class<T>?): T = throw SQLException("Not a wrapper")
            override fun isWrapperFor(iface: Class<*>?): Boolean = false
        }
        assertFailsWith<IllegalStateException> { DatabaseMigrator.run(dataSource, other) }
        db.connect().use { assertEquals(0L, countTables(it)) }
    }

    /** 마이그레이션을 한 번 적용한 테스트 DB에서 이력의 체크섬 한 개를 바꾼다. 재시작이 거부되고 체크섬과 관리자 기본 행은 그대로 남아 있어야 한다. */
    @Test
    fun `checksum mismatch stops startup without automatic repair`() = withScratchDatabase { db ->
        DatabaseFactory(db.settings()).use { }
        db.connect().use { connection ->
            connection.createStatement().use {
                it.executeUpdate(
                    "UPDATE flyway_schema_history SET checksum=0 WHERE script='V001__create_learner_and_settings.sql'",
                )
            }
        }
        assertFails { DatabaseFactory(db.settings()).use { } }
        db.connect().use { connection ->
            assertEquals(
                0L,
                scalar(
                    connection,
                    "SELECT checksum FROM flyway_schema_history WHERE script='V001__create_learner_and_settings.sql'",
                ),
            )
            assertEquals(1L, count(connection, "language_learning_admin_setting"))
        }
    }

    /** 지정 카탈로그의 JDBC 열 정보와 초기 행을 기존 BE 계약 자료와 대조한다. 불일치 시 테이블·열별로 실패한다. */
    private fun assertSourceColumnsAndSeeds(connection: Connection, catalog: String) {
        val json = checkNotNull(javaClass.getResourceAsStream("/db/be-settings-baseline.json")).bufferedReader()
            .use { Json.parseToJsonElement(it.readText()).jsonObject }
        json.forEach { (table, entry) ->
            val columns = mutableMapOf<String, Pair<Boolean, Int>>()
            connection.metaData.getColumns(catalog, null, table, null).use { metadata ->
                while (metadata.next()) {
                    columns[metadata.getString("COLUMN_NAME")] =
                        (metadata.getInt("NULLABLE") == DatabaseMetaData.columnNullable) to metadata.getInt(
                            "COLUMN_SIZE",
                        )
                }
            }
            entry.jsonObject.getValue("columns").jsonArray.forEach { element ->
                val field = element.jsonObject
                val name = field.getValue("column").jsonPrimitive.content
                val actual = checkNotNull(columns[name]) { "Missing $table.$name" }
                assertEquals(field.getValue("nullable").jsonPrimitive.boolean, actual.first, "$table.$name nullability")
                val type = field.getValue("type").jsonPrimitive.content
                if (type.startsWith("VARCHAR(")) {
                    assertEquals(
                        type.substringAfter('(').substringBefore(')').toInt(), actual.second, "$table.$name length",
                    )
                }
            }
            listOf("created_by", "created_at", "updated_by", "updated_at").forEach { assertTrue(it in columns) }

            // 스키마가 일치한 테이블에서 기본 행을 비교한다. 기준에 기본 행이 없으면 조회하지 않는다.
            val seed = entry.jsonObject.getValue("seed").jsonObject
            if (seed.isNotEmpty()) {
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT * FROM $table WHERE id='DEFAULT'").use { row ->
                        assertTrue(row.next())
                        seed.forEach { (column, value) ->
                            if (value is JsonNull) {
                                assertNull(row.getObject(column))
                            } else {
                                val primitive = value.jsonPrimitive
                                when {
                                    primitive.isString -> assertEquals(
                                        primitive.content, row.getString(column), "$table.$column",
                                    )

                                    primitive.content in setOf("true", "false") -> assertEquals(
                                        primitive.boolean, row.getBoolean(column), "$table.$column",
                                    )

                                    else -> assertEquals(
                                        0,
                                        BigDecimal(primitive.content).compareTo(BigDecimal(row.getString(column))),
                                        "$table.$column",
                                    )
                                }
                            }
                        }
                        assertEquals("SYSTEM", row.getString("created_by"))
                        assertTrue(!row.next())
                    }
                }
            }
        }
    }

    /** 테스트용 고정 기본값으로 해당 학습자 설정 한 행을 삽입한다. 키 제약 실패를 검사할 수 있도록 SQL 예외를 전달한다. */
    private fun insertUserSetting(connection: Connection, userId: Long) {
        connection.prepareStatement(
            """
            INSERT INTO language_learning_user_setting (
                user_id, timezone, daily_sentence_count, daily_speaking_goal_minutes,
                daily_listening_goal_count, default_listening_task_types,
                speaking_voice_id, speaking_playback_speed, created_at, updated_at
            ) VALUES (?, 'Asia/Tokyo', 5, 5, 5, '["DICTATION"]', 'marin', 'NORMAL', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
        """.trimIndent(),
        ).use {
            it.setLong(1, userId)
            it.executeUpdate()
        }
    }

    private fun count(connection: Connection, table: String): Long = scalar(connection, "SELECT COUNT(*) FROM $table")
    private fun countTables(connection: Connection): Long = scalar(
        connection, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()",
    )

    private fun scalar(connection: Connection, sql: String): Long = connection.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
    }

    private data class ScratchDatabase(val name: String, val url: String, val username: String, val password: String) {
        fun connect(): Connection = DriverManager.getConnection(url, username, password)
        fun settings() = DatabaseSettings(
            enabled = true, jdbcUrl = url, username = username, password = password,
            expectedCatalog = name, maximumPoolSize = 2, minimumIdle = 0,
        )
    }

    /** 로컬 DB 서버에서 무작위 임시 카탈로그를 만든 뒤 테스트를 실행한다. 생성이 성공한 경우에만 이 호출에서 만든 카탈로그를 정리한다. */
    private fun withScratchDatabase(action: (ScratchDatabase) -> Unit) {
        val serverUrl = requireNotNull(
            System.getenv("LL_TEST_MYSQL_URL"),
        ) { "Run databaseIntegrationTest with LL_TEST_MYSQL_* variables." }
        val username = requireNotNull(System.getenv("LL_TEST_MYSQL_USERNAME"))
        val password = requireNotNull(System.getenv("LL_TEST_MYSQL_PASSWORD"))
        require(serverUrl.startsWith("jdbc:mysql://")) { "Integration tests require a loopback MySQL URL." }
        val uri = URI(serverUrl.removePrefix("jdbc:"))
        require(uri.host in setOf("localhost", "127.0.0.1", "::1", "[::1]")) {
            "Integration tests may only create databases on loopback MySQL."
        }
        require(uri.path.isNullOrEmpty() || uri.path == "/") {
            "LL_TEST_MYSQL_URL must name the server only, not an existing application database."
        }

        // 기존 DB를 지정한 연결이 배제된 뒤 검증 전용 카탈로그 이름과 대상 URL을 구성한다.
        val name = "translacat_ll_it_" + UUID.randomUUID().toString().replace("-", "")
        check(Regex("translacat_ll_it_[0-9a-f]{32}").matches(name))
        val url = serverUrl.substringBefore('?').trimEnd('/') + "/" + name + (uri.rawQuery?.let { "?$it" } ?: "")
        DatabaseTargetGuard.requireMatchingUrl(url, name)
        val db = ScratchDatabase(name, url, username, password)
        DriverManager.getConnection(serverUrl, username, password).use { admin ->
            // No IF NOT EXISTS: a collision must fail before the finally block can delete anything.
            admin.createStatement().use {
                it.executeUpdate("CREATE DATABASE `$name` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
            }
            var failure: Throwable? = null
            try {
                action(db)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    admin.createStatement().use { it.executeUpdate("DROP DATABASE `$name`") }
                } catch (cleanupError: Throwable) {
                    if (failure != null) failure.addSuppressed(cleanupError) else throw cleanupError
                }
            }
        }
    }
}
