package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountAudioWrites
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountDeletionStore
import jp.co.translacat.languagelearning.features.accountdeletion.infrastructure.ExposedAccountDeletionStore
import jp.co.translacat.languagelearning.features.accountdeletion.infrastructure.ExposedPrivateListeningTtsJournal
import jp.co.translacat.languagelearning.features.learner.domain.repository.LearnerRepository
import jp.co.translacat.languagelearning.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner

/** DB가 활성화된 환경에서 연결 풀과 마이그레이션을 초기화하고 공용 저장소를 등록한다. 스키마를 준비하지 못하면 요청을 받기 전에 기동을 중단한다. */
suspend fun Application.configurePersistence() {
    val settings = dependencies.resolve<DatabaseSettings>()
    if (!settings.enabled) {
        environment.log.info("Database persistence is disabled; pool and migrations were not started.")
        return
    }

    dependencies {
        // AutoCloseable의 종료는 Ktor DI가 소유한다. 중복 종료 핸들러를 등록하지 않는다.
        provide<DatabaseFactory> { DatabaseFactory(settings) }
    }

    // migration이 실패하거나 미적용 상태이면 요청을 받기 전에 기동을 중단한다.
    // JDBC 초기화는 기동 시 한 번 실행하며 HTTP 핸들러나 업무 트랜잭션에 넣지 않는다.
    val factory = dependencies.resolve<DatabaseFactory>()

    configureSettingsPersistence(factory, settings)
    configureKeywordPersistence()

    // 설정과 키워드 저장 의존성을 등록한 뒤 같은 트랜잭션 실행기로 계정 삭제와 음성 쓰기 보호를 연결한다.
    val transactions = dependencies.resolve<JdbcTransactionRunner>()
    val deletionStore = ExposedAccountDeletionStore(transactions)
    val learnerRepository: LearnerRepository = ExposedLearnerRepository {}
    dependencies {
        provide<AccountDeletionStore> { deletionStore }
        provide<AccountAudioWrites> { AccountAudioWrites(deletionStore) }
        provide<LearnerRepository> { learnerRepository }
        provide<ExposedPrivateListeningTtsJournal> { ExposedPrivateListeningTtsJournal(transactions, learnerRepository) }
    }

    environment.log.info(
        "Database persistence initialized. catalog={} mode={} schemaVersion={} migrationsExecuted={}",
        settings.expectedCatalog,
        factory.migrationReport.mode,
        factory.migrationReport.schemaVersion,
        factory.migrationReport.migrationsExecuted,
    )
}
