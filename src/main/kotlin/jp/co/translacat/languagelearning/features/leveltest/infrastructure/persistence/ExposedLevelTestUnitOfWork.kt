package jp.co.translacat.languagelearning.features.leveltest.infrastructure.persistence

import jp.co.translacat.languagelearning.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository
import jp.co.translacat.languagelearning.features.leveltest.application.LevelTestTransaction
import jp.co.translacat.languagelearning.features.leveltest.application.LevelTestUnitOfWork
import jp.co.translacat.languagelearning.features.leveltest.infrastructure.persistence.repository.ExposedLevelTestRepository
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

internal class ExposedLevelTestUnitOfWork(
    private val transactions: JdbcTransactionRunner,
    private val clock: Clock = Clock.systemUTC(),
) : LevelTestUnitOfWork {
    override suspend fun <T> write(userId: Long?, block: LevelTestTransaction.() -> T): T = transactions.write {
        scope { guard ->
            if (userId != null) ExposedLearnerRepository(guard).ensureAndLock(userId, now()).requireActive()
            block()
        }
    }

    override suspend fun <T> read(block: LevelTestTransaction.() -> T): T = transactions.read {
        scope { _ -> block() }
    }

    private fun now(): LocalDateTime =
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)

    /** 열린 Exposed 트랜잭션을 저장소 범위로 감싼다. 블록을 벗어난 저장소 호출과 다른 스레드·트랜잭션에서의 사용을 거절한다. */
    private fun <T> scope(block: LevelTestTransaction.((() -> Unit)) -> T): T {
        val owner = Thread.currentThread()
        val transaction = TransactionManager.current()
        var active = true

        // 저장소를 만들기 전에 현재 스레드와 트랜잭션을 묶어 다른 JDBC 범위로 새어 나가는 호출을 검사한다.
        val guard = {
            check(
                active &&
                    Thread.currentThread() === owner &&
                    TransactionManager.currentOrNull() === transaction
            ) {
                "레벨 테스트 Repository는 소유 트랜잭션 내부에서만 사용할 수 있습니다."
            }
        }

        // 조회·기록 저장소 모두 같은 경계를 지켜야 한 블록의 읽기와 쓰기가 같은 트랜잭션에 남는다.
        val scope = object : LevelTestTransaction {
            override val records = ExposedLevelTestRepository(guard)
            override val history = ExposedLevelGenerationHistory(guard)
            override val nowUtc get() = now()
        }

        // 성공 여부와 상관없이 블록을 나오는 즉시 밖으로 보관된 저장소 참조를 무효화한다.
        try {
            return block(scope, guard)
        } finally {
            active = false
        }
    }
}
