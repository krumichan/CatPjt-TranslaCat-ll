package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.settings.api.settingsRoutes
import jp.co.translacat.languagelearning.features.settings.api.settingsServiceRoutes
import jp.co.translacat.languagelearning.features.settings.application.SettingsOperations
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountDeletionStore

/** 내부 설정 HTTP 활성 상태에서 사용자·관리자 설정과 서비스 전용 듣기 정책을 등록한다. DB 비활성 상태면 시작 오류다. */
internal suspend fun Application.configureSettingsHttp() {
    val internalApi = loadInternalApiSettings()
    if (!internalApi.enabled) {
        environment.log.info("Settings internal API is disabled; no settings routes are exposed.")
        return
    }

    // 설정 상태를 저장·조회할 수 있어야 하므로 비활성 DB로 요청을 받기 전에 명확히 실패한다.
    check(dependencies.resolve<DatabaseSettings>().enabled) {
        "내부 Settings API를 켜려면 DB를 활성화해야 합니다."
    }

    // 계정 탈퇴 상태와 JWT를 함께 검사할 인증 공급자를 경로 등록 전에 구성한다.
    val operations = dependencies.resolve<SettingsOperations>()
    val deletion = dependencies.resolve<AccountDeletionStore>()
    configureInternalAuthentication(internalApi, userActive = deletion::isUserAvailable)
    val serviceOperations = dependencies.resolve<SettingsServiceOperations>()

    // 개인·관리자 경로와 서비스 전용 읽기 경로가 각각 선언한 인증 공급자를 사용하게 연결한다.
    routing {
        settingsRoutes(operations)
        settingsServiceRoutes(serviceOperations)
    }
}
