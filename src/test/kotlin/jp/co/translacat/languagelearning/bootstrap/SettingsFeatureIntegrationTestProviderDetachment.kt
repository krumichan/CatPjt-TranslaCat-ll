package jp.co.translacat.languagelearning.bootstrap

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.di.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import jp.co.translacat.languagelearning.module
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionCommand
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelMessage
import jp.co.translacat.languagelearning.shared.ai.ModelTier
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import java.util.Date
import kotlin.test.*

class SettingsFeatureIntegrationTestProviderDetachment {
    private val signingKey = ByteArray(32) { 19 }

    /** 실제 LL 애플리케이션을 켜서 외부 실행 오류와 DB·삭제·인증 경계가 독립적인지 확인한다. */
    @Test
    fun providerAbsenceKeepsTheLanguageLearningApplicationAvailable() = LocalScratchMysql.use { mysql ->
        val db = mysql.settings()
        val root = Files.createTempDirectory(Path.of("build"), "ll-provider-detachment-")
        testApplication {
            environment {
                config = MapApplicationConfig(
                    "database.enabled" to "true", "database.jdbcUrl" to db.jdbcUrl,
                    "database.expectedCatalog" to db.expectedCatalog, "database.username" to db.username,
                    "database.password" to db.password, "database.migrations.mode" to "migrate",
                    "internalApi.enabled" to "true",
                    "internalApi.secretBase64" to Base64.getEncoder().encodeToString(signingKey),
                    "levelTest.enabled" to "true", "levelTest.prefetchEnabled" to "false",
                    "levelTest.audioUploadBaseUrl" to "http://127.0.0.1:8081",
                    "levelTest.audioRoot" to root.resolve("level").toString(),
                    "speaking.enabled" to "true", "speaking.audio.storage" to "local",
                    "speaking.audio.directory" to root.resolve("speaking").toString(),
                    "listening.enabled" to "true", "listening.tts.url" to "https://tts.example.invalid",
                    "practice.enabled" to "true", "writing.enabled" to "true", "overview.enabled" to "true",
                )
            }

            // 실제 모듈과 공용 상태 매핑을 사용한다. 모델 포트를 직접 호출하는 경로는 이 테스트에만 등록한다.
            application {
                module()
                routing {
                    get("/test/model-required") {
                        call.application.dependencies.resolve<ModelExecutionPort>().execute(ModelExecutionCommand(
                            "synthetic", "synthetic", listOf(ModelMessage("user", "synthetic")),
                            ModelTier.NANO, 4, Instant.now().plusSeconds(10),
                        ))
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            // AI/TTS 설정이 없는 상태에서도 보호 경로가 열리고 삭제 준비 상태는 별도 인증을 요구한다.
            assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)
            val listening = "/internal/v1/language-learning/listening/policy"
            assertEquals(HttpStatusCode.Unauthorized, client.get(listening).status)
            assertEquals(HttpStatusCode.OK, client.get(listening) { bearerAuth(token("ll-internal")) }.status)
            val deletion = "/internal/v1/language-learning/accounts/71/deletion/capabilities"
            assertEquals(HttpStatusCode.Unauthorized, client.get(deletion) { bearerAuth(token("ll-internal")) }.status)
            val capable = client.get(deletion) { bearerAuth(token("ll-account-deletion")) }
            assertEquals(HttpStatusCode.OK, capable.status, capable.bodyAsText())

            val required = client.get("/test/model-required")
            assertEquals(HttpStatusCode.ServiceUnavailable, required.status)
            assertContains(required.bodyAsText(), "MODEL_EXECUTION_NOT_CONFIGURED")
            assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)
        }
    }

    /** 호출 용도를 제한한 합성 JWT를 발급해 애플리케이션의 실제 인증 플러그인을 거친다. */
    private fun token(use: String): String {
        val now = Instant.now()
        val builder = JWT.create().withIssuer("translacat-be").withAudience("translacat-ll").withSubject("71")
            .withClaim("service", "translacat-be").withClaim("tokenUse", use)
            .withIssuedAt(Date.from(now)).withExpiresAt(Date.from(now.plusSeconds(60)))
        if (use == "ll-account-deletion") builder.withArrayClaim("scopes", arrayOf("accounts:delete"))
        else builder.withArrayClaim("roles", arrayOf("USER"))
        return builder.sign(Algorithm.HMAC256(signingKey))
    }
}
