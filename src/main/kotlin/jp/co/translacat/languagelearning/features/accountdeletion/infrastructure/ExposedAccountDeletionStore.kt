package jp.co.translacat.languagelearning.features.accountdeletion.infrastructure

import jp.co.translacat.languagelearning.features.accountdeletion.application.*
import jp.co.translacat.languagelearning.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionSql
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

internal class ExposedAccountDeletionStore(
    private val transactions: JdbcTransactionRunner,
    private val clock: Clock = Clock.systemUTC(),
) : AccountDeletionStore {
    private val sql = JdbcTransactionSql
    private fun now() = Timestamp.from(clock.instant())
    private fun lock(user: Long) = ExposedLearnerRepository {}.ensureAndLock(
        user, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
    )

    override suspend fun ready(): Boolean = transactions.read {
        // migration 누락은 실제 테이블 조회로 거부한다. 개인 사용자 행은 만들지 않는다.
        sql.count("SELECT COUNT(*) FROM language_learning_account_deletion WHERE 1=0")
        sql.count("SELECT COUNT(*) FROM language_learning_account_deletion_object WHERE 1=0")
        sql.count("SELECT COUNT(*) FROM language_learning_audio_write WHERE 1=0")
        sql.count("SELECT COUNT(*) FROM language_learning_private_listening_tts WHERE 1=0")
        sql.count("SELECT COUNT(*) FROM language_learning_private_listening_cache WHERE 1=0")
        true
    }

    override suspend fun isSessionActive(sessionId: String): Boolean {
        val id = sessionId.toLongOrNull()?.takeIf { it > 0 } ?: return false
        return transactions.read {
            sql.count("SELECT COUNT(*) FROM language_learning_speaking_session s " +
                "JOIN language_learning_learner l ON l.user_id=s.user_id WHERE s.id=? AND l.status='ACTIVE'", id) == 1
        }
    }

    override suspend fun isUserAvailable(userId: Long): Boolean = transactions.read {
        // LL 신규 사용자는 아직 learner 행이 없을 수 있다. 기존 tombstone을 가진 경우만 이용을 거부한다.
        val status = sql.query("SELECT status FROM language_learning_learner WHERE user_id=?", userId) { it.getString(1) }.singleOrNull()
        status == null || status == "ACTIVE"
    }

    /** 삭제 시작을 계정 잠금 아래 멱등하게 기록하고 정리할 음성 키를 보존한다. 다른 작업 ID가 이미 있으면 409이며, 성공하면 메모리 정리에 필요한 말하기 세션 ID가 나온다. */
    override suspend fun prepare(userId: Long, operationId: String, requestedAt: Instant): List<String> = transactions.write {
        // 일반 업무 저장과 같은 learner 잠금 아래 계정을 먼저 고정하고 재활성화를 금지한다.
        lock(userId)
        val previous = sql.query("SELECT operation_id FROM language_learning_account_deletion WHERE user_id=? FOR UPDATE", userId) {
            it.getString(1)
        }.singleOrNull()

        // 같은 작업의 재호출은 상태를 초기화하지 않는다. 다른 작업이 먼저 시작됐으면 정리 목록을 바꾸지 않고 거절한다.
        if (previous != null && previous != operationId)
            throw AccountDeletionFailure("ACCOUNT_DELETION_CONFLICT", 409)
        if (previous == null) {
            sql.update("INSERT INTO language_learning_account_deletion(user_id,operation_id,status,requested_at,updated_at) VALUES(?,?,'PENDING',?,?)",
                userId, operationId, Timestamp.from(requestedAt), now())
            sql.update("UPDATE language_learning_learner SET status='DELETION_PENDING',identity_version=identity_version+1,updated_at=? WHERE user_id=?",
                now(), userId)
        }

        // 메타데이터 연결 전의 업로드도 ledger에서 수집한다. 키를 먼저 보관하므로 재시작 뒤에도 정리한다.
        sql.update("INSERT IGNORE INTO language_learning_account_deletion_object(operation_id,store_kind,object_key,completed) " +
            "SELECT ?,'LEVEL_TEST',object_key,FALSE FROM language_learning_level_test_audio WHERE owner_user_id=?", operationId, userId)
        sql.update("INSERT IGNORE INTO language_learning_account_deletion_object(operation_id,store_kind,object_key,completed) " +
            "SELECT ?,'SPEAKING',a.object_key,FALSE FROM language_learning_speaking_audio a " +
            "JOIN language_learning_speaking_session s ON s.id=a.session_id WHERE s.user_id=?", operationId, userId)
        sql.update("INSERT IGNORE INTO language_learning_account_deletion_object(operation_id,store_kind,object_key,completed) " +
            "SELECT ?,store_kind,object_key,FALSE FROM language_learning_audio_write WHERE user_id=?", operationId, userId)
        sql.query("SELECT id FROM language_learning_speaking_session WHERE user_id=?", userId) { it.getLong(1).toString() }
    }

    override suspend fun activeWrites(userId: Long): Int = transactions.read { activeCount(userId) }

    private fun activeCount(userId: Long) = sql.count(
        // 시간 경과만으로 원격 PUT의 미실행/종료를 확정하지 않는다. end 기록 없는 intent는 계속 pending이다.
        "SELECT COUNT(*) FROM language_learning_audio_write WHERE user_id=? AND lease_until IS NOT NULL", userId,
    )

    override suspend fun objects(userId: Long, operationId: String): List<AccountDeletionObject> = transactions.read {
        sql.query("SELECT o.store_kind,o.object_key FROM language_learning_account_deletion_object o " +
            "JOIN language_learning_account_deletion d ON d.operation_id=o.operation_id " +
            "WHERE d.user_id=? AND d.operation_id=? AND o.completed=FALSE ORDER BY o.store_kind,o.object_key LIMIT 100",
            userId, operationId) { AccountDeletionObject(it.getString(1), it.getString(2)) }
    }

    override suspend fun objectDeleted(userId: Long, operationId: String, value: AccountDeletionObject) = transactions.write {
        lock(userId)
        sql.update("UPDATE language_learning_account_deletion_object o JOIN language_learning_account_deletion d " +
            "ON d.operation_id=o.operation_id SET o.completed=TRUE WHERE d.user_id=? AND d.operation_id=? AND o.store_kind=? AND o.object_key=?",
            userId, operationId, value.kind, value.key)
        Unit
    }

    /** 소유자의 삭제 작업을 마무리한다. 작업 ID가 맞아야 하며 음성 객체나 진행 중 쓰기가 남으면 PENDING을 반환한다. 완료한 작업의 재호출은 완료 상태를 읽는다. */
    override suspend fun finish(userId: Long, operationId: String): AccountDeletionResponse = transactions.write {
        lock(userId)
        val status = sql.query("SELECT status FROM language_learning_account_deletion WHERE user_id=? AND operation_id=? FOR UPDATE",
            userId, operationId) { it.getString(1) }.singleOrNull()
            ?: throw AccountDeletionFailure("ACCOUNT_DELETION_CONFLICT", 409)

        // 작업을 잠근 뒤 미완료 객체와 쓰기 의도를 함께 확인한다. 외부 저장소 검증이 끝나지 않은 상태에서 SQL 데이터를 지우지 않는다.
        val pending = maxOf(
            sql.count("SELECT COUNT(*) FROM language_learning_account_deletion_object WHERE operation_id=? AND completed=FALSE", operationId),
            activeCount(userId),
            sql.count("SELECT COUNT(*) FROM language_learning_private_listening_tts WHERE user_id=? AND confirmed=FALSE", userId),
        )
        if (status == "COMPLETED") return@write AccountDeletionResponse(operationId, userId, status, 0)
        if (pending != 0) return@write AccountDeletionResponse(operationId, userId, "PENDING", pending)

        // 외부 객체가 모두 정리된 뒤 같은 잠금/트랜잭션에서 개인 자식→부모를 지운다.
        sql.update("DELETE FROM language_learning_private_listening_cache WHERE user_id=?", userId)
        purgeAccountLearningData(userId)
        sql.update("DELETE FROM language_learning_private_listening_tts WHERE user_id=?", userId)
        sql.update("DELETE FROM language_learning_audio_write WHERE user_id=?", userId)
        sql.update("DELETE FROM language_learning_account_deletion_object WHERE operation_id=?", operationId)

        // 개인 행과 작업용 키 정리가 끝나면 같은 트랜잭션에서 사용자와 작업 상태를 완료로 표시한다.
        sql.update("UPDATE language_learning_learner SET status='DELETED',updated_at=? WHERE user_id=?", now(), userId)
        sql.update("UPDATE language_learning_account_deletion SET status='COMPLETED',updated_at=? WHERE user_id=? AND operation_id=?",
            now(), userId, operationId)
        AccountDeletionResponse(operationId, userId, "COMPLETED", 0)
    }

    /** 활성 계정의 음성 쓰기 의도를 잠금 아래 기록한다. 다른 계정의 키 또는 마치지 않은 기존 쓰기는 409이며, 종료나 결과 불명을 별도 호출로 기록한다. */
    override suspend fun beginAudioWrite(userId: Long, value: AccountDeletionObject) = transactions.write {
        lock(userId).requireActive()

        // 계정 삭제 여부를 먼저 판정한 뒤 객체 키를 잠근다. 이미 정리 중인 계정의 신규 쓰기 등록을 막는다.
        val prior = sql.query("SELECT user_id,lease_until FROM language_learning_audio_write WHERE store_kind=? AND object_key=? FOR UPDATE",
            value.kind, value.key) { it.getLong(1) to it.getTimestamp(2)?.toInstant() }.singleOrNull()
        if (prior != null && prior.first != userId) throw AccountDeletionFailure("AUDIO_OWNER_CONFLICT", 409)
        if (prior?.second != null) throw AccountDeletionFailure("AUDIO_WRITE_BUSY", 409)

        // 기존 키의 소유권과 진행 상태를 검사한 뒤 쓰기 의도를 기록한다. 완료된 같은 소유자 키는 다시 사용할 수 있다.
        if (prior == null) {
            sql.update("INSERT INTO language_learning_audio_write(store_kind,object_key,user_id,lease_until) VALUES(?,?,?,?)",
                value.kind, value.key, userId, Timestamp.from(clock.instant().plusSeconds(120)))
        } else {
            sql.update("UPDATE language_learning_audio_write SET lease_until=? WHERE user_id=? AND store_kind=? AND object_key=?",
                Timestamp.from(clock.instant().plusSeconds(120)), userId, value.kind, value.key)
        }
        Unit
    }

    override suspend fun endAudioWrite(userId: Long, value: AccountDeletionObject) = transactions.write {
        // tombstone 뒤에도 종료 기록은 가능하다. 일반 업무의 ACTIVE 강제 UoW를 우회하는 전용 경계다.
        lock(userId)
        sql.update("UPDATE language_learning_audio_write SET lease_until=NULL,uncertain_reason=NULL WHERE user_id=? AND store_kind=? AND object_key=?",
            userId, value.kind, value.key)
        Unit
    }

    override suspend fun uncertainAudioWrite(userId: Long, value: AccountDeletionObject) = transactions.write {
        lock(userId)
        sql.update("UPDATE language_learning_audio_write SET uncertain_reason='AUDIO_WRITE_UNCERTAIN' " +
            "WHERE user_id=? AND store_kind=? AND object_key=? AND lease_until IS NOT NULL", userId, value.kind, value.key)
        Unit
    }
}
