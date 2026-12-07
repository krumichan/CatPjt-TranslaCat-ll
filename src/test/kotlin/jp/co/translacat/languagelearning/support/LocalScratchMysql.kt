package jp.co.translacat.languagelearning.support

import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.shared.persistence.DatabaseTargetGuard
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.util.*

internal data class LocalScratchMysql(
    val name: String,
    private val url: String,
    private val username: String,
    private val password: String,
) {
    fun connect(): Connection = DriverManager.getConnection(url, username, password)

    fun settings(poolSize: Int = 4) = DatabaseSettings(
        enabled = true,
        jdbcUrl = url,
        username = username,
        password = password,
        expectedCatalog = name,
        maximumPoolSize = poolSize,
        minimumIdle = 0,
    )

    override fun toString(): String = "LocalScratchMysql(name=$name, credentials=<redacted>)"

    companion object {
        /** 루프백 서버에서 무작위 임시 DB를 만들어 전달한다. 작업 종료 시 이 호출에서 만든 DB만 정리하며, 작업 실패가 있으면 정리 오류를 부가 정보로 남긴다. */
        fun use(action: (LocalScratchMysql) -> Unit) {
            val serverUrl = requireNotNull(System.getenv("LL_TEST_MYSQL_URL")) { "LL_TEST_MYSQL_* 환경변수가 필요합니다." }
            val username = requireNotNull(System.getenv("LL_TEST_MYSQL_USERNAME"))
            val password = requireNotNull(System.getenv("LL_TEST_MYSQL_PASSWORD"))
            require(serverUrl.startsWith("jdbc:mysql://"))
            val uri = URI(serverUrl.removePrefix("jdbc:"))
            require(uri.host in setOf("localhost", "127.0.0.1", "::1", "[::1]")) { "로컬 MySQL만 허용합니다." }
            require(uri.rawUserInfo == null && uri.rawFragment == null)
            require(uri.path.isNullOrEmpty() || uri.path == "/") { "기존 DB가 없는 서버 URL만 허용합니다." }

            // 기존 DB를 가리키지 않는 서버 URL을 확인한 다음 이 호출이 소유할 이름을 결정한다.
            val name = "translacat_ll_it_" + UUID.randomUUID().toString().replace("-", "")
            check(Regex("translacat_ll_it_[0-9a-f]{32}").matches(name))
            val url = serverUrl.substringBefore('?').trimEnd('/') + "/" + name + (uri.rawQuery?.let { "?$it" } ?: "")
            DatabaseTargetGuard.requireMatchingUrl(url, name)
            DriverManager.getConnection(serverUrl, username, password).use { admin ->
                admin.createStatement().use {
                    it.executeUpdate("CREATE DATABASE `$name` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
                }

                // DB 생성 성공 뒤에만 정리 범위에 들어가며 기존 작업 예외를 보존한다.
                var original: Throwable? = null
                try {
                    action(LocalScratchMysql(name, url, username, password))
                } catch (failure: Throwable) {
                    original = failure
                    throw failure
                } finally {
                    try {
                        admin.createStatement().use { it.executeUpdate("DROP DATABASE `$name`") }
                    } catch (cleanup: Throwable) {
                        if (original != null) original.addSuppressed(cleanup) else throw cleanup
                    }
                }
            }
        }
    }
}
