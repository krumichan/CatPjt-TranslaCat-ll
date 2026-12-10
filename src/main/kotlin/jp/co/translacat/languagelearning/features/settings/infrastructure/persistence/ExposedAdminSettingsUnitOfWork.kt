package jp.co.translacat.languagelearning.features.settings.infrastructure.persistence

import jp.co.translacat.languagelearning.features.settings.application.AdminSettingsTransaction
import jp.co.translacat.languagelearning.features.settings.application.AdminSettingsUnitOfWork
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.repository.ExposedAdminSettingsRepository
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

internal class ExposedAdminSettingsUnitOfWork(
    private val transactions: JdbcTransactionRunner,
    private val clock: Clock = Clock.systemUTC(),
) : AdminSettingsUnitOfWork {
    /** 쓰기 트랜잭션 안에서 콜백 결과를 반환한다. 예외는 전파되며 제공된 저장소는 콜백 안에서만 사용한다. */
    override suspend fun <T> execute(block: AdminSettingsTransaction.() -> T): T = transactions.write {
        val transaction = TransactionManager.current()
        val ownerThread = Thread.currentThread()
        var active = true
        val requireTransaction = {
            check(
                active && Thread.currentThread() === ownerThread && TransactionManager.currentOrNull() === transaction,
            ) {
                "Repository는 생성된 트랜잭션 내부에서만 사용할 수 있습니다."
            }
        }

        // 정책 갱신과 감사 추가가 같은 쓰기 트랜잭션을 보도록 저장소를 만든다. 다른 스레드나 트랜잭션에서 붙잡은 참조는 거부한다.
        val scope = object : AdminSettingsTransaction {
            override val settings = ExposedAdminSettingsRepository(requireTransaction)
            override val nowUtc: LocalDateTime
                get() = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)
        }

        // 본문 종료나 오류 뒤에 범위가 유출되어도 후속 SQL을 실행할 수 없게 한다.
        try {
            block(scope)
        } finally {
            active = false
        }
    }
}
