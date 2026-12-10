package jp.co.translacat.languagelearning.bootstrap

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import io.ktor.server.response.*
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.security.*
import java.time.Clock

/**
 * 키워드 전용 내부 JWT를 검증하는 공급자를 등록한다. 발급·수신·용도와 사용자 상태를 확인한다.
 * 실패한 검증에서는 주체를 만들지 않고 같은 401 계약을 사용한다.
 */
internal fun AuthenticationConfig.configureKeywordAuthentication(
    settings: InternalApiSettings,
    clock: Clock,
    userActive: suspend (Long) -> Boolean = { true },
) {
    jwt(KEYWORD_AUTH) {
        realm = "translacat-ll-keywords"
        // 서명과 전용 tokenUse를 먼저 고정해 설정용 내부 토큰으로 키워드에 접근할 수 없게 한다.
        verifier(
            JWT.require(Algorithm.HMAC256(settings.verificationKey()))
                .withIssuer(settings.issuer)
                .withAudience(settings.audience)
                .withClaim("service", settings.callerService)
                .withClaim("tokenUse", "ll-keywords")
                .acceptLeeway(settings.clockSkewSeconds)
                .build(),
        )

        // 토큰을 업무 주체로 만들기 전에 필수 역할과 수명 조건을 확인하고 유효한 사용자만 상태 조회한다.
        validate { credential ->
            try {
                val payload = credential.payload
                val user = InternalClaimsPolicy.validate(
                    InternalClaims(
                        payload.subject,
                        payload.getClaim("roles").asList(String::class.java),
                        payload.issuedAt?.toInstant(),
                        payload.expiresAt?.toInstant(),
                    ),
                    settings,
                    clock.instant(),
                )
                if (user == null || !userActive(user.userId)) null else KeywordPrincipal(user)
            } catch (_: Exception) {
                null
            }
        }

        // 인증 실패의 세부 원인과 내부 상태를 노출하지 않고 클라이언트에 동일한 인증 응답을 돌려준다.
        challenge { _, _ ->
            call.response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer realm=\"translacat-ll-keywords\"")
            call.respond(
                HttpStatusCode.Unauthorized,
                InternalApiError("INTERNAL_AUTH_REQUIRED", "유효한 키워드 내부 인증이 필요합니다."),
            )
        }
    }
}
