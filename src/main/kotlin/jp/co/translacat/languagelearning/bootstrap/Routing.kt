package jp.co.translacat.languagelearning.bootstrap

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.plugins.di.*
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 공개 상태 확인 경로를 등록한다. /health는 프로세스가 응답함을, /health/ready는 DB가 활성화되어 실제로 요청을 받을 수 있는지를 반환한다. */
fun Application.configureRouting() {
    routing {

        // 준비 검사에서만 DB 의존성을 확인한다. 프로세스 상태 확인과 저장소 장애를 구분할 수 있다.
        get("/health/ready") {
            val settings = dependencies.resolve<DatabaseSettings>()
            val ready = if (settings.enabled) {
                val database = dependencies.resolve<DatabaseFactory>()
                withContext(Dispatchers.IO) { database.isReady() }
            } else false
            call.respond(
                if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
                mapOf("status" to if (ready) "READY" else "NOT_READY"),
            )
        }
        get("/health") {
            call.respond(
                status = HttpStatusCode.OK,
                message = mapOf(
                    "status" to "UP",
                    "service" to "translacat-language-learning",
                ),
            )
        }
    }
}
