package jp.co.translacat.languagelearning.shared.ai

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import java.net.InetSocketAddress
import java.net.URI
import java.time.Instant
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PrivateListeningAudioKeyTest {
    /** 이전에 확인한 작업이라도 원격 핸들이 만료됐으면 같은 ID를 반복 사용하지 않는다. */
    @Test
    fun knownProviderIdDoesNotHideExpiredRemoteHandle() = runBlocking {
        val service = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        service.createContext("/internal/v1/tts/private/jobs") { exchange ->
            exchange.use {
                methods += it.requestMethod
                val reply = """{"error":"not_found"}""".toByteArray()
                it.responseHeaders.set("Content-Type", "application/json")
                it.sendResponseHeaders(404, reply.size.toLong())
                it.responseBody.write(reply)
            }
        }
        service.start()
        try {
            val base = URI.create("http://127.0.0.1:" + service.address.port)
            val now = Instant.now()
            PrivateListeningTtsClient(base, "synthetic-private-token").use { tts ->
                val old = PrivateListeningSegment("p1.ll.1798254000000." + "c".repeat(32), now, "a".repeat(32))
                val failure = assertFailsWith<ModelExecutionFailure> {
                    tts.open(old, buildJsonObject {}, now.plusSeconds(5), true) {}
                }
                assertEquals("PRIVATE_TTS_RESOLVED_MISSING", failure.code)
            }
            assertEquals(listOf("GET"), methods.toList())
        } finally {
            service.stop(0)
        }
    }

    /** 고정된 실제 합성 값만 키를 결정하고 사용자 구분은 LL 저장소에서 한다. */
    @Test
    fun resolvesSpeakerAndSegmentsBeforeProducingInternalKey() {
        val start = Instant.parse("2026-12-27T03:00:00Z")
        val announced = object : PrivateListeningTtsJournal {
            override suspend fun reserve(
                owner: ListeningTtsOwner, segments: Int, deadline: Instant, cutoverAt: Instant?, paused: Boolean,
            ): List<PrivateListeningSegment>? = error("key derivation must not reserve work")
            override suspend fun requireActive(owner: ListeningTtsOwner, handle: String) = error("no HTTP")
            override suspend fun remember(owner: ListeningTtsOwner, handle: String, providerJobId: String) = error("no HTTP")
        }
        HttpListeningTts(
            "http://127.0.0.1:1", "synthetic-internal-test-token",
            mapOf("first" to "provider-a", "alias" to "provider-a", "second" to "provider-b"),
            journal = announced, privateCutoverAt = start,
        ).use { tts ->
            val owner = ListeningTtsOwner(77, 91, start)
            val command = SpeechSynthesisCommand(
                "検証".repeat(90), "first", "ja-JP", "NORMAL", start.plusSeconds(10), "fixture", true, owner,
            )
            fun digest(value: SpeechSynthesisCommand = command, profile: String = "profile-1", generation: String = "g1") =
                tts.privateAudioDigest(value, profile, generation)
            val ready = assertNotNull(digest())
            assertEquals(ready, digest(command.copy(voice = "alias", language = "ja")))
            assertEquals(ready, digest(command.copy(listeningTtsOwner = owner.copy(userId = 88, jobId = 92))))
            assertNotEquals(ready, digest(command.copy(voice = "second")))
            assertNotEquals(ready, digest(command.copy(speed = "SLOW")))
            assertNotEquals(ready, digest(command.copy(language = "ko")))
            assertNotEquals(ready, digest(command.copy(text = command.text + "。")))
            assertNotEquals(ready, digest(profile = "profile-2"))
            assertNotEquals(ready, digest(generation = "g2"))
            assertNull(digest(command.copy(useListeningPreset = false)))
            assertNull(digest(command.copy(listeningTtsOwner = owner.copy(createdAt = start.minusMillis(1)))))
            assertNull(digest(command.copy(listeningTtsOwner = null)))
        }
    }
}
