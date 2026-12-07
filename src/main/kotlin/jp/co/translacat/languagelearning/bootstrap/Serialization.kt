package jp.co.translacat.languagelearning.bootstrap

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import kotlinx.serialization.json.Json

/** Ktor에서 사용하는 JSON 직렬화 계약을 등록한다. 기본값과 명시적 null을 보존하며 알려지지 않은 필드와 비표준 값은 받지 않는다. */
fun Application.configureSerialization() {
    install(ContentNegotiation) {

        // 요청·응답이 같은 옵션을 받도록 공통 변환기를 설치한다. 각 라우트의 직렬화 설정이 엇갈리지 않게 한다.
        json(
            Json {
                encodeDefaults = true
                explicitNulls = true
                ignoreUnknownKeys = false
                isLenient = false
                allowSpecialFloatingPointValues = false
            },
        )
    }
}
