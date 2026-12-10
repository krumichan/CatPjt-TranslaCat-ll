package jp.co.translacat.languagelearning.shared.persistence

/** Application settings. Passwords and JDBC URLs must not appear in toString/log output. */
data class DatabaseSettings(
    val enabled: Boolean,
    val jdbcUrl: String,
    val driverClassName: String = "com.mysql.cj.jdbc.Driver",
    val username: String,
    val password: String,
    val maximumPoolSize: Int = 10,
    val minimumIdle: Int = 2,
    val connectionTimeoutMs: Long = 5_000,
    val expectedCatalog: String = "translacat_ll",
    val migrationMode: MigrationMode = MigrationMode.MIGRATE,
) {
    /**
     * 연결 생성 전에 DB 활성화, 대상 카탈로그, 자격 증명과 연결 풀 경계를 확인한다.
     * 잘못된 설정은 연결을 열기 전에 오류로 처리한다.
     */
    fun validateForConnection() {
        // 비활성 환경은 즉시 중단한다. 켜진 환경은 먼저 JDBC URL이 지정 카탈로그만 가리키는지 확인한다.
        require(enabled) { "Database persistence is disabled; no connection may be created." }
        DatabaseTargetGuard.requireMatchingUrl(jdbcUrl, expectedCatalog)

        // 대상이 확정된 뒤 자격 증명과 지원 드라이버를 확인하며 비밀번호 값을 오류에 넣지 않는다.
        require(username.isNotBlank() && username != "not-configured") {
            "database.username must be configured when database.enabled=true."
        }
        require(password.isNotEmpty() && password != "not-configured") {
            "database.password must be configured when database.enabled=true."
        }
        require(driverClassName == "com.mysql.cj.jdbc.Driver") {
            "Only the MySQL Connector/J driver is supported by this database foundation."
        }

        // 풀의 최대값을 먼저 검증해야 idle 허용 범위를 만들 수 있다.
        require(maximumPoolSize > 0) { "database.maximumPoolSize must be greater than 0." }
        require(minimumIdle in 0..maximumPoolSize) {
            "database.minimumIdle must be between 0 and database.maximumPoolSize."
        }
        require(connectionTimeoutMs >= 250) {
            "database.connectionTimeoutMs must be at least 250 milliseconds."
        }
    }

    override fun toString(): String =
        "DatabaseSettings(enabled=$enabled, expectedCatalog=$expectedCatalog, " +
            "migrationMode=$migrationMode, maximumPoolSize=$maximumPoolSize, " +
            "minimumIdle=$minimumIdle, connectionTimeoutMs=$connectionTimeoutMs, credentials=<redacted>)"
}
