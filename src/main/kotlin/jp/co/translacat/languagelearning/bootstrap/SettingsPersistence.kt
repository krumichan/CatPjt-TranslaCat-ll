package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import jp.co.translacat.languagelearning.features.settings.application.*
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.ExposedAdminSettingsUnitOfWork
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.ExposedSettingsReadQueries
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.ExposedSettingsUnitOfWork
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner

/** 마이그레이션 완료 DB를 받아 설정 조회·쓰기에 필요한 구현을 등록한다. 등록 시점에는 학습자나 개인 설정을 생성하지 않는다. */
internal fun Application.configureSettingsPersistence(factory: DatabaseFactory, settings: DatabaseSettings) {
    // 풀 크기에 맞춘 실행기를 공유해 설정 읽기와 쓰기가 서로 다른 연결 예산을 쓰지 않게 한다.
    val transactions = JdbcTransactionRunner(factory.database, settings.maximumPoolSize)
    val unitOfWork = ExposedSettingsUnitOfWork(transactions)
    val service = GetOrCreateUserSettings(unitOfWork)
    val adminWork = ExposedAdminSettingsUnitOfWork(transactions)

    // 사용자·관리자 쓰기 범위를 나누고 서비스 조회에 필요한 포트에는 같은 실행기를 전달한다.
    val operations = DefaultSettingsOperations(
        GetUserSettings(unitOfWork),
        UpdateUserSettings(unitOfWork),
        GetAdminSettings(adminWork),
        UpdateAdminSettings(adminWork),
    )
    val serviceOperations = DefaultSettingsServiceOperations(
        unitOfWork,
        ExposedSettingsReadQueries(transactions),
        GetAdminSettings(adminWork),
    )

    // 조합이 끝난 인스턴스를 등록해 HTTP와 이후 구성 단계가 같은 트랜잭션 경계를 참조하게 한다.
    dependencies {
        provide<JdbcTransactionRunner> { transactions }
        provide<SettingsUnitOfWork> { unitOfWork }
        provide<GetOrCreateUserSettings> { service }
        provide<SettingsOperations> { operations }
        provide<SettingsServiceOperations> { serviceOperations }
    }
}
