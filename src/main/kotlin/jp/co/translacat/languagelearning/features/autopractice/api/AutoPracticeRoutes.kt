package jp.co.translacat.languagelearning.features.autopractice.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticeService
import jp.co.translacat.languagelearning.features.autopractice.domain.AutoPracticeArea
import jp.co.translacat.languagelearning.features.autopractice.domain.AutoPracticePlanInput
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.security.INTERNAL_AUTH
import jp.co.translacat.languagelearning.shared.security.InternalUserPrincipal
import kotlinx.serialization.Serializable

@Serializable
internal data class AutoPracticeLimitsRequest(val limits: Map<AutoPracticeArea, Int>)

@Serializable
internal data class AutoPracticeSessionResponse(val sessionId: Long)

/** 내부 인증 사용자의 준비 목록·수동 요청·예약 재시도·플랜 관리 경로를 등록한다. 사용자 작업의 소유자는 인증 주체에서 확인하고 상한 조회·수정은 관리자에게 제한한다. */
internal fun Route.autoPracticeRoutes(service: AutoPracticeService) {
    authenticate(INTERNAL_AUTH) {
        route("/internal/v1/language-learning/auto-practice") {
            get {
                call.respond(service.workspace(call.owner().user.userId))
            }
            post("/manual") {
                call.respond(service.prepareManually(call.owner().user.userId))
            }

            // 회차 식별자를 먼저 확인해 잘못된 요청으로 예약 재시도 상태를 변경하지 않는다.
            post("/jobs/{id}/retry") {
                val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 } ?: run {
                    call.respond(HttpStatusCode.NotFound, InternalApiError("SESSION_NOT_FOUND", "회차를 찾을 수 없습니다."))
                    return@post
                }
                service.retryReservation(call.owner().user.userId, id)
                call.respond(HttpStatusCode.NoContent)
            }
            post("/jobs/{id}/start") {
                val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 } ?: run {
                    call.respond(HttpStatusCode.NotFound, InternalApiError("SESSION_NOT_FOUND", "회차를 찾을 수 없습니다."))
                    return@post
                }
                call.respond(AutoPracticeSessionResponse(service.startPreparedSpeaking(call.owner().user.userId, id)))
            }

            // 실행 중 회차와 별도로 플랜 편집 요청을 처리하고, 모두 같은 인증 소유자 ID를 사용한다.
            post("/plans") {
                call.respond(service.save(call.owner().user.userId, null, call.receive<AutoPracticePlanInput>()))
            }
            put("/plans/{id}") {
                call.respond(service.save(
                    call.owner().user.userId, checkNotNull(call.parameters["id"]), call.receive<AutoPracticePlanInput>(),
                ))
            }
            delete("/plans/{id}") {
                service.delete(call.owner().user.userId, checkNotNull(call.parameters["id"]))
                call.respond(HttpStatusCode.NoContent)
            }

            // 관리자 경계는 사용자 ID나 요청 본문의 역할 대신 검증된 서비스 JWT를 사용한다.
            get("/admin/limits") {
                if (!call.requireAdmin()) return@get
                call.respond(AutoPracticeLimitsRequest(service.limits()))
            }
            put("/admin/limits") {
                if (!call.requireAdmin()) return@put
                val values = call.receive<AutoPracticeLimitsRequest>()
                call.respond(AutoPracticeLimitsRequest(service.updateLimits(values.limits)))
            }
        }
    }
}

private fun ApplicationCall.owner(): InternalUserPrincipal = checkNotNull(principal<InternalUserPrincipal>())

/** 관리자 요청이 아니면 변경 경로에 도달하기 전에 종료한다. */
private suspend fun ApplicationCall.requireAdmin(): Boolean {
    if (owner().user.administrator) return true
    respond(HttpStatusCode.Forbidden, InternalApiError("INTERNAL_ADMIN_REQUIRED", "관리자 권한이 필요합니다."))
    return false
}
