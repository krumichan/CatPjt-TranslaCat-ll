package jp.co.translacat.languagelearning.features.settings.api

import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.settings.api.dto.AdminSettingUpdateRequestDto
import jp.co.translacat.languagelearning.features.settings.api.dto.UserSettingUpdateRequestDto
import jp.co.translacat.languagelearning.features.settings.application.SettingsOperations
import jp.co.translacat.languagelearning.shared.security.INTERNAL_AUTH
import jp.co.translacat.languagelearning.shared.security.InternalAuthorizationException
import jp.co.translacat.languagelearning.shared.security.InternalUserPrincipal

/**
 * Spring BE가 발급한 내부 사용자 JWT로 개인·관리자 설정 조회와 부분 변경을 받는다.
 * 관리 정책은 관리자 권한이 필요하고, 사용자·감사 ID는 본문이 아닌 인증 주체에서 가져온다.
 */
internal fun Route.settingsRoutes(operations: SettingsOperations) {
    authenticate(INTERNAL_AUTH) {
        // 조회는 해당 사용자만 동기화하며 적용일이 지난 예약 승격이 응답에 반영된다.
        get("/internal/v1/language-learning/settings") {
            call.respond(operations.getUser(call.verifiedUser().userId).toResponse())
        }

        // 부분 변경은 인증 주체가 확정된 뒤 역직렬화해 그 사용자의 설정에만 반영한다.
        patch("/internal/v1/language-learning/settings") {
            val user = call.verifiedUser()
            val change = call.receive<UserSettingUpdateRequestDto>().toChange()
            call.respond(operations.updateUser(user.userId, change).toResponse())
        }

        // 공용 정책 조회와 변경에 같은 관리자 경계를 적용하며 변경은 본문 역직렬화보다 먼저 권한을 검사한다.
        get("/internal/v1/admin/language-learning/settings") {
            call.requireAdministrator()
            call.respond(operations.getAdmin().toResponse())
        }

        patch("/internal/v1/admin/language-learning/settings") {
            val user = call.requireAdministrator()
            val change = call.receive<AdminSettingUpdateRequestDto>().toChange()
            call.respond(operations.updateAdmin(user.userId, change).toResponse())
        }
    }
}

private fun ApplicationCall.verifiedUser() = checkNotNull(principal<InternalUserPrincipal>()).user
private fun ApplicationCall.requireAdministrator() = verifiedUser().also {
    if (!it.administrator) throw InternalAuthorizationException()
}
