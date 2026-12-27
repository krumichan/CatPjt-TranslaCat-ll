package jp.co.translacat.languagelearning.features.accountdeletion

import jp.co.translacat.languagelearning.features.accountdeletion.application.*
import jp.co.translacat.languagelearning.features.accountdeletion.infrastructure.ExposedAccountDeletionStore
import jp.co.translacat.languagelearning.features.accountdeletion.infrastructure.ExposedPrivateListeningTtsJournal
import jp.co.translacat.languagelearning.shared.ai.ListeningTtsOwner
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import jp.co.translacat.languagelearning.shared.ai.PrivateListeningDeletion
import jp.co.translacat.languagelearning.features.listening.application.PrivateListeningAudioKey
import jp.co.translacat.languagelearning.features.listening.application.PrivateListeningCacheDecision
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningAudioState
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningJob
import jp.co.translacat.languagelearning.features.listening.infrastructure.persistence.ExposedListeningUnitOfWork
import jp.co.translacat.languagelearning.features.listening.infrastructure.persistence.ExposedPrivateListeningAudioCache
import kotlinx.serialization.json.buildJsonObject
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import jp.co.translacat.languagelearning.features.learner.domain.exception.LearnerUnavailableException
import jp.co.translacat.languagelearning.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository
import jp.co.translacat.languagelearning.features.leveltest.infrastructure.storage.LocalLevelTestAudioStore
import jp.co.translacat.languagelearning.features.speaking.infrastructure.LocalSpeakingAudioStore
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.*
import java.sql.Connection
import java.nio.file.Files
import java.nio.file.Path
import java.time.*
import java.util.*
import kotlin.test.*

/** 운영 catalog를 입력받지 않는 기존 LocalScratchMysql의 무작위 신규 DB만 사용한다. */
class AccountDeletionPersistenceIntegrationTest {
    private val learnerRepository = ExposedLearnerRepository {}

    private val now = Instant.parse("2026-10-23T03:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun `FK 전체 개인 그래프의 실제 바이트와 행을 지우고 다른 소유자와 정적 자료는 보존한다`() = LocalScratchMysql.use { scratch ->
        DatabaseFactory(scratch.settings()).use { factory ->
            runBlocking {
                // 준비: migration FK 그래프에서 독립적으로 발견한 각 개인 테이블에 A/B 합성 행을 넣는다.
                val fixture = scratch.connect().use { connection -> LearningDeletionFixture(connection).also { it.seed(73001); it.seed(73002) } }
                val work = JdbcTransactionRunner(factory.database, 2)
                val store = ExposedAccountDeletionStore(work, clock)
                val deleted = mutableSetOf<AccountDeletionObject>()
                val files = deletionAudioFixture(scratch.connect().use { connection ->
                    fixture.audio(connection, 73001) + fixture.audio(connection, 73002)
                })
                val level = LocalLevelTestAudioStore(files.resolve("level"))
                val speaking = LocalSpeakingAudioStore(files.resolve("speaking"))
                val service = AccountDeletionService(store, {
                    if (it.kind == "LEVEL_TEST") level.delete(it.key) else speaking.delete(it.key)
                    deleted += it
                }, clock = clock)
                val request = AccountDeletionRequest(UUID.randomUUID().toString(), now.toString())
                assertTrue(store.ready())

                // 실행: pending 객체를 실제 삭제 성공으로 응답하는 합성 저장소를 주입한다.
                val result = service.delete(73001, request)

                // 검증: 독립 schema 그래프의 모든 개인 테이블과 B의 원문을 비교한다.
                assertEquals("COMPLETED", result.status)
                scratch.connect().use { connection ->
                    fixture.assertErased(connection, 73001)
                    fixture.assertPreserved(connection, 73002)
                    fixture.audio(connection, 73002).forEach { target ->
                        assertContentEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(files.resolve(if (target.kind == "LEVEL_TEST") "level" else "speaking").resolve(target.key)))
                    }
                    assertEquals("DELETED", connection.query("SELECT status FROM language_learning_learner WHERE user_id=73001").single().single())
                    assertEquals("ACTIVE", connection.query("SELECT status FROM language_learning_learner WHERE user_id=73002").single().single())
                }
                assertTrue(deleted.any { it.kind == "LEVEL_TEST" })
                assertTrue(deleted.any { it.kind == "SPEAKING" })
                deleted.forEach { target -> assertFalse(Files.exists(files.resolve(if (target.kind == "LEVEL_TEST") "level" else "speaking").resolve(target.key))) }
                assertEquals(result, service.delete(73001, request))
                assertFailsWith<LearnerUnavailableException> { work.write {
                    ExposedLearnerRepository {}.ensureAndLock(73001, LocalDateTime.ofInstant(now, ZoneOffset.UTC)).requireActive()
                } }
                assertFailsWith<AccountDeletionFailure> { service.delete(73001, request.copy(operationId = UUID.randomUUID().toString())) }
            }
        }
    }

    /** 실제 MySQL에서 선택 설정, 재기동 후 구간 복구, 계정 동결과 완료 확인을 함께 검증한다. */
    @Test
    fun privateListeningJournalBlocksCompletionAndPreservesOtherOwner() = LocalScratchMysql.use { scratch ->
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            val transactions = JdbcTransactionRunner(factory.database, 2)
            val firstJournal = ExposedPrivateListeningTtsJournal(transactions, learnerRepository, clock)
            val owner = ListeningTtsOwner(77401, 91, now)
            val other = ListeningTtsOwner(77402, 92, now)
            val deadline = now.plusSeconds(40)
            val operation = AccountDeletionRequest(UUID.randomUUID().toString(), now.toString())

            // 전환 이전과 비활성에서는 일반 경로를 유지한다. 활성 대상은 모든 구간을 미리 저장한다.
            assertNull(firstJournal.reserve(owner, 2, deadline, null, false))
            assertNull(firstJournal.reserve(owner, 2, deadline, now.plusSeconds(1), false))
            assertFailsWith<ModelExecutionFailure> { firstJournal.reserve(owner, 2, deadline, now, true) }
            val reserved = assertNotNull(firstJournal.reserve(owner, 2, deadline, now, false))
            val otherSegments = assertNotNull(firstJournal.reserve(other, 1, deadline, now, false))
            assertEquals(2, reserved.map { it.handle }.toSet().size)
            assertTrue(reserved.all { it.handle.matches(Regex("p1\\.ll\\.[0-9]{13}\\.[0-9a-f]{32}")) })
            firstJournal.remember(owner, reserved.first().handle, "a".repeat(32))

            // 새 원장에서 동일 핸들과 기한을 되찾는다. 타인과 길이 불일치를 거부한다.
            val restarted = ExposedPrivateListeningTtsJournal(transactions, learnerRepository, clock)
            val restored = assertNotNull(restarted.reserve(owner, 2, deadline.plusSeconds(20), null, true))
            assertEquals(reserved.map { it.handle }, restored.map { it.handle })
            assertEquals(reserved.map { it.deadline }, restored.map { it.deadline })
            assertEquals("a".repeat(32), restored.first().providerJobId)
            assertFailsWith<ModelExecutionFailure> {
                restarted.reserve(other.copy(jobId = owner.jobId), 2, deadline, now, false)
            }
            assertFailsWith<ModelExecutionFailure> { restarted.reserve(owner, 1, deadline, now, false) }

            // Core가 쓰는 서비스 진입점에서 영수증 전에는 PENDING이며 실행·저장을 동결한다.
            val store = ExposedAccountDeletionStore(transactions, clock)
            var attest = false
            val sent = mutableListOf<String>()
            val service = AccountDeletionService(store, {}, clock = clock, deletePrivateSpeech = { user, id ->
                restarted.clearPending(user, id) { entry ->
                    sent += entry.segment.handle
                    attest
                }
            })
            assertEquals("PENDING", service.delete(owner.userId, operation).status)
            assertEquals(reserved.map { it.handle }, sent)
            assertFailsWith<LearnerUnavailableException> { restarted.requireActive(owner, reserved.first().handle) }
            restarted.clearPending(other.userId, operation.operationId) { error("foreign deletion dispatched") }
            assertEquals("PENDING", service.delete(owner.userId, operation).status)
            assertEquals(reserved.map { it.handle } + reserved.map { it.handle }, sent)

            attest = true
            val finished = service.delete(owner.userId, operation)
            assertEquals("COMPLETED", finished.status)
            assertEquals(finished, service.delete(owner.userId, operation))
            assertEquals(otherSegments, restarted.reserve(other, 1, deadline, now, false))
            scratch.connect().use { connection ->
                assertEquals(listOf(listOf("0")), connection.query(
                    "SELECT COUNT(*) FROM language_learning_private_listening_tts WHERE user_id=?", owner.userId,
                ))
            }
        } }
    }

    /** DB 재시작·만료를 가로질러 같은 사용자만 한 WAV를 공유하고 취소 시 예전 작업자가 결과를 등록하지 못한다. */
    @Test
    fun privateListeningCacheConvergesAndIsRemovedWithTheOwningAccount() = LocalScratchMysql.use { scratch ->
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            val instant = AtomicReference(now)
            val ticker = object : Clock() {
                override fun instant(): Instant = instant.get()
                override fun getZone(): ZoneId = ZoneOffset.UTC
                override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
            }
            val runner = JdbcTransactionRunner(factory.database, 4)
            val work = ExposedListeningUnitOfWork(runner, ticker)
            val cache = ExposedPrivateListeningAudioCache(runner, learnerRepository, { null }, false, ticker)
            val journal = ExposedPrivateListeningTtsJournal(runner, learnerRepository, ticker)
            val key = PrivateListeningAudioKey("a".repeat(64), "profile-a")
            val first = ListeningTtsOwner(77701, 121, now)
            val second = first.copy(jobId = 122)
            val other = ListeningTtsOwner(77702, 123, now)
            fun job(value: ListeningTtsOwner) = ListeningJob(
                value.jobId, value.userId, 1, "TTS", "job-" + value.jobId, buildJsonObject {},
                UUID.randomUUID().toString(), status = "RUNNING",
            )
            val firstJob = job(first)
            val secondJob = job(second)

            // 서로 다른 작업이 동시에 들어와도 같은 소유자와 입력에서는 하나만 합성을 확보한다.
            val choices = awaitAll(
                async { cache.reserve(firstJob, first, key) },
                async { cache.reserve(secondJob, second, key) },
            )
            assertEquals(1, choices.count { it is PrivateListeningCacheDecision.Synthesize })
            assertEquals(1, choices.count { it is PrivateListeningCacheDecision.Wait })
            val original = choices.filterIsInstance<PrivateListeningCacheDecision.Synthesize>().single().lease
            val firstHandles = assertNotNull(journal.reserve(original.owner, 1, now.plusSeconds(40), now, false))
            instant.set(now.plusSeconds(66))
            val restarted = ExposedPrivateListeningAudioCache(runner, learnerRepository, { null }, false, ticker)
            val retryJob = if (original.token == firstJob.token) secondJob else firstJob
            val retryOwner = if (retryJob.id == secondJob.id) second else first
            val retried = assertIs<PrivateListeningCacheDecision.Synthesize>(restarted.reserve(retryJob, retryOwner, key))
            assertEquals(original.owner.jobId, retried.lease.owner.jobId)
            assertFalse(restarted.renew(original))
            assertEquals(firstHandles, journal.reserve(retried.lease.owner, 1, now.plusSeconds(100), now, false))

            // 실제 WAV 행과 포인터를 같이 확정한다. 다른 계정과 다른 프로필 키의 합성은 독립이다.
            val blob = byteArrayOf(1, 2, 3)
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(blob))
            val id = work.write(first.userId) {
                assertFalse(restarted.canPublish(original, nowUtc))
                assertTrue(restarted.canPublish(retried.lease, nowUtc))
                val id = allocateId()
                val retention = nowUtc.plusSeconds(40)
                insertAudio(ListeningAudioState(id, first.userId, 501, 0, "audio/wav", digest, blob, retention, null))
                restarted.publish(retried.lease, id, retention)
                id
            }
            val reusable = assertIs<PrivateListeningCacheDecision.Reuse>(restarted.reserve(firstJob, first, key))
            assertEquals(id, reusable.audioId)
            work.write(first.userId) {
                val aliasRetention = nowUtc.plusSeconds(70)
                extendAudio(first.userId, id, aliasRetention)
                restarted.retainReuse(first.userId, reusable, aliasRetention)
            }
            work.write(other.userId) { assertFalse(restarted.canReuse(other.userId, reusable, nowUtc)) }
            assertIs<PrivateListeningCacheDecision.Synthesize>(restarted.reserve(job(other), other, key))
            val changed = key.copy(digest = "b".repeat(64), profile = "profile-b")
            assertIs<PrivateListeningCacheDecision.Synthesize>(restarted.reserve(secondJob, second, changed))

            // 만료된 WAV는 빌려주지 않는다. 발행 정지에서도 미확인 원래 TTS 구간은 탈퇴 완료를 막는다.
            instant.set(now.plusSeconds(110))
            work.write(first.userId) { expireAudio(first.userId) }
            assertEquals(reusable, restarted.reserve(firstJob, first, key))
            instant.set(now.plusSeconds(140))
            val replacement = assertIs<PrivateListeningCacheDecision.Synthesize>(restarted.reserve(firstJob, first, key))
            assertNotEquals(original.entryId, replacement.lease.entryId)
            val paused = ExposedPrivateListeningAudioCache(runner, learnerRepository, { null }, true, ticker)
            assertEquals(PrivateListeningCacheDecision.Uncached, paused.reserve(firstJob, first, key.copy(digest = "c".repeat(64))))
            val store = ExposedAccountDeletionStore(runner, ticker)
            val operation = UUID.randomUUID().toString()
            store.prepare(first.userId, operation, ticker.instant())
            assertFailsWith<LearnerUnavailableException> { restarted.renew(replacement.lease) }
            assertEquals("PENDING", store.finish(first.userId, operation).status)
            journal.clearPending(first.userId, operation) { true }
            assertEquals("COMPLETED", store.finish(first.userId, operation).status)
            scratch.connect().use { db ->
                assertEquals(listOf(listOf("0")), db.query("SELECT COUNT(*) FROM language_learning_private_listening_cache WHERE user_id=?", first.userId))
                assertEquals(listOf(listOf("1")), db.query("SELECT COUNT(*) FROM language_learning_private_listening_cache WHERE user_id=?", other.userId))
            }
        } }
    }

    /** 복구 기한이 지난 대기 항목이 쌓여도 새 합성이 시작되고, 탈퇴 시 기존 원격 핸들을 확인한다. */
    @Test
    fun privateListeningCacheExpiresBacklogAndKeepsRemoteDeletionHandles() = LocalScratchMysql.use { scratch ->
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            val instant = AtomicReference(now)
            val ticker = object : Clock() {
                override fun instant(): Instant = instant.get()
                override fun getZone(): ZoneId = ZoneOffset.UTC
                override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
            }
            val runner = JdbcTransactionRunner(factory.database, 4)
            val cache = ExposedPrivateListeningAudioCache(runner, learnerRepository, { null }, false, ticker)
            val journal = ExposedPrivateListeningTtsJournal(runner, learnerRepository, ticker)
            val owner = ListeningTtsOwner(77711, 171, now)
            val key = PrivateListeningAudioKey("b".repeat(64), "profile-a")
            val job = ListeningJob(owner.jobId, owner.userId, 1, "TTS", "expired-cache", buildJsonObject {},
                UUID.randomUUID().toString(), status = "RUNNING")
            val first = assertIs<PrivateListeningCacheDecision.Synthesize>(cache.reserve(job, owner, key)).lease
            val previous = assertNotNull(journal.reserve(first.owner, 1, now.plusSeconds(40), now, false)).single()

            // 재생 WAV가 전혀 없는 장애 적체를 실제 DB에 저장한다. 원래 개인 음성 원장은 한 건만 존재한다.
            scratch.connect().use { db ->
                db.prepareStatement("INSERT INTO language_learning_private_listening_cache " +
                    "(user_id,identity_version,input_digest,resume_until) VALUES(?,0,?,?)").use { st ->
                    for (index in 1..130) {
                        st.setLong(1, owner.userId)
                        st.setString(2, index.toString(16).padStart(64, '0'))
                        st.setObject(3, LocalDateTime.ofInstant(now.plusSeconds(600), ZoneOffset.UTC))
                        st.addBatch()
                    }
                    st.executeBatch()
                }
            }
            instant.set(now.plusSeconds(601))
            val retryJob = job.copy(token = UUID.randomUUID().toString())
            val next = assertIs<PrivateListeningCacheDecision.Synthesize>(cache.reserve(retryJob, owner, key)).lease
            assertNotEquals(first.entryId, next.entryId)
            assertFalse(cache.renew(first))
            cache.expire()
            cache.expire()
            scratch.connect().use { db ->
                assertEquals(listOf(listOf("1")), db.query(
                    "SELECT COUNT(*) FROM language_learning_private_listening_cache WHERE user_id=?", owner.userId,
                ))
            }

            // 오래된 인덱스만 지워진다. 기존 난수 핸들은 같은 사용자 탈퇴에서 조회·확인할 수 있다.
            val store = ExposedAccountDeletionStore(runner, ticker)
            val operation = UUID.randomUUID().toString()
            store.prepare(owner.userId, operation, ticker.instant())
            assertEquals("PENDING", store.finish(owner.userId, operation).status)
            val remote = mutableListOf<String>()
            journal.clearPending(owner.userId, operation) { remote += it.segment.handle; true }
            assertEquals(listOf(previous.handle), remote)
            assertEquals("COMPLETED", store.finish(owner.userId, operation).status)
        } }
    }

    /** 앞선 20개가 실패해도 다음 호출에는 새 구간부터 보내고, 남은 구간이 있을 때는 탈퇴를 보류한다. */
    @Test
    fun privateListeningSweepReachesLaterHandleDespiteRepeatedFailures() = LocalScratchMysql.use { scratch ->
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            val runner = JdbcTransactionRunner(factory.database, 2)
            val store = ExposedAccountDeletionStore(runner, clock)
            val journal = ExposedPrivateListeningTtsJournal(runner, learnerRepository, clock)
            val owner = ListeningTtsOwner(77501, 101, now)
            val other = ListeningTtsOwner(77502, 102, now)
            val segments = assertNotNull(journal.reserve(owner, 21, now.plusSeconds(40), now, false))
            val otherSegment = assertNotNull(journal.reserve(other, 1, now.plusSeconds(40), now, false)).single()
            val operation = AccountDeletionRequest(UUID.randomUUID().toString(), now.toString())
            val otherOperation = UUID.randomUUID().toString()
            store.prepare(other.userId, otherOperation, now)
            val seen = mutableListOf<String>()
            val healthy = segments.last().handle
            val service = AccountDeletionService(store, {}, clock = clock, deletePrivateSpeech = { user, op ->
                journal.clearPending(user, op) { target ->
                    // 서비스의 DB 진입이 가능해야 하므로 이 콜백에는 기존 트랜잭션이 남아 있으면 안 된다.
                    assertEquals(0, store.activeWrites(user))
                    seen += target.segment.handle
                    if (target.segment.handle != healthy) throw IllegalStateException("synthetic provider unavailable")
                    true
                }
            })

            // 첫 호출은 실패 20개만 처리한다. 같은 작업의 두 번째 호출에는 마지막 구간이 우선 처리된다.
            assertEquals("PENDING", service.delete(owner.userId, operation).status)
            assertEquals(segments.dropLast(1).map { it.handle }, seen)
            seen.clear()
            val partial = service.delete(owner.userId, operation)
            assertEquals("PENDING", partial.status)
            assertEquals(20, partial.pendingObjects)
            assertEquals(healthy, seen.first())
            assertEquals(20, seen.distinct().size)

            // 다른 사용자가 실제로 삭제 중이어도 틀린 operation으로는 구간을 고르지 않는다.
            journal.clearPending(other.userId, operation.operationId) { error("foreign deletion dispatched") }
            val otherSeen = mutableListOf<String>()
            journal.clearPending(other.userId, otherOperation) { target ->
                otherSeen += target.segment.handle
                false
            }
            assertEquals(listOf(otherSegment.handle), otherSeen)
            journal.clearPending(owner.userId, operation.operationId) { true }
            assertEquals("COMPLETED", store.finish(owner.userId, operation.operationId).status)
            assertEquals("PENDING", store.finish(other.userId, otherOperation).status)
        } }
    }

    /** 첫 HTTP가 취소되어도 새 DB 연결에서 뒤의 구간을 먼저 진행하고 원래 키를 다시 확인한다. */
    @Test
    fun privateListeningSweepRecoversAfterCancellationWithSameKey() = LocalScratchMysql.use { scratch ->
        val owner = ListeningTtsOwner(77601, 111, now)
        val operation = UUID.randomUUID().toString()
        val sent = mutableListOf<PrivateListeningDeletion>()
        val expected = mutableListOf<String>()
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            val runner = JdbcTransactionRunner(factory.database, 2)
            val store = ExposedAccountDeletionStore(runner, clock)
            val journal = ExposedPrivateListeningTtsJournal(runner, learnerRepository, clock)
            expected += assertNotNull(journal.reserve(owner, 3, now.plusSeconds(40), now, false)).map { it.handle }
            store.prepare(owner.userId, operation, now)

            // 전체 호출 기한이 취소되는 경우처럼 첫 구간을 가져온 뒤 완료 확인 전에 강제로 중단한다.
            assertFailsWith<CancellationException> {
                journal.clearPending(owner.userId, operation) {
                    sent += it
                    throw CancellationException("synthetic interrupted HTTP")
                }
            }
            assertEquals(listOf(expected.first()), sent.map { it.segment.handle })
            assertEquals(3, store.finish(owner.userId, operation).pendingObjects)
        } }

        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            val runner = JdbcTransactionRunner(factory.database, 2)
            val store = ExposedAccountDeletionStore(runner, clock)
            val journal = ExposedPrivateListeningTtsJournal(runner, learnerRepository, clock)

            // 재시작 뒤 미시도 구간을 처리하고, 중단된 구간은 동일 삭제 키를 사용해 다시 확인한다.
            journal.clearPending(owner.userId, operation) {
                sent += it
                true
            }
            assertEquals(listOf(expected[0], expected[1], expected[2], expected[0]), sent.map { it.segment.handle })
            assertEquals(sent.first().deletionId, sent.last().deletionId)
            assertEquals("COMPLETED", store.finish(owner.userId, operation).status)
        } }
    }

    @Test
    fun `다른 사용자가 참조한 개인 생성 catalog는 원문을 소거하고 고정된 타인 문항은 보존한다`() = LocalScratchMysql.use { scratch ->
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            // 준비: B의 고정 문항은 A의 생성 catalog를 참조하되 자신의 스냅샷 본문을 가진다.
            val fixture = scratch.connect().use { connection -> LearningDeletionFixture(connection).also {
                it.seed(76001); it.seed(76002); it.shareCatalog(connection, 76001, 76002)
            } }
            val store = ExposedAccountDeletionStore(JdbcTransactionRunner(factory.database, 2), clock)
            val service = AccountDeletionService(store, {}, clock = clock)

            // 실행
            assertEquals("COMPLETED", service.delete(76001, AccountDeletionRequest(UUID.randomUUID().toString(), now.toString())).status)

            // 검증: FK를 보존하면서 개인 catalog 내용은 지우며 B의 frozen 원문/답안은 바꾸지 않는다.
            scratch.connect().use { connection ->
                fixture.assertErased(connection, 76001)
                fixture.assertPreserved(connection, 76002)
                assertEquals(listOf(listOf("RETIRED", "{}", "deleted-owner", "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a")), connection.query(
                    "SELECT review_status,content_json,topic_key,content_hash FROM language_learning_curated_writing_catalog WHERE id='gen-fixture-76001'"))
            }
            assertFalse(store.isUserAvailable(76001))
            assertTrue(store.isUserAvailable(76002))
            assertTrue(store.isUserAvailable(76003))
            assertFalse(store.isSessionActive("76001"))
            assertTrue(store.isSessionActive("76002"))
        } }
    }

    @Test
    fun `파일 삭제 실패와 재시작은 pending을 유지하고 업로드 종료 후 같은 키만 회수한다`() = LocalScratchMysql.use { scratch ->
        val operation = UUID.randomUUID().toString()
        val key = AccountDeletionObject("SPEAKING", "${UUID.randomUUID()}.audio")
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            // 준비
            val store = ExposedAccountDeletionStore(JdbcTransactionRunner(factory.database, 2), clock)
            store.beginAudioWrite(74001, key)
            val service = AccountDeletionService(store, { error("synthetic-storage-failure") }, clock = clock)

            // 실행과 검증: freeze 전에 시작한 쓰기가 있으면 아직 완료/파일 삭제를 허용하지 않는다.
            val response = service.delete(74001, AccountDeletionRequest(operation, now.toString()))
            assertEquals("PENDING", response.status)
            store.endAudioWrite(74001, key)
            assertEquals("PENDING", service.delete(74001, AccountDeletionRequest(operation, now.toString())).status)
            assertFailsWith<LearnerUnavailableException> { store.beginAudioWrite(74001, key.copy(key = "${UUID.randomUUID()}.audio")) }
        } }
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            // 실행: 새 pool/서비스에서도 같은 영속 operation과 키를 복구한다.
            val removed = mutableListOf<AccountDeletionObject>()
            val store = ExposedAccountDeletionStore(JdbcTransactionRunner(factory.database, 2), clock)
            val service = AccountDeletionService(store, { removed += it }, clock = clock)
            val response = service.delete(74001, AccountDeletionRequest(operation, now.toString()))

            // 검증
            assertEquals("COMPLETED", response.status)
            assertEquals(listOf(key), removed)
        } }
    }

    @Test
    fun `진행 중 쓰기 취소와 동일 키 경합은 타 소유자 파일을 바꾸지 않는다`() = LocalScratchMysql.use { scratch ->
        DatabaseFactory(scratch.settings()).use { factory -> runBlocking {
            // 준비
            val store = ExposedAccountDeletionStore(JdbcTransactionRunner(factory.database, 2), clock)
            val target = AccountDeletionObject("LEVEL_TEST", "${UUID.randomUUID()}.wav")
            store.beginAudioWrite(75001, target)

            // 실행과 검증
            assertFailsWith<AccountDeletionFailure> { store.beginAudioWrite(75001, target) }
            assertFailsWith<AccountDeletionFailure> { store.beginAudioWrite(75002, target) }
            store.endAudioWrite(75001, target)
            val writes = AccountAudioWrites(store)
            assertFailsWith<CancellationException> { writes.write(75001, target.kind, target.key) { throw CancellationException() } }
            assertEquals(1, store.activeWrites(75001))
            val later = ExposedAccountDeletionStore(JdbcTransactionRunner(factory.database, 2), Clock.offset(clock, Duration.ofDays(30)))
            assertEquals(1, later.activeWrites(75001))
            var deletes = 0
            val service = AccountDeletionService(later, { deletes++ }, clock = Clock.offset(clock, Duration.ofDays(30)))
            assertEquals("PENDING", service.delete(75001, AccountDeletionRequest(UUID.randomUUID().toString(), now.toString())).status)
            assertEquals(0, deletes)
        } }
    }
}

/** FK/NOT NULL/CHECK 정의로 합성 행을 만든다. 삭제 구현의 고정 테이블 목록을 재사용하지 않는다. */
private class LearningDeletionFixture(private val initial: Connection) {
    private data class Column(val name: String, val type: String, val nullable: Boolean, val default: String?, val extra: String, val maximum: Int?, val definition: String)
    private data class Foreign(val column: String, val parent: String, val parentColumn: String)
    private val tables = initial.query("SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'")
        .map { it.single()!! }.filter { it != "flyway_schema_history" }.toSet()
    private val columns = tables.associateWith { table -> initial.query(
        "SELECT COLUMN_NAME,DATA_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA,CHARACTER_MAXIMUM_LENGTH,COLUMN_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION", table,
    ).map { Column(it[0]!!, it[1]!!, it[2] == "YES", it[3], it[4]!!, it[5]?.toIntOrNull(), it[6]!!) } }
    private val foreign = tables.associateWith { table -> initial.query(
        "SELECT COLUMN_NAME,REFERENCED_TABLE_NAME,REFERENCED_COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND REFERENCED_TABLE_NAME IS NOT NULL", table,
    ).map { Foreign(it[0]!!, it[1]!!, it[2]!!) } }
    private val owned = run {
        val set = columns.filterValues { list -> list.any { it.name in setOf("user_id", "owner_user_id") } }.keys.toMutableSet()
        do {
            val before = set.size
            foreign.filterValues { list -> list.any { it.parent in set } }.keys.forEach(set::add)
        } while (set.size != before)
        set - setOf("language_learning_learner", "language_learning_account_deletion", "language_learning_account_deletion_object", "language_learning_audio_write")
    }
    private val rows = mutableMapOf<Pair<String, Long>, Map<String, Any?>>()
    private val original = mutableMapOf<Pair<String, Long>, List<List<String?>>>()

    fun seed(user: Long) {
        assertEquals(60, owned.size, "FK graph coverage changed; update the deletion contract and fixture deliberately")
        assertTrue("language_learning_auto_practice_plan" in owned)
        assertTrue("language_learning_auto_practice_job" in owned)
        assertTrue("language_learning_private_listening_tts" in owned)
        assertTrue("language_learning_private_listening_cache" in owned)
        insert("language_learning_learner", user)
        owned.sorted().forEach { insert(it, user) }
        owned.forEach { table -> original[table to user] = select(initial, table, rows.getValue(table to user)) }
    }

    private fun insert(table: String, user: Long): Map<String, Any?> {
        rows[table to user]?.let { return it }
        val row = linkedMapOf<String, Any?>()
        val checks = initial.query("SELECT c.CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS c JOIN information_schema.TABLE_CONSTRAINTS t " +
            "ON t.CONSTRAINT_SCHEMA=c.CONSTRAINT_SCHEMA AND t.CONSTRAINT_NAME=c.CONSTRAINT_NAME WHERE t.TABLE_SCHEMA=DATABASE() AND t.TABLE_NAME=?", table)
            .joinToString(" ") { it.single().orEmpty() }
        val required = columns.getValue(table).filter { !it.nullable && it.default == null || it.name in setOf("user_id", "owner_user_id", "id", "object_key") }
        for (column in required) {
            val link = foreign.getValue(table).firstOrNull { it.column == column.name && it.parent != table }
            row[column.name] = when {
                column.name in setOf("user_id", "owner_user_id") -> user
                link != null -> insert(link.parent, user)[link.parentColumn]
                table == "language_learning_curated_writing_generation" && column.name == "catalog_id" -> insert("language_learning_curated_writing_catalog", user)["id"]
                column.name == "object_key" -> UUID.nameUUIDFromBytes("$table:$user".toByteArray()).toString() + if ("level_test" in table) ".wav" else ".audio"
                column.name == "id" && column.type in setOf("varchar", "char") -> if ("catalog" in table) "gen-fixture-$user" else UUID.nameUUIDFromBytes("$table:$user".toByteArray()).toString()
                column.name == "id" -> user
                column.name == "user_id" -> user
                column.type in setOf("datetime", "timestamp") -> "2026-10-23 03:00:00.000000"
                column.type == "date" -> "2026-10-23"
                column.type in setOf("json", "text", "longtext", "mediumtext") -> if (column.name.contains("json")) "{}" else "private fixture $user"
                column.type.contains("blob") -> byteArrayOf(1, 2, 3)
                column.type in setOf("bigint", "int", "tinyint", "smallint", "double", "decimal", "float") -> 1
                else -> checkedString(column.name, checks) ?: when {
                    column.name in setOf("status", "review_status") -> if (table == "language_learning_learner") "ACTIVE" else "READY"
                    column.name == "writing_type" -> "TRANSLATION"
                    column.name.endsWith("hash") || column.name.contains("sha256") -> "a".repeat(64)
                    column.type == "enum" -> Regex("'([^']*)'").find(column.definition)!!.groupValues[1]
                    else -> "f$user"
                }.let { value -> column.maximum?.let(value::take) ?: value }
            }
        }
        // 여러 OR 분기를 가진 정책 CHECK는 독립 문자열 추론 대신 지원되는 fixed5 조합을 명시한다.
        if (table == "language_learning_curated_writing_set") {
            row["policy_version"] = "curated-writing-v1"
            row["result_policy"] = "REFERENCE_ONLY"
            row["status"] = "READY"
            row["target_item_count"] = 5
            row["planned_slots_json"] = null
        }

        // 기존 전체 그래프 시험에서는 외부 삭제 확인을 마친 원장만 심는다. 미확인 보류는 전용 시나리오가 검사한다.
        if (table == "language_learning_private_listening_tts") {
            row["job_id"] = user
            row["confirmed"] = true
        }

        // nullable 소유자와 객체 키도 실제 삭제 대상으로 남긴다.
        if (columns.getValue(table).any { it.name == "owner_user_id" }) row["owner_user_id"] = user
        if (table == "language_learning_listening_audio") row["audio_bytes"] = byteArrayOf(1, 2, 3)
        val sql = "INSERT INTO `$table` (${row.keys.joinToString(",") { "`$it`" }}) VALUES (${row.keys.joinToString(",") { "?" }})"
        initial.prepareStatement(sql).use { statement ->
            row.values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            try { statement.executeUpdate() } catch (failure: Exception) { throw AssertionError("Fixture table $table failed: ${failure.message}", failure) }
        }
        rows[table to user] = row
        return row
    }

    private fun checkedString(column: String, checks: String): String? {
        // MySQL 8.4의 CHECK_CLAUSE는 따옴표를 SQL escape로 돌려준다. 실제 허용 문자열만 읽는다.
        val clause = checks.replace("\\'", "'")
        val key = "`?${Regex.escape(column)}`?"
        val equality = Regex("$key\\s*=\\s*(?:_[A-Za-z0-9]+)?'([^']*)'", RegexOption.IGNORE_CASE).find(clause)
        if (equality != null) return equality.groupValues[1]
        val list = Regex("$key\\s+in\\s*\\(([^)]*)\\)", RegexOption.IGNORE_CASE).find(clause)?.groupValues?.get(1) ?: return null
        return Regex("'([^']*)'").find(list)?.groupValues?.get(1)
    }

    private fun select(connection: Connection, table: String, row: Map<String, Any?>): List<List<String?>> {
        val primary = connection.query("SELECT COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND CONSTRAINT_NAME='PRIMARY' ORDER BY ORDINAL_POSITION", table)
            .map { it.single()!! }
        return connection.query("SELECT * FROM `$table` WHERE " + primary.joinToString(" AND ") { "`$it`=?" }, *primary.map { row[it] }.toTypedArray())
    }

    fun assertErased(connection: Connection, user: Long) {
        owned.forEach { table -> assertTrue(select(connection, table, rows.getValue(table to user)).isEmpty(), "$table A data survived") }
    }

    fun assertPreserved(connection: Connection, user: Long) {
        owned.forEach { table -> assertEquals(original.getValue(table to user), select(connection, table, rows.getValue(table to user)), "$table B changed") }
    }

    fun audio(connection: Connection, user: Long): List<AccountDeletionObject> =
        connection.query("SELECT object_key FROM language_learning_level_test_audio WHERE owner_user_id=?", user)
            .map { AccountDeletionObject("LEVEL_TEST", it.single()!!) } +
            connection.query("SELECT a.object_key FROM language_learning_speaking_audio a JOIN language_learning_speaking_session s ON s.id=a.session_id WHERE s.user_id=?", user)
                .map { AccountDeletionObject("SPEAKING", it.single()!!) }

    fun shareCatalog(connection: Connection, owner: Long, other: Long) {
        connection.prepareStatement("UPDATE language_learning_curated_writing_catalog SET content_json='{" +
            "\"private\":\"owner@example.test\"}',topic_key='private-owner' WHERE id=?").use {
            it.setString(1, "gen-fixture-$owner"); it.executeUpdate()
        }
        connection.prepareStatement("UPDATE language_learning_curated_writing_item SET catalog_id=?,public_json='{" +
            "\"text\":\"other-owned frozen study\"}' WHERE user_id=?").use {
            it.setString(1, "gen-fixture-$owner"); it.setLong(2, other); it.executeUpdate()
        }
        owned.forEach { table -> original[table to other] = select(connection, table, rows.getValue(table to other)) }
    }
}

private fun deletionAudioFixture(targets: List<AccountDeletionObject>): Path {
    val parent = Path.of(requireNotNull(System.getenv("LL_DELETION_TEST_OUTPUT_DIR"))).toAbsolutePath().normalize()
    require(Files.isDirectory(parent))
    val root = Files.createTempDirectory(parent, "audio-fixture-")
    targets.forEach { target ->
        val directory = Files.createDirectories(root.resolve(if (target.kind == "LEVEL_TEST") "level" else "speaking"))
        Files.write(directory.resolve(target.key), byteArrayOf(1, 2, 3))
    }
    return root
}

private fun Connection.query(sql: String, vararg values: Any?): List<List<String?>> = prepareStatement(sql).use { statement ->
    values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
    statement.executeQuery().use { result -> buildList {
        while (result.next()) add((1..result.metaData.columnCount).map(result::getString))
    } }
}
