package jp.co.translacat.languagelearning.features.listening.infrastructure.persistence

import jp.co.translacat.languagelearning.features.accountdeletion.infrastructure.AccountDeletionSql
import jp.co.translacat.languagelearning.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository
import jp.co.translacat.languagelearning.features.listening.application.PrivateListeningAudioCache
import jp.co.translacat.languagelearning.features.listening.application.PrivateListeningAudioKey
import jp.co.translacat.languagelearning.features.listening.application.PrivateListeningAudioLease
import jp.co.translacat.languagelearning.features.listening.application.PrivateListeningCacheDecision
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningJob
import jp.co.translacat.languagelearning.shared.ai.ListeningTtsOwner
import jp.co.translacat.languagelearning.shared.ai.SpeechSynthesisCommand
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** 동일 계정의 짧은 임대를 발행하고, 성공하면 기존 WAV 한 행만 가리킨다. */
internal class ExposedPrivateListeningAudioCache(
    private val runner: JdbcTransactionRunner,
    private val fingerprint: (SpeechSynthesisCommand) -> PrivateListeningAudioKey?,
    private val paused: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) : PrivateListeningAudioCache {
    private val sql = AccountDeletionSql

    override fun identify(command: SpeechSynthesisCommand): PrivateListeningAudioKey? = fingerprint(command)

    override suspend fun reserve(
        claim: ListeningJob, owner: ListeningTtsOwner, key: PrivateListeningAudioKey,
    ): PrivateListeningCacheDecision = runner.write {
        check(owner.userId == claim.userId && owner.jobId == claim.id)
        val token = checkNotNull(claim.token)
        val now = now()
        val identity = lock(owner.userId, now)
        val record = sql.query(
            "SELECT c.id,c.audio_id,c.lease_token,c.lease_until,c.resume_until, " +
                "(c.available_until>? AND a.retention_until>? AND a.deleted_at IS NULL AND a.audio_bytes IS NOT NULL) " +
                "FROM language_learning_private_listening_cache c LEFT JOIN language_learning_listening_audio a " +
                "ON a.id=c.audio_id AND a.user_id=c.user_id " +
                "WHERE c.user_id=? AND c.identity_version=? AND c.input_digest=? FOR UPDATE",
            now, now, owner.userId, identity, key.digest,
        ) { row ->
            Entry(
                row.getLong(1), row.getObject(2, Long::class.javaObjectType), row.getString(3),
                row.getObject(4, LocalDateTime::class.java), row.getObject(5, LocalDateTime::class.java), row.getBoolean(6),
            )
        }.singleOrNull()

        // 이전 WAV는 같은 계정의 현재 녹음이 살아 있는 경우에만 연결한다. 만료된 캐시만 재생성한다.
        if (record != null && record.audioId != null) {
            if (record.usable) return@write PrivateListeningCacheDecision.Reuse(record.id, record.audioId)
        }
        val leased = record?.leaseUntil?.isAfter(now) == true
        if (record != null && record.audioId == null && leased && record.token != token) {
            return@write PrivateListeningCacheDecision.Wait
        }

        // 회수 구간 안에서는 같은 난수 핸들 집합을 복원한다. 시간이 지난 인덱스만 끝내고 삭제 원장은 보존한다.
        val resume = record?.takeIf { it.audioId == null && (leased || it.resumeUntil.isAfter(now)) }
        val entryId = if (resume != null) resume.id else {
            if (record != null) sql.update(
                "DELETE FROM language_learning_private_listening_cache WHERE id=? AND user_id=?", record.id, owner.userId,
            )
            if (paused) return@write PrivateListeningCacheDecision.Uncached
            sql.update(
                "INSERT INTO language_learning_private_listening_cache(user_id,identity_version,input_digest,resume_until) " +
                    "VALUES(?,?,?,?)",
                owner.userId, identity, key.digest, now.plusMinutes(10),
            )
            sql.query("SELECT LAST_INSERT_ID()") { it.getLong(1) }.single()
        }
        val lease = PrivateListeningAudioLease(entryId, owner.copy(jobId = -entryId), token, key, identity)
        check(writeLease(lease, now) == 1)
        PrivateListeningCacheDecision.Synthesize(lease)
    }

    override suspend fun renew(lease: PrivateListeningAudioLease): Boolean = runner.write {
        val now = now()
        lock(lease.owner.userId, now) == lease.identityVersion &&
            canPublish(lease, now) && writeLease(lease, now) == 1
    }

    override suspend fun releaseTerminal(lease: PrivateListeningAudioLease) = runner.write {
        val now = now()
        if (lock(lease.owner.userId, now) == lease.identityVersion && canPublish(lease, now)) {
            sql.update(
                "DELETE FROM language_learning_private_listening_cache WHERE id=? AND user_id=? AND lease_token=?",
                lease.entryId, lease.owner.userId, lease.token,
            )
        }
        Unit
    }

    override fun canPublish(lease: PrivateListeningAudioLease, now: LocalDateTime): Boolean = sql.count(
        "SELECT COUNT(*) FROM language_learning_private_listening_cache c JOIN language_learning_learner l ON l.user_id=c.user_id " +
            "WHERE c.id=? AND c.user_id=? AND c.identity_version=? AND c.lease_token=? AND c.lease_until>? " +
            "AND c.audio_id IS NULL AND l.identity_version=c.identity_version AND l.status='ACTIVE'",
        lease.entryId, lease.owner.userId, lease.identityVersion, lease.token, now,
    ) == 1

    override fun canReuse(userId: Long, decision: PrivateListeningCacheDecision.Reuse, now: LocalDateTime): Boolean = sql.count(
        "SELECT COUNT(*) FROM language_learning_private_listening_cache c " +
            "JOIN language_learning_listening_audio a ON a.id=c.audio_id AND a.user_id=c.user_id " +
            "JOIN language_learning_learner l ON l.user_id=c.user_id AND l.identity_version=c.identity_version " +
            "WHERE c.id=? AND c.user_id=? AND c.audio_id=? AND c.available_until>? AND a.retention_until>? " +
            "AND a.deleted_at IS NULL AND a.audio_bytes IS NOT NULL AND l.status='ACTIVE'",
        decision.entryId, userId, decision.audioId, now, now,
    ) == 1

    override fun retainReuse(userId: Long, decision: PrivateListeningCacheDecision.Reuse, until: LocalDateTime) {
        sql.update(
            "UPDATE language_learning_private_listening_cache SET available_until=GREATEST(available_until,?) " +
                "WHERE id=? AND user_id=? AND audio_id=?",
            until, decision.entryId, userId, decision.audioId,
        )
    }

    override fun publish(lease: PrivateListeningAudioLease, audioId: Long, retentionUntil: LocalDateTime) {
        // 호출자가 이미 learner와 대상 임대를 확인했다. 원본 WAV 등록과 캐시 링크가 한 트랜잭션에서 끝난다.
        check(sql.update(
            "UPDATE language_learning_private_listening_cache c JOIN language_learning_listening_audio a " +
                "ON a.id=? AND a.user_id=c.user_id SET c.audio_id=a.id,c.available_until=?,c.lease_token=NULL,c.lease_until=NULL " +
                "WHERE c.id=? AND c.user_id=? AND c.identity_version=? AND c.lease_token=? AND c.audio_id IS NULL",
            audioId, retentionUntil, lease.entryId, lease.owner.userId, lease.identityVersion, lease.token,
        ) == 1)
    }

    override suspend fun expire() {
        runner.write {
            val now = now()
            // 인덱스 정리는 WAV나 난수 핸들 원장을 건드리지 않는다. 실행 중인 임대는 그대로 둔다.
            sql.update(
                "DELETE FROM language_learning_private_listening_cache WHERE available_until<=? " +
                    "ORDER BY available_until,id LIMIT 100", now,
            )
            sql.update(
                "DELETE FROM language_learning_private_listening_cache WHERE audio_id IS NULL AND resume_until<=? " +
                    "AND (lease_until IS NULL OR lease_until<=?) ORDER BY resume_until,id LIMIT 100",
                now, now,
            )
        }
    }

    private fun writeLease(lease: PrivateListeningAudioLease, now: LocalDateTime) = sql.update(
        "UPDATE language_learning_private_listening_cache SET lease_token=?,lease_until=? " +
            "WHERE id=? AND user_id=? AND identity_version=? AND audio_id IS NULL",
        lease.token, now.plusSeconds(65), lease.entryId, lease.owner.userId, lease.identityVersion,
    )

    private fun lock(userId: Long, now: LocalDateTime): Long =
        ExposedLearnerRepository {}.ensureAndLock(userId, now).also { it.requireActive() }.identityVersion

    private fun now(): LocalDateTime =
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)

    private data class Entry(
        val id: Long, val audioId: Long?, val token: String?, val leaseUntil: LocalDateTime?,
        val resumeUntil: LocalDateTime, val usable: Boolean,
    )
}
