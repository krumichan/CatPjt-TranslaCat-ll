package jp.co.translacat.languagelearning.features.overview.api

import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.overview.application.LearningEvidenceQuery
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.security.INTERNAL_AUTH
import jp.co.translacat.languagelearning.shared.security.InternalUserPrincipal
import java.time.LocalDate

/** 본인 학습 근거 조회 경로를 등록한다. 인가된 사용자만 사용할 수 있으며 필수 날짜, 중복 필드와 허용 조회 조건을 검사하고 저장 결과 페이지를 응답한다. */
internal fun Route.learningEvidenceRoutes(query: LearningEvidenceQuery) {
    authenticate(INTERNAL_AUTH) {
        get("/internal/v1/language-learning/overview/evidence") {
            // 소유자는 인증에서만 얻고, 중복/알 수 없는 조건은 묵시적으로 버리지 않는다.
            val parameters = call.request.queryParameters
            val allowed = setOf(
                "source", "learningLanguage", "from", "to",
                "resultKind", "policyVersion", "cursor", "limit"
            )
            if (parameters.names().any { it !in allowed || parameters.getAll(it)?.size != 1 }) invalidEvidenceQuery()

            // 조건 이름과 개수를 먼저 확정한 다음 주요 시각과 페이지 크기를 검증한다.
            fun date(name: String): LocalDate = try {
                LocalDate.parse(parameters[name] ?: invalidEvidenceQuery())
            } catch (_: java.time.DateTimeException) {
                invalidEvidenceQuery()
            }
            val limit = parameters["limit"]?.let { it.toIntOrNull() ?: invalidEvidenceQuery() } ?: 25
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            call.respond(
                query.execute(
                    userId, parameters["source"], parameters["learningLanguage"], date("from"), date("to"),
                    parameters["resultKind"], parameters["policyVersion"], parameters["cursor"], limit,
                ),
            )
        }
    }
}

private fun invalidEvidenceQuery(): Nothing =
    throw LearningBusinessException("INVALID_REQUEST", "학습 근거 조회 조건을 확인해 주세요.")
