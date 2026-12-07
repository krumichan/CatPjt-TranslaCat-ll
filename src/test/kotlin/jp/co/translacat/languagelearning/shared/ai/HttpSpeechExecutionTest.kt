package jp.co.translacat.languagelearning.shared.ai

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class HttpSpeechExecutionTest {
    /** 완성된 발화를 한 번 전송하고 오디오 복원, 공급자 호출 한도 및 남은 시간의 전달을 확인한다. */
    @Test
    fun `음성 HTTP는 완성된 발화와 남은 예산만 전달한다`() = runBlocking {
        // 루프백 응답을 고정해 합성 품질과 분리하고 호출 수 및 요청 본문을 기록한다.
        val calls = AtomicInteger()
        var captured: JsonObject? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/internal/v1/speech/synthesize") { exchange ->
            calls.incrementAndGet()
            captured = Json.parseToJsonElement(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)).jsonObject
            val body =
                """{"audioBase64":"AQID","contentType":"audio/wav","durationSeconds":1.0,"provider":"test","model":"test","providerCalls":1}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            HttpSpeechExecution("http://127.0.0.1:${server.address.port}", "synthetic-key").use { client ->
                // 전송 직전에 기한을 정해 절대 시각이 남은 밀리초로 바뀌는지 검사한다.
                val response = client.synthesize(command(Instant.now().plusSeconds(10)))

                // 오디오 바이트와 입력 계약을 대조한다. 전송에 걸린 시간만큼 예산은 감소할 수 있다.
                assertContentEquals(byteArrayOf(1, 2, 3), response.audioBytes)
                assertEquals(1, calls.get())
                assertEquals("Synthetic speech", captured?.get("text")?.jsonPrimitive?.content)
                assertEquals(1, captured?.get("maxProviderCalls")?.jsonPrimitive?.int)
                assertTrue(checkNotNull(captured).getValue("remainingMilliseconds").jsonPrimitive.long in 1L..10_000L)
            }
        } finally {
            server.stop(0)
        }
    }

    /** 만료한 명령은 연결 오류보다 기한 오류를 먼저 반환하며 호출자가 재시도할 수 없음을 확인한다. */
    @Test
    fun `만료된 deadline은 HTTP를 호출하지 않는다`() = runBlocking {
        // 합성 서버를 열지 않고 호출해 연결 오류와 기한 오류를 구별한다.
        HttpSpeechExecution("http://127.0.0.1:1", "synthetic-key").use { client ->
            // 이미 만료된 시각으로 호출해 전송 시간이나 대기 시간에 의존하지 않는다.
            val failure = assertFailsWith<ModelExecutionFailure> {
                client.synthesize(command(Instant.EPOCH))
            }

            // 호출자가 재시도를 결정하는 코드와 플래그를 확인한다.
            assertEquals("SPEECH_DEADLINE_EXCEEDED", failure.code)
            assertEquals(false, failure.retryable)
        }
    }

    private fun command(deadline: Instant) = SpeechSynthesisCommand(
        "Synthetic speech", "marin", "en", "NORMAL", deadline, "synthetic-tts",
    )
}
