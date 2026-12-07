package jp.co.translacat.languagelearning.features.practice.infrastructure

import jp.co.translacat.languagelearning.features.growth.infrastructure.persistence.repository.ExposedGrowthRepository
import jp.co.translacat.languagelearning.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository
import jp.co.translacat.languagelearning.features.practice.application.PracticeTransaction
import jp.co.translacat.languagelearning.features.practice.application.PracticeUnitOfWork
import jp.co.translacat.languagelearning.features.practice.infrastructure.persistence.repository.ExposedPracticeRepository
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.repository.ExposedUserSettingsRepository
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

internal class ExposedPracticeUnitOfWork(
    private val transactions: JdbcTransactionRunner,
    private val clock: Clock = Clock.systemUTC(),
) : PracticeUnitOfWork {
    override suspend fun <T> read(block: PracticeTransaction.() -> T): T = transactions.read { scoped(block) }

    override suspend fun <T> write(userId: Long, block: PracticeTransaction.() -> T): T = transactions.write {
        // 같은 학습자의 생성과 답변/Growth 갱신은 동일 잠금 안에서 처리한다.
        scoped {
            ExposedLearnerRepository {}.ensureAndLock(userId, nowUtc).requireActive()
            block()
        }
    }

    /** 열린 Exposed 트랜잭션에 연습·성장·설정 저장소를 묶는다. 호출 블록이 종료된 후나 다른 스레드·트랜잭션에서의 접근을 거절한다. */
    private fun <T> scoped(block: PracticeTransaction.() -> T): T {
        val owner = Thread.currentThread()
        val transaction = TransactionManager.current()
        var active = true
        val guard = {
            check(active && Thread.currentThread() === owner && TransactionManager.currentOrNull() === transaction) {
                "Practice Repository는 소유 트랜잭션 안에서만 사용할 수 있습니다."
            }
        }

        // 실행 범위를 확인하는 같은 검사를 설정·연습·성장 저장소에 전달해 일관된 스냅샷을 사용한다.
        val settingsRepository = ExposedUserSettingsRepository(guard)
        val scope = object : PracticeTransaction {
            override val records = ExposedPracticeRepository(guard, settings = settingsRepository)
            override val growth = ExposedGrowthRepository(guard, settings = settingsRepository)
            override val nowUtc =
                LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)
        }

        // 성공 여부와 관계없이 작업 블록 종료 직후 저장소의 유효 범위를 닫는다.
        return try {
            block(scope)
        } finally {
            active = false
        }
    }
}
