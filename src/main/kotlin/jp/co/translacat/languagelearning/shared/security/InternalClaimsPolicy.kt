package jp.co.translacat.languagelearning.shared.security

import java.time.Instant

/** 이 검사는 서명 검증을 대신하지 않는다. JWT 라이브러리의 서명/발급자 검증 이후에만 호출한다. */
internal data class InternalClaims(
    val subject: String?,
    val roles: List<String>?,
    val issuedAt: Instant?,
    val expiresAt: Instant?,
)

internal data class VerifiedInternalUser(val userId: Long, val roles: Set<String>) {
    val administrator: Boolean get() = "ADMIN" in roles
}

internal object InternalClaimsPolicy {
    /** 검증된 내부 JWT의 사용자 ID와 역할을 반환한다. 설정, 클레임, 기한이 맞지 않으면 null을 반환한다. */
    fun validate(claims: InternalClaims, settings: InternalApiSettings, now: Instant): VerifiedInternalUser? {
        if (!settings.enabled) return null

        // 다른 형식이 같은 계정 ID로 해석되지 않도록, 정규 십진수 표기를 확인한 뒤 Long으로 바꾼다.
        val subject = claims.subject ?: return null
        if (!Regex("[1-9][0-9]{0,18}").matches(subject)) return null
        val id = subject.toLongOrNull()?.takeIf { it > 0 } ?: return null

        // 권한을 Set으로 바꾸기 전에 허용 값과 중복을 확인한다. 변환 뒤에는 중복을 구별할 수 없다.
        val roles = claims.roles ?: return null
        if (roles.isEmpty() || roles.size != roles.toSet().size || roles.any {
                it !in setOf(
                    "USER", "ADMIN",
                )
            }) return null

        // 발급과 만료가 모두 있어야 수명과 현재 시각에 대한 오차 허용 범위를 검증할 수 있다.
        val issued = claims.issuedAt ?: return null
        val expires = claims.expiresAt ?: return null
        // 먼저 시간의 순서를 확인하므로 exp-iat 계산으로 비정상적인 토큰을 허용하지 않는다.
        if (!expires.isAfter(issued) ||
            expires.isAfter(issued.plusSeconds(settings.maxTtlSeconds))
        ) return null
        if (issued.isAfter(now.plusSeconds(settings.clockSkewSeconds))) return null
        if (!expires.isAfter(now.minusSeconds(settings.clockSkewSeconds))) return null
        return VerifiedInternalUser(id, roles.toSet())
    }
}
