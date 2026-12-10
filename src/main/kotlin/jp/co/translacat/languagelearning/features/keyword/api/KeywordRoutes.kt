package jp.co.translacat.languagelearning.features.keyword.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.keyword.api.dto.*
import jp.co.translacat.languagelearning.features.keyword.application.KeywordLearningFacts
import jp.co.translacat.languagelearning.features.keyword.application.KeywordOperations
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.security.InternalAuthorizationException
import jp.co.translacat.languagelearning.shared.security.KEYWORD_AUTH
import jp.co.translacat.languagelearning.shared.security.KeywordPrincipal
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * 내부 인증이 확인한 사용자로 개인 키워드 CRUD·선택·후보 조회를 등록한다. 시스템 관리에는 관리자 권한이 필요하다.
 * 후보 조회는 ISO 학습일을 받으며 날짜 형식 오류는 SETTING_INVALID로 처리한다.
 */
internal fun Route.keywordRoutes(operations: KeywordOperations, facts: KeywordLearningFacts) {
    authenticate(KEYWORD_AUTH) {
        // 사용자를 먼저 확정하고 학습 시작 여부를 넘겨 활성값과 다음 학습일 예약을 서비스에서 구분하게 한다.
        route("/internal/v1/language-learning/keywords") {
            get {
                val caller = call.caller()
                call.respond(
                    operations.list(
                        caller.user.userId,
                        facts.hasStartedLearning(caller.user.userId),
                        call.request.header("X-TranslaCat-Locale"),
                    ).toResponse(),
                )
            }

            post("/custom") {
                val caller = call.caller()
                val request = call.receive<KeywordCreateRequestDto>()
                call.respond(
                    HttpStatusCode.Created,
                    operations.createCustom(
                        caller.user.userId,
                        facts.hasStartedLearning(caller.user.userId),
                        request.toChange(),
                    ).toResponse(),
                )
            }

            patch("/custom/{keywordId}") {
                val caller = call.caller()
                val id = call.keywordId()
                val request = call.receive<KeywordUpdateRequestDto>()
                call.respond(
                    operations.updateCustom(
                        caller.user.userId,
                        facts.hasStartedLearning(caller.user.userId),
                        id,
                        request.toChange(),
                    ).toResponse(),
                )
            }

            delete("/custom/{keywordId}") {
                val caller = call.caller()
                operations.deleteCustom(
                    caller.user.userId,
                    facts.hasStartedLearning(caller.user.userId),
                    call.keywordId(),
                )
                call.respond(true)
            }

            put("/system/{keywordId}/selection") {
                val caller = call.caller()
                val id = call.keywordId()
                val request = call.receive<SystemKeywordSelectionRequestDto>()
                call.respond(
                    operations.selectSystem(
                        caller.user.userId,
                        facts.hasStartedLearning(caller.user.userId),
                        id,
                        request.selected,
                    ).toResponse(),
                )
            }

            // 날짜를 파싱한 뒤 학습 상태를 조회해 잘못된 날짜로 후보 계산이 시작되지 않게 한다.
            get("/candidates") {
                val caller = call.caller()
                val date = try {
                    LocalDate.parse(call.request.queryParameters["learningDate"] ?: "")
                } catch (_: DateTimeParseException) {
                    throw LearningBusinessException("SETTING_INVALID", "학습 날짜를 확인해 주세요.")
                }
                call.respond(
                    KeywordCandidatesDto(
                        operations.candidates(
                            caller.user.userId,
                            facts.hasStartedLearning(caller.user.userId),
                            date,
                        ).map { it.toResponse() },
                    ),
                )
            }
        }

        // 공용 카탈로그는 개인 키워드와 다른 권한 경계다. ID와 본문은 관리자 확인이 끝난 뒤 해석한다.
        route("/internal/v1/admin/language-learning/system-keywords") {
            get {
                call.administrator()
                call.respond(operations.listSystem().map { it.toResponse() })
            }

            post {
                val caller = call.administrator()
                val request = call.receive<KeywordCreateRequestDto>()
                call.respond(
                    HttpStatusCode.Created,
                    operations.createSystem(caller.user.userId, request.toChange()).toResponse(),
                )
            }

            patch("/{keywordId}") {
                val caller = call.administrator()
                val id = call.keywordId()
                val request = call.receive<KeywordUpdateRequestDto>()
                call.respond(operations.updateSystem(caller.user.userId, id, request.toChange()).toResponse())
            }
        }
    }
}

private fun ApplicationCall.caller() = checkNotNull(principal<KeywordPrincipal>())
private fun ApplicationCall.administrator() =
    caller().also { if (!it.user.administrator) throw InternalAuthorizationException() }

private fun ApplicationCall.keywordId(): Long =
    parameters["keywordId"]?.toLongOrNull()?.takeIf { it > 0 } ?: throw LearningBusinessException(
        "KEYWORD_NOT_FOUND", "Keyword를 찾을 수 없습니다.",
    )
