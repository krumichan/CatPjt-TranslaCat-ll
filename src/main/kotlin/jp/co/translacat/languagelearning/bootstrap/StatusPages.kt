package jp.co.translacat.languagelearning.bootstrap

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import jp.co.translacat.languagelearning.features.learner.domain.exception.LearnerUnavailableException
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.settings.domain.exception.SettingsPolicyNotInitializedException
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.ai.ProviderNotConfigured
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.identity.InvalidLearningPublicId
import jp.co.translacat.languagelearning.shared.security.InternalAuthorizationException
import jp.co.translacat.languagelearning.features.webaiplan.domain.model.WebAiException
import kotlinx.coroutines.CancellationException

/** Ktor 예외 응답을 공통 오류 계약으로 매핑한다. 업무·인증·요청 오류는 안정적 상태와 코드로 응답하며 처리되지 않은 실패는 공통 경계에서 기록한다. */
fun Application.configureStatusPages() {
    val logger = environment.log


    // 보존할 상태가 있는 예외부터 매핑한다. 마지막 공통 처리는 취소를 전파하고 처리하지 못한 오류만 일반 실패로 응답한다.
    install(StatusPages) {
        exception<ProviderNotConfigured> { call, cause ->
            call.respond(HttpStatusCode.ServiceUnavailable, InternalApiError(cause.code, "외부 실행 설정을 확인해 주세요."))
        }

        exception<WebAiException> { call, cause ->
            call.respond(HttpStatusCode.fromValue(cause.status), InternalApiError(cause.code, cause.message))
        }
        exception<InvalidLearningPublicId> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                InternalApiError(
                    "LEARNING_ID_INVALID", "학습 식별자를 확인해 주세요.",
                ),
            )
        }

        exception<LevelTestException> { call, cause ->
            call.respond(
                HttpStatusCode.fromValue(cause.httpStatus),
                InternalApiError(cause.code, cause.message ?: "레벨 테스트 요청을 확인해 주세요."),
            )
        }

        exception<LearningBusinessException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                InternalApiError(
                    cause.code,
                    cause.message ?: "설정값을 확인해 주세요.",
                ),
            )
        }

        exception<InternalAuthorizationException> { call, _ ->
            call.respond(
                HttpStatusCode.Forbidden,
                InternalApiError(
                    "INTERNAL_ADMIN_REQUIRED",
                    "관리자 권한이 필요합니다.",
                ),
            )
        }

        exception<LearnerUnavailableException> { call, _ ->
            call.respond(
                HttpStatusCode.Forbidden,
                InternalApiError(
                    "LEARNER_UNAVAILABLE",
                    "이 학습자는 현재 이용할 수 없습니다.",
                ),
            )
        }

        exception<SettingsPolicyNotInitializedException> { call, _ ->
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                InternalApiError(
                    "SETTINGS_POLICY_UNAVAILABLE",
                    "필수 학습 설정을 확인해 주세요.",
                ),
            )
        }

        exception<BadRequestException> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                InternalApiError(
                    "INVALID_REQUEST",
                    "요청 JSON 형식과 필드 값을 확인해 주세요.",
                ),
            )
        }

        exception<ContentTransformationException> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                InternalApiError(
                    "INVALID_REQUEST",
                    "Content-Type과 요청 형식을 확인해 주세요.",
                ),
            )
        }

        exception<Throwable> { call, cause ->
            if (cause is CancellationException) {
                throw cause
            }

            // SQL, 토큰, 연결 문자열, 사용자 본문 등 민감한 원문을 로그와 응답에 노출하지 않는다.
            val source = cause.stackTrace.firstOrNull {
                it.className.startsWith("jp.co.translacat.languagelearning")
            }
            logger.error(
                "Unhandled settings request failure. type={} source={} line={}",
                cause.javaClass.name,
                source?.className?.substringAfterLast('.'),
                source?.lineNumber,
            )

            call.respond(
                HttpStatusCode.InternalServerError,
                InternalApiError(
                    "INTERNAL_ERROR",
                    "요청 처리 중 오류가 발생했습니다.",
                ),
            )
        }
    }
}
