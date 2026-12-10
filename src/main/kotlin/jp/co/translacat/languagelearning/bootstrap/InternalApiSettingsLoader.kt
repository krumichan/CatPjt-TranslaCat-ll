package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import jp.co.translacat.languagelearning.shared.security.InternalApiSettings

/** 내부 HTTP 인증과 라우팅이 공유할 발급자·수신자·TTL 설정을 읽는다. 기본 상태는 비활성이며 잘못된 입력 형식은 전파한다. */
internal fun Application.loadInternalApiSettings(): InternalApiSettings {
    val config = environment.config
    fun value(key: String): String? = config.propertyOrNull("internalApi.$key")?.getString()

    // 활성화 값부터 판정해 꺼져 있는 환경에서 사용하지 않는 JWT 수신자와 서명 키를 해석하지 않는다.
    val enabled = value("enabled")?.toBooleanStrict() ?: false
    if (!enabled) return InternalApiSettings()

    // 활성 환경의 호환 기본값을 채운다. 키 자체의 검증은 인증 플러그인이 공급자를 구성할 때 수행한다.
    return InternalApiSettings(
        enabled = true,
        issuer = value("issuer") ?: "translacat-be",
        audience = value("audience") ?: "translacat-ll",
        callerService = value("callerService") ?: "translacat-be",
        maxTtlSeconds = value("maxTtlSeconds")?.toLong() ?: 120,
        clockSkewSeconds = value("clockSkewSeconds")?.toLong() ?: 5,
        secretBase64 = value("secretBase64") ?: "",
    )
}
