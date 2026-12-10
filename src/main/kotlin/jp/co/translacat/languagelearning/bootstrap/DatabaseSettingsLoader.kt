package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.config.*
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.shared.persistence.MigrationMode

fun Application.loadDatabaseSettings(): DatabaseSettings = loadDatabaseSettings(environment.config)

/**
 * 환경 설정을 DB 연결용 값으로 읽고 활성 상태에서는 허용 카탈로그와 풀 범위를 검증한다.
 * 누락되거나 형식이 잘못된 필드는 시작 단계에서 오류로 처리한다.
 */
internal fun loadDatabaseSettings(config: ApplicationConfig): DatabaseSettings {
    val enabled = config.requiredValue("database.enabled").toBooleanStrictOrNull()
        ?: throw IllegalArgumentException("database.enabled must be 'true' or 'false'.")

    // DB를 사용하지 않는 테스트에서는 다른 DB 속성까지 파싱하거나 연결하지 않는다.
    if (!enabled) {
        return DatabaseSettings(enabled = false, jdbcUrl = "", username = "", password = "")
    }


    // 연결을 사용하겠다고 명시된 경우에만 필수 인증·대상 값을 읽고, 변환 직후 연결 전 검사를 실행한다.
    return DatabaseSettings(
        enabled = true,
        jdbcUrl = config.requiredValue("database.jdbcUrl"),
        username = config.requiredValue("database.username"),
        password = config.requiredValue("database.password"),
        maximumPoolSize = config.optionalInt("database.maximumPoolSize", 10),
        minimumIdle = config.optionalInt("database.minimumIdle", 2),
        connectionTimeoutMs = config.optionalLong("database.connectionTimeoutMs", 5_000),
        expectedCatalog = config.propertyOrNull("database.expectedCatalog")?.getString() ?: "translacat_ll",
        migrationMode = MigrationMode.parse(
            config.propertyOrNull("database.migrations.mode")?.getString() ?: "migrate",
        ),
    ).also { it.validateForConnection() }
}

private fun ApplicationConfig.requiredValue(path: String): String = propertyOrNull(path)?.getString()
    ?: throw IllegalArgumentException("Missing configuration: $path. Load an environment-specific YAML file.")

private fun ApplicationConfig.optionalInt(path: String, default: Int): Int {
    val value = propertyOrNull(path)?.getString() ?: return default
    return value.toIntOrNull() ?: throw IllegalArgumentException("$path must be an integer.")
}

private fun ApplicationConfig.optionalLong(path: String, default: Long): Long {
    val value = propertyOrNull(path)?.getString() ?: return default
    return value.toLongOrNull() ?: throw IllegalArgumentException("$path must be an integer.")
}
