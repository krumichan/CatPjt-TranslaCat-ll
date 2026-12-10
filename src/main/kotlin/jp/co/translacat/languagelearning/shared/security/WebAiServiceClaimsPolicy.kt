package jp.co.translacat.languagelearning.shared.security

import java.time.Instant

internal const val WEB_AI_SERVICE_AUTH = "ll-web-ai-service"

/** 서비스 토큰은 Web AI capability 전달에만 사용하며 사용자·관리자 토큰으로 승격하지 않는다. */
internal object WebAiServiceClaimsPolicy {
    /** 서명·발급자 검증을 마친 Web AI 전용 서비스 JWT를 검증한다. 대상 서비스·기한과 전용 scope가 맞지 않으면 null. */
    fun validate(claims: InternalServiceClaims, settings: InternalApiSettings, now: Instant): InternalServicePrincipal? {
        if (claims.scopes != listOf("web-ai:external")) return null

        // Web AI 범위를 먼저 확인한 다음, 나머지 주체·역할·시간 검사는 공용 서비스 정책으로 처리한다.
        return InternalServiceClaimsPolicy.validate(claims.copy(scopes = listOf("settings:read")), settings, now)
    }
}
