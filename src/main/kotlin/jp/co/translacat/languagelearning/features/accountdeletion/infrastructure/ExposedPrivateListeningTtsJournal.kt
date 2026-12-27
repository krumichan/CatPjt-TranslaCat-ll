package jp.co.translacat.languagelearning.features.accountdeletion.infrastructure

import jp.co.translacat.languagelearning.features.learner.domain.repository.LearnerRepository
import jp.co.translacat.languagelearning.shared.ai.ListeningTtsOwner
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import jp.co.translacat.languagelearning.shared.ai.PrivateListeningDeletion
import jp.co.translacat.languagelearning.shared.ai.PrivateListeningSegment
import jp.co.translacat.languagelearning.shared.ai.PrivateListeningTtsJournal
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionSql
import kotlinx.coroutines.CancellationException
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.HexFormat

/** 듣기 합성 구간과 삭제 키를 기존 계정 상태 전이와 같은 learner 행 아래 고정한다. */
internal class ExposedPrivateListeningTtsJournal(
    private val runner: JdbcTransactionRunner,
    private val learners: LearnerRepository,
    private val clock: Clock = Clock.systemUTC(),
) : PrivateListeningTtsJournal {
    private val sql = JdbcTransactionSql
    private val random = SecureRandom()

    private fun lock(userId: Long) = learners.ensureAndLock(
        userId, LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
    )

    override suspend fun reserve(
        owner: ListeningTtsOwner, segments: Int, deadline: Instant, cutoverAt: Instant?, paused: Boolean,
    ): List<PrivateListeningSegment>? = runner.write {
        require(segments in 1..128)
        lock(owner.userId).requireActive()
        val existing = sql.query(
            "SELECT user_id, segment_no, handle, deadline_ms, provider_job_id " +
                "FROM language_learning_private_listening_tts WHERE job_id=? ORDER BY segment_no FOR UPDATE",
            owner.jobId,
        ) { row ->
            Triple(row.getLong(1), row.getInt(2), PrivateListeningSegment(
                row.getString(3), Instant.ofEpochMilli(row.getLong(4)), row.getString(5),
            ))
        }
        if (existing.isNotEmpty()) {
            if (existing.size != segments || existing.withIndex().any { (index, row) ->
                    row.first != owner.userId || row.second != index
                }) identityConflict()
            return@write existing.map { it.third }
        }
        if (cutoverAt == null || owner.createdAt < cutoverAt) return@write null
        if (paused) throw ModelExecutionFailure("PRIVATE_TTS_PAUSED", 503, true)

        // 공개 대기 작업과 신규 개인 작업의 경계를 먼저 판정한다. 전체 구간을 커밋한 뒤에만 전송한다.
        val issued = clock.instant().toEpochMilli()
        check(issued in 1_000_000_000_000L..9_999_999_999_999L)
        val fixedDeadline = Instant.ofEpochMilli(deadline.toEpochMilli())
        List(segments) { index ->
            val handle = "p1.ll.$issued." + randomId()
            sql.update(
                "INSERT INTO language_learning_private_listening_tts " +
                    "(job_id,segment_no,user_id,handle,deadline_ms,deletion_id) VALUES(?,?,?,?,?,?)",
                owner.jobId, index, owner.userId, handle, fixedDeadline.toEpochMilli(), randomId(),
            )
            PrivateListeningSegment(handle, fixedDeadline)
        }
    }

    override suspend fun requireActive(owner: ListeningTtsOwner, handle: String): Unit = runner.write {
        lock(owner.userId).requireActive()
        if (readProviderId(owner, handle).size != 1) identityConflict()
    }

    override suspend fun remember(owner: ListeningTtsOwner, handle: String, providerJobId: String): Unit = runner.write {
        lock(owner.userId).requireActive()
        val old = readProviderId(owner, handle)
        if (old.size != 1 || old.single()?.let { it != providerJobId } == true) identityConflict()
        if (old.single() == null) {
            if (sql.update(
                    "UPDATE language_learning_private_listening_tts SET provider_job_id=? " +
                        "WHERE job_id=? AND user_id=? AND handle=? AND provider_job_id IS NULL",
                    providerJobId, owner.jobId, owner.userId, handle,
                ) != 1) identityConflict()
        }
    }

    /** 다른 요청의 핸들이 처리되거나 탈퇴 보류 중의 공급자 접수 정보가 바뀌지 않게 한다. */
    private fun readProviderId(owner: ListeningTtsOwner, handle: String): List<String?> = sql.query(
        "SELECT provider_job_id FROM language_learning_private_listening_tts " +
            "WHERE job_id=? AND user_id=? AND handle=? AND confirmed=FALSE FOR UPDATE",
        owner.jobId, owner.userId, handle,
    ) { it.getString(1) }

    /** 이번 호출에서 구간을 한 번씩 처리하며 공급자 확인이 끝난 구간만 완료한다. */
    suspend fun clearPending(
        userId: Long, operationId: String, delete: suspend (PrivateListeningDeletion) -> Boolean,
    ) {
        val attempted = mutableListOf<String>()
        repeat(20) {
            // 지금 보낼 대상만 DB에서 순서를 갱신한다. HTTP 중단 시에도 다음 호출은 덜 시도한 구간부터 진행한다.
            val target = takeNext(userId, operationId, attempted) ?: return
            attempted += target.segment.handle

            val confirmed = try {
                delete(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (confirmed) confirm(userId, operationId, target)
        }
    }

    /** 진행 중인 해당 계정에서만 다음 한 구간을 선택하고 외부 요청보다 먼저 시도 횟수를 커밋한다. */
    private suspend fun takeNext(
        userId: Long, operationId: String, attempted: List<String>,
    ): PrivateListeningDeletion? = runner.write {
        // 기존 탈퇴·쓰기 잠금 순서를 따른다. 존재하지 않는 사용자 행을 만들거나 타인 작업을 갱신하지 않는다.
        val deleting = sql.query(
            "SELECT user_id FROM language_learning_learner WHERE user_id=? AND status='DELETION_PENDING' FOR UPDATE",
            userId,
        ) { it.getLong(1) }.singleOrNull() ?: return@write null
        val exclusion = if (attempted.isEmpty()) "" else
            " AND t.handle NOT IN (" + attempted.joinToString(",") { "?" } + ")"
        val target = sql.query(
            "SELECT t.handle,t.deadline_ms,t.provider_job_id,t.deletion_id " +
                "FROM language_learning_private_listening_tts t JOIN language_learning_account_deletion d " +
                "ON t.user_id=d.user_id WHERE t.user_id=? AND d.operation_id=? " +
                "AND d.status='PENDING' AND t.confirmed=FALSE" + exclusion +
                " ORDER BY t.attempt_count,t.job_id,t.segment_no LIMIT 1 FOR UPDATE",
            *(listOf<Any?>(deleting, operationId) + attempted).toTypedArray(),
        ) { row ->
            PrivateListeningDeletion(
                PrivateListeningSegment(row.getString(1), Instant.ofEpochMilli(row.getLong(2)), row.getString(3)),
                row.getString(4),
            )
        }.singleOrNull() ?: return@write null

        check(sql.update(
            "UPDATE language_learning_private_listening_tts SET attempt_count=attempt_count+1 " +
                "WHERE user_id=? AND handle=? AND confirmed=FALSE",
            deleting, target.segment.handle,
        ) == 1)
        target
    }

    /** 공급자 GET의 영수증을 확인한 구간만 저장하며 다른 계정·다른 작업의 진행 상태는 건드리지 않는다. */
    private suspend fun confirm(userId: Long, operationId: String, target: PrivateListeningDeletion): Unit = runner.write {
        lock(userId)
        sql.update(
            "UPDATE language_learning_private_listening_tts t JOIN language_learning_account_deletion d ON t.user_id=d.user_id " +
                "SET t.confirmed=TRUE WHERE t.user_id=? AND d.operation_id=? AND d.status='PENDING' " +
                "AND t.handle=? AND t.deletion_id=? AND t.confirmed=FALSE",
            userId, operationId, target.segment.handle, target.deletionId,
        )
    }

    /** 접수 키와 삭제 키에 업무 식별자·본문을 넣지 않는다. */
    private fun randomId(): String = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

    private fun identityConflict(): Nothing = throw ModelExecutionFailure("PRIVATE_TTS_IDENTITY_CONFLICT", 502, false)
}
