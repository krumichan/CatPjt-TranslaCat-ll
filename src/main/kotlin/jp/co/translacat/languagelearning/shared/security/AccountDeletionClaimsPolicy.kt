package jp.co.translacat.languagelearning.shared.security

import java.time.Instant

internal const val ACCOUNT_DELETION_AUTH = "ll-account-deletion"

internal data class AccountDeletionPrincipal(val userId: Long)

/** 서명/issuer/audience/service/tokenUse 검증 뒤에도 삭제 용도·소유자·짧은 기한을 다시 고정한다. */
internal object AccountDeletionClaimsPolicy {
    /** 사전 검증된 삭제 전용 JWT에서 삭제 대상 계정 ID를 얻는다. 허용된 주체나 기한이 아니면 null. */
    fun validate(
        subject: String?, scopes: List<String>?, roles: List<String>?, issued: Instant?, expires: Instant?,
        settings: InternalApiSettings, now: Instant,
    ): AccountDeletionPrincipal? {
        // 삭제 용도와 역할 제한을 먼저 검사한다. 정상적인 다른 서비스 사용 권한으로 삭제를 요청할 수 없다.
        if (!settings.enabled || scopes != listOf("accounts:delete") || !roles.isNullOrEmpty()) return null

        // 삭제 대상은 검증된 JWT의 양수 계정 ID다. 숫자 변환 전에 지원하는 형식을 확인한다.
        if (subject == null || !Regex("[1-9][0-9]{0,18}").matches(subject)) return null
        val userId = subject.toLongOrNull()?.takeIf { it > 0 } ?: return null

        // 발급·만료 순서를 먼저 비교한다. 삭제에는 공통 만료 정책보다 짧을 수 있는 120초 상한도 적용한다.
        if (issued == null || expires == null || !expires.isAfter(issued)) return null
        if (expires.isAfter(issued.plusSeconds(minOf(settings.maxTtlSeconds, 120)))) return null
        if (issued.isAfter(now.plusSeconds(settings.clockSkewSeconds))) return null
        if (!expires.isAfter(now.minusSeconds(settings.clockSkewSeconds))) return null
        return AccountDeletionPrincipal(userId)
    }
}
