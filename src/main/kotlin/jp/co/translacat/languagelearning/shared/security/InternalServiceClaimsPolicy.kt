package jp.co.translacat.languagelearning.shared.security

import java.time.Instant

internal data class InternalServiceClaims(
    val subject: String?,
    val scopes: List<String>?,
    val roles: List<String>?,
    val issuedAt: Instant?,
    val expiresAt: Instant?,
)

/** 서명/issuer/audience/service/tokenUse를 검증한 뒤 추가 적용한다. */
internal object InternalServiceClaimsPolicy {
    /** 서명과 발급·수신 대상 검증을 마친 JWT에서 설정 조회 전용 서비스 주체를 얻는다. 실패하면 null. */
    fun validate(
        claims: InternalServiceClaims, settings: InternalApiSettings, now: Instant,
    ): InternalServicePrincipal? {
        // 사용자 역할이 섞이지 않은 한정된 권한만 허용한다. 먼저 허용한 서비스와 요청 범위인지 확인한다.
        if (!settings.enabled || claims.subject != settings.callerService) return null
        if (claims.scopes != listOf("settings:read") || !claims.roles.isNullOrEmpty()) return null

        // 발급·만료의 순서와 최대 수명을 확인한 뒤, 현재 시각 기준의 허용 오차를 적용한다.
        val issued = claims.issuedAt ?: return null
        val expires = claims.expiresAt ?: return null
        if (!expires.isAfter(issued) || expires.isAfter(issued.plusSeconds(settings.maxTtlSeconds))) return null
        if (issued.isAfter(now.plusSeconds(settings.clockSkewSeconds))) return null
        if (!expires.isAfter(now.minusSeconds(settings.clockSkewSeconds))) return null
        return InternalServicePrincipal(settings.callerService)
    }
}
