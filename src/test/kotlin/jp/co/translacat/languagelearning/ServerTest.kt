package jp.co.translacat.languagelearning

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerTest {

    /** 테스트 설정으로 Ktor 서버를 구성한 뒤 헬스 엔드포인트가 200과 서비스 고유 상태를 반환하는지 확인한다. */
    @Test
    fun `health endpoint returns service status`() = testApplication {
        // 기본 설정을 로드한 뒤 테스트 설정을 적용해 실제 헬스 라우트를 초기화한다.
        configure(
            "application.yaml",
            "application-test.yaml",
        )

        val response = client.get("/health")


        // HTTP 성공을 확인한 뒤 상태와 고유 서비스 이름으로 응답한 애플리케이션을 검증한다.
        assertEquals(HttpStatusCode.OK, response.status)

        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject

        assertEquals(
            "UP",
            body["status"]?.jsonPrimitive?.content,
        )

        assertEquals(
            "translacat-language-learning",
            body["service"]?.jsonPrimitive?.content,
        )
    }
}
