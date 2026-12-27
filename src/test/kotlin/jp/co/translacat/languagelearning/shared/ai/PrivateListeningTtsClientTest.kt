package jp.co.translacat.languagelearning.shared.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.URI
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PrivateListeningTtsClientTest {
    private val handle = "p1.ll.1798254000000." + "d".repeat(32)
    private val operation = "e".repeat(32)
    private val jobId = "a".repeat(32)
    private val token = "test-only-internal-token"
    private val requests = CopyOnWriteArrayList<Triple<String, String, String?>>()

    /** 접수 결과를 잃은 재시작에서는 저장한 핸들로 같은 job을 읽는다. */
    @Test
    fun restoresAcceptedJobWithoutPostingAgain() = runBlocking {
        usingClient({ exchange -> exchange.reply(200, job()) }) { client ->
            val deadline = Instant.now().plusSeconds(8)
            val restored = client.open(PrivateListeningSegment(handle, deadline), buildJsonObject {}, deadline, false) {}
            assertEquals(jobId, restored)
            assertEquals(listOf(Triple("GET", handle, null)), requests.toList())
        }
    }

    /** 같은 핸들을 제출하고 계정 동결 또는 발행 정지 후에는 접수를 생략한다. */
    @Test
    fun onlyPostsTheReservedHandleWhenAllowed() = runBlocking {
        usingClient({ exchange ->
            when (exchange.requestMethod) {
                "GET" -> exchange.reply(404, """{"error":"not_found"}""")
                "POST" -> exchange.reply(202, job())
                else -> exchange.reply(405, "{}")
            }
        }) { client ->
            val deadline = Instant.now().plusSeconds(8)
            val segment = PrivateListeningSegment(handle, deadline)
            val body = buildJsonObject { put("text", "합성 시험") }
            assertEquals(jobId, client.open(segment, body, deadline, true) {})
            assertFailsWith<ModelExecutionFailure> { client.open(segment, body, deadline, false) {} }
            var ownershipChecks = 0
            assertFailsWith<IllegalStateException> {
                client.open(segment, body, deadline, true) {
                    if (++ownershipChecks == 2) error("synthetic account frozen after lookup")
                }
            }
            assertEquals(listOf("GET", "POST", "GET", "GET"), requests.map { it.first })
            assertTrue(requests.all { it.second == handle })
        }
    }

    /** DELETE가 200을 반환해도 같은 작업의 독립 GET이 확인하기 전에는 보류한다. */
    @Test
    fun requiresSeparateGetToConfirmDeletion() = runBlocking {
        var ready = false
        usingClient({ exchange ->
            val deleted = exchange.requestMethod == "DELETE" || ready
            exchange.reply(if (deleted) 200 else 202, receipt(operation, deleted))
        }) { client ->
            val target = PrivateListeningDeletion(PrivateListeningSegment(handle, Instant.EPOCH, jobId), operation)
            assertFalse(client.delete(target))
            ready = true
            assertTrue(client.delete(target))
            assertEquals(listOf("DELETE", "GET", "DELETE", "GET"), requests.map { it.first })
            assertTrue(requests.all { it.second == handle && it.third == operation })
        }
    }

    /** 다른 작업·작업 ID·자료형 및 구버전의 404는 증거로 받아들이지 않는다. */
    @Test
    fun rejectsConflictingOrUnavailableDeletionProof() = runBlocking {
        val replies = listOf(
            200 to receipt("f".repeat(32), true),
            200 to receipt(operation, true).replace(jobId, "b".repeat(32)),
            200 to receipt(operation, true).replace("true", "\"true\""),
            404 to """{"error":"not_found"}""",
        )
        for ((code, body) in replies) {
            usingClient({ exchange ->
                if (exchange.requestMethod == "DELETE") exchange.reply(200, receipt(operation, true))
                else exchange.reply(code, body)
            }) { client ->
                val target = PrivateListeningDeletion(PrivateListeningSegment(handle, Instant.EPOCH, jobId), operation)
                assertFailsWith<ModelExecutionFailure> { client.delete(target) }
            }
        }
    }

    private fun job(): String = """{"consumer":"ll","job_id":"$jobId"}"""

    private fun receipt(op: String, complete: Boolean): String =
        """{"consumer":"ll","job_id":"$jobId","handle":"$handle","version":"private-v1","operation_id":"$op","complete":$complete}"""

    /** 사용자의 실제 세션으로 나가지 않는 루프백 내부 TTS 대역을 생성하고 요청 계약을 기록한다. */
    private suspend fun usingClient(handleRequest: (HttpExchange) -> Unit, verify: suspend (PrivateListeningTtsClient) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/internal/v1/tts/private/jobs") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                if (it.requestHeaders.getFirst("Authorization") != "Bearer $token") {
                    it.reply(401, "{}")
                } else {
                    requests.add(Triple(it.requestMethod, it.requestHeaders.getFirst("Idempotency-Key"),
                        it.requestHeaders.getFirst("X-TTS-Deletion-Id")))
                    handleRequest(it)
                }
            }
        }
        server.start()
        try {
            PrivateListeningTtsClient(URI.create("http://127.0.0.1:" + server.address.port), token).use { verify(it) }
        } finally {
            server.stop(0)
        }
    }

    private fun HttpExchange.reply(status: Int, json: String) {
        val body = json.toByteArray()
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, body.size.toLong())
        responseBody.write(body)
    }
}
