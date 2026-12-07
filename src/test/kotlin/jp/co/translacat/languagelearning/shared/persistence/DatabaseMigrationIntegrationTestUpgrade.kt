package jp.co.translacat.languagelearning.shared.persistence

import jp.co.translacat.languagelearning.support.CurrentSchema
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import org.flywaydb.core.Flyway
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DatabaseMigrationIntegrationTestUpgrade {
    private val preservedTables = listOf(
        "language_learning_learner", "language_learning_admin_setting", "language_learning_custom_keyword",
        "language_learning_level_test_session", "language_learning_level_test_baseline",
        "language_learning_profile", "language_learning_result_stream", "language_learning_result_event",
    )

    /** V036 설정에 현재·예약 언어와 감사 시각을 넣고 최신 버전으로 이행한다. 설명 언어만 기존 원문 값으로 초기화하고 다른 값은 보존해야 한다. */
    @Test
    fun `V037은 기존 원문 언어를 설명 언어로 보존하고 다른 활성 및 예약값을 유지한다`() =
        LocalScratchMysql.use { db ->
            // 준비: V036의 합성 설정을 만들고 활성·예약 언어와 감사 시각을 기록한다.
            val settings = db.settings()
            val initial = Flyway.configure().dataSource(settings.jdbcUrl, settings.username, settings.password)
                .locations("classpath:db/migration").defaultSchema(db.name).schemas(db.name)
                .createSchemas(false).cleanDisabled(true).baselineOnMigrate(false).target("036").load().migrate()
            db.connect().use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        """INSERT INTO language_learning_learner(user_id,created_at,updated_at)
                            VALUES(782,'2026-09-20 01:00:00','2026-09-20 01:00:00')""",
                    )
                    statement.executeUpdate(
                        """INSERT INTO language_learning_user_setting
                            (user_id,origin_language,learning_language,timezone,daily_sentence_count,
                            daily_speaking_goal_minutes,daily_listening_goal_count,default_listening_task_types,
                            speaking_voice_id,speaking_playback_speed,pending_origin_language,pending_learning_language,
                            pending_effective_date,created_at,updated_at)
                            VALUES(782,'ko','ja','Asia/Tokyo',5,5,5,'["DICTATION"]','marin','NORMAL',
                            'en','fr','2026-09-25','2026-09-20 01:00:00','2026-09-20 01:10:00')""",
                    )
                }
            }

            // 실행: V036 뒤의 실제 추가 migration을 최신 버전까지 적용한다.
            DatabaseFactory(settings).use { factory ->
                assertEquals(CurrentSchema.VERSION, factory.migrationReport.schemaVersion.toInt())
                assertEquals(CurrentSchema.MIGRATION_COUNT - initial.migrationsExecuted, factory.migrationReport.migrationsExecuted)
            }

            // 검증: 설명 언어만 기존 원문 언어로 초기화하고 기존 열과 예약값은 그대로 둔다.
            db.connect().use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT * FROM language_learning_user_setting WHERE user_id=782").use { row ->
                        assertTrue(row.next())
                        assertEquals("ko", row.getString("feedback_language"))
                        assertNull(row.getString("pending_feedback_language"))
                        assertEquals("ko", row.getString("origin_language"))
                        assertEquals("ja", row.getString("learning_language"))
                        assertEquals("en", row.getString("pending_origin_language"))
                        assertEquals("fr", row.getString("pending_learning_language"))
                        assertEquals("2026-09-25", row.getDate("pending_effective_date").toString())
                        assertEquals("2026-09-20 01:10:00.0", row.getTimestamp("updated_at").toString())
                    }
                }
            }
        }

    /** V008에 합성 설정·학습·원장 자료를 만들고 최신 마이그레이션과 검증 모드를 실행한다. 기존 행을 보존하고 언어별 성장 프로필이 별도로 초기화되는지 확인한다. */
    @Test
    fun `기존 V008 설정 키워드 레벨 성장 원장을 최신 버전과 재시작에서 그대로 보존한다`() = LocalScratchMysql.use { db ->
        // 준비: 일반 데이터를 복사하지 않고 원래 LL 스키마에 합성 완료 자료를 만든다.
        val settings = db.settings()
        val initial = Flyway.configure().dataSource(settings.jdbcUrl, settings.username, settings.password)
            .locations("classpath:db/migration").defaultSchema(db.name).schemas(db.name)
            .createSchemas(false).cleanDisabled(true).baselineOnMigrate(false).target("008").load().migrate()
        assertEquals(8, initial.migrationsExecuted)
        db.connect().use { connection -> seed(connection) }
        val before = db.connect().use { snapshot(it) }

        // 실행: 실제 MySQL에서 새 migration을 모두 적용한 뒤 VALIDATE 모드로 다시 연다.
        DatabaseFactory(settings).use { factory ->
            assertEquals(CurrentSchema.VERSION, factory.migrationReport.schemaVersion.toInt())
            assertEquals(CurrentSchema.MIGRATION_COUNT - 8, factory.migrationReport.migrationsExecuted)
        }
        DatabaseFactory(settings.copy(migrationMode = MigrationMode.VALIDATE)).use { factory ->
            assertEquals(0, factory.migrationReport.migrationsExecuted)
        }

        // 검증: 기존 행의 모든 컬럼·식별자·날짜·원문 JSON과 stream sequence가 동일하다.
        val after = db.connect().use { snapshot(it) }
        val profileTable = "language_learning_profile"
        assertEquals(before.filterKeys { it != profileTable }, after.filterKeys { it != profileTable })
        val originalProfile = before.getValue(profileTable)
        val migratedProfile = after.getValue(profileTable)
        assertEquals(originalProfile.columns + "language_scope", migratedProfile.columns)
        val scopeIndex = migratedProfile.columns.indexOf("language_scope")
        val preservedRows = migratedProfile.rows.filter { it[scopeIndex] == "" }.map { row ->
            originalProfile.columns.map { column -> row[migratedProfile.columns.indexOf(column)] }
        }
        assertEquals(originalProfile.rows, preservedRows)
        assertEquals(originalProfile.rows.size + 1, migratedProfile.rows.size)

        // 새 언어 프로필은 완료 원본의 기준점만 이어받고 기존 누적 성장과 분리된다.
        db.connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM $profileTable WHERE user_id=781 AND language_scope<>''").use { row ->
                    assertTrue(row.next())
                    assertEquals("2:ko2:en", row.getString("language_scope"))
                    assertEquals("CALIBRATING", row.getString("state"))
                    assertEquals(60, row.getInt("base_level_score"))
                    assertEquals(0, row.getInt("evaluation_count"))
                    assertEquals(0.0, row.getDouble("confidence"))
                    assertNull(row.getObject("grammar_score"))
                    assertEquals("{}", row.getString("additional_signals_json"))
                    assertEquals("00000000-0000-0000-0000-000000000781", row.getString("baseline_completion_id"))
                    assertFalse(row.next())
                }
            }
        }
    }

    /** V008 임시 DB에서 기존 데이터를 대표할 합성 설정·키워드·레벨·프로필·원장 행을 참조 순서대로 삽입한다. */
    private fun seed(connection: Connection) {
        val statements = listOf(
            """INSERT INTO language_learning_learner(user_id,created_at,updated_at)
                VALUES(781,'2026-09-20 01:00:00.123456','2026-09-20 01:00:00.123456')""",
            "UPDATE language_learning_admin_setting SET default_daily_sentence_count=7 WHERE id='DEFAULT'",
            """INSERT INTO language_learning_custom_keyword
                (user_id,text,normalized_text,keyword_type,canonical_key,active,available_from,pending_parent_changed,created_at,updated_at)
                VALUES(781,'Synthetic preserved','synthetic preserved','VOCABULARY','synthetic-preserved',1,
                '2026-09-20',0,'2026-09-20 01:00:00.123456','2026-09-20 01:00:00.123456')""",
            """INSERT INTO language_learning_level_test_session
                (id,session_uid,user_id,session_type,status,origin_language,learning_language,timezone,
                current_question_number,current_complexity_band,base_level_score,proficiency_band,domain_scores_json,
                started_at,last_activity_at,completed_at,completed_date,idempotency_key)
                VALUES(1,'00000000-0000-0000-0000-000000000781',781,'INITIAL','COMPLETED','ko','en','Asia/Seoul',
                20,3,60,'INTERMEDIATE','{}','2026-09-20 01:00:00','2026-09-20 01:10:00','2026-09-20 01:10:00',
                '2026-09-20','synthetic-preserved-level')""",
            """INSERT INTO language_learning_level_test_baseline
                (user_id,session_id,completion_id,session_type,base_level_score,proficiency_band,completed_date,started_at,completed_at)
                VALUES(781,1,'00000000-0000-0000-0000-000000000782','INITIAL',60,'INTERMEDIATE',
                '2026-09-20','2026-09-20 01:00:00','2026-09-20 01:10:00')""",
            """INSERT INTO language_learning_profile
                (user_id,profile_version,state,base_level_score,evaluation_count,confidence,trend,additional_signals_json,
                baseline_completion_id,baseline_completed_at,created_at,updated_at,created_by,updated_by)
                VALUES(781,'v1','ACTIVE',60,2,0.75,'STABLE','{"synthetic":true}',
                '00000000-0000-0000-0000-000000000782','2026-09-20 01:10:00',
                '2026-09-20 01:00:00','2026-09-20 01:10:00','synthetic','synthetic')""",
            """INSERT INTO language_learning_result_stream(source_instance_id,user_id,last_sequence)
                VALUES('00000000-0000-0000-0000-000000000783',781,1)""",
            """INSERT INTO language_learning_result_event
                (event_id,schema_version,source_instance_id,user_id,stream_sequence,kind,reference_id,occurred_at,
                payload_json,payload_sha256,aggregation_eligible,received_at)
                VALUES('00000000-0000-0000-0000-000000000784',1,'00000000-0000-0000-0000-000000000783',
                781,1,'SPEAKING_INSUFFICIENT','synthetic-781','2026-09-20T01:10:00Z',
                '{"synthetic":true}',SHA2('{"synthetic":true}',256),0,'2026-09-20 01:10:00.123456')""",
        )
        connection.createStatement().use { statement -> statements.forEach { statement.executeUpdate(it) } }
    }

    private data class TableSnapshot(val columns: List<String>, val rows: List<List<String?>>)

    /** 보존 대상 테이블의 열 순서와 각 행의 문자열 값을 읽는다. 같은 기준 정렬로 이행 전후를 대조한다. */
    private fun snapshot(connection: Connection): Map<String, TableSnapshot> =
        preservedTables.associateWith { table ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM $table ORDER BY 1").use { rows ->
                    val columns = (1..rows.metaData.columnCount).map { rows.metaData.getColumnName(it) }
                    val values = buildList {
                        while (rows.next()) add((1..rows.metaData.columnCount).map { rows.getString(it) })
                    }
                    TableSnapshot(columns, values)
                }
            }
        }
}
