package jp.co.translacat.languagelearning.shared.persistence

import org.flywaydb.core.Flyway
import javax.sql.DataSource

/** 버전이 있는 SQL migration만 LL 스키마를 변경할 수 있다. */
internal object DatabaseMigrator {
    /** 현재 연결이 지정한 LL DB인지 확인한 뒤 모드에 따라 마이그레이션을 적용하거나 검증한다. 미적용이나 잘못된 상태를 거부하고 적용 개수와 현재 스키마를 반환한다. */
    fun run(dataSource: DataSource, settings: DatabaseSettings): DatabaseMigrationReport {
        settings.validateForConnection()

        // 설정 검증 뒤 서버가 실제로 선택한 DB까지 확인한다. 체크에 실패하면 어떤 마이그레이션도 실행하지 않는다.
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT DATABASE()").use { result ->
                    check(result.next()) { "Unable to determine the selected database." }
                    DatabaseTargetGuard.requireSelectedCatalog(result.getString(1), settings.expectedCatalog)
                }
            }
        }

        val flyway = configuredFlyway(dataSource, settings.expectedCatalog)
        check(flyway.info().all().isNotEmpty()) {
            "No LL migrations were found. Check that db/migration is packaged in the application."
        }

        // 읽기 검증과 적용 모드를 구분한다. 두 모드 모두 남은 마이그레이션이 없는지 마지막에 검사한다.
        val executed = when (settings.migrationMode) {
            MigrationMode.MIGRATE -> flyway.migrate().migrationsExecuted
            MigrationMode.VALIDATE -> 0
        }
        // VALIDATE에서도 미적용 버전은 거부한다. Flyway validate 호출만으로 기동을 허용하지 않는다.
        flyway.validate()
        val info = flyway.info()
        check(info.pending().isEmpty()) {
            "Pending LL migrations remain. Run the approved migration step before using validate mode."
        }
        val current = checkNotNull(info.current()?.version) {
            "The LL schema has no applied version. An empty database is not ready in validate mode."
        }
        return DatabaseMigrationReport(settings.migrationMode, current.toString(), executed)
    }

    /** 허용된 카탈로그를 대상으로 LL 리소스만 읽는 Flyway를 구성한다. 자동 스키마 생성·clean·baseline을 금지하고 버전 차이를 검증한다. */
    internal fun configuredFlyway(dataSource: DataSource, catalog: String): Flyway {
        DatabaseTargetGuard.requireAllowedCatalog(catalog)
        return Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .defaultSchema(catalog)
            .schemas(catalog)
            .createSchemas(false)
            .cleanDisabled(true)
            .baselineOnMigrate(false)
            .validateOnMigrate(true)
            .validateMigrationNaming(true)
            .failOnMissingLocations(true)
            .outOfOrder(false)
            // 현재 코드보다 앞선 DB 버전도 검사에서 무시하지 않도록 기본 ignore 패턴을 비운다.
            .ignoreMigrationPatterns(*emptyArray<String>())
            .placeholderReplacement(false)
            .connectRetries(0)
            .load()
    }
}
