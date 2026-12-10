package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.config.*
import io.ktor.server.testing.*
import java.util.*
import kotlin.test.*

class InternalApiSettingsLoaderTest {
    @Test
    fun `기본값은 비활성이고 비밀키가 없어도 읽을 수 있다`() = testApplication {
        environment { config = MapApplicationConfig() }
        application { assertFalse(loadInternalApiSettings().enabled) }
        startApplication()
    }

    @Test
    fun `명시적으로 활성화했는데 키가 없으면 기동 단계에서 거부한다`() = testApplication {
        environment { config = MapApplicationConfig("internalApi.enabled" to "true") }
        application { assertFailsWith<IllegalArgumentException> { loadInternalApiSettings() } }
        startApplication()
    }

    /** 활성 내부 API가 환경별 발급자·수신자·TTL 값을 설정 객체에 그대로 반영하는지 검증한다. */
    @Test
    fun `설정값으로 수신자와 유효기간을 읽는다`() = testApplication {
        // 합성 서명 키만 사용하며 실제 환경의 기본 발급자와 다른 이름을 넣는다.
        environment {
            config = MapApplicationConfig(
                "internalApi.enabled" to "true",
                "internalApi.issuer" to "core-local",
                "internalApi.audience" to "ll-local",
                "internalApi.maxTtlSeconds" to "60",
                "internalApi.secretBase64" to Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
            )
        }

        // 시작 시 설정을 읽는 등록 블록을 제공하고 마지막에 앱을 기동하여 이 블록을 실행한다.
        application {
            val value = loadInternalApiSettings();

            assertTrue(value.enabled);
            assertEquals("core-local", value.issuer)
            assertEquals("ll-local", value.audience);
            assertEquals(60L, value.maxTtlSeconds)
        }
        startApplication()
    }
}
