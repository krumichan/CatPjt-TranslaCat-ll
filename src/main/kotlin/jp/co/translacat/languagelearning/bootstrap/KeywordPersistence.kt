package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import jp.co.translacat.languagelearning.features.keyword.application.*
import jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence.ExposedKeywordLearningFacts
import jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence.ExposedKeywordUnitOfWork
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner

/** 설정과 JDBC 포트가 등록된 뒤 그 포트를 사용하는 키워드 작업과 학습 시작 조회 구현을 등록한다. */
internal suspend fun Application.configureKeywordPersistence() {
    // 학습일과 표시 언어는 설정 snapshot에서 가져와 예약 승격과 사용자 시간대 판단을 같은 경로로 처리한다.
    val transactions = dependencies.resolve<JdbcTransactionRunner>()
    val settings = dependencies.resolve<SettingsServiceOperations>()
    val work = ExposedKeywordUnitOfWork(transactions)
    val dates = KeywordLearningDate { userId -> settings.userSnapshot(userId).learningDate }

    // 동일 저장소를 등록하며 표시 이름 계산을 요청한 때에만 활성 언어쌍을 읽도록 콜백을 넘긴다.
    dependencies {
        provide<KeywordUnitOfWork> { work }
        provide<KeywordOperations> {
            DefaultKeywordOperations(work, dates) { userId ->
                // 예약 언어가 아닌 현재 학습일에 활성화된 언어를 표시에도 사용한다.
                val user = settings.userSnapshot(userId).result.settings
                val origin = user.originLanguage
                val learning = user.learningLanguage
                if (origin != null && learning != null) ConfiguredLanguagePair(origin, learning) else null
            }
        }
        provide<KeywordLearningFacts> { ExposedKeywordLearningFacts(transactions) }
    }
}
