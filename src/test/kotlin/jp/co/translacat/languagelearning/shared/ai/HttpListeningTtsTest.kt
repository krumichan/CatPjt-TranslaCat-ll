package jp.co.translacat.languagelearning.shared.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HttpListeningTtsTest {
    /** 제출을 재시도해도 같은 구간 job을 사용하고 두 PCM 구간을 하나의 WAV로 내보낸다. */
    @Test
    fun joinsSegmentsAndReusesTheirKeys() = runBlocking {
        // 준비: 공백 없이 161 코드포인트인 원문과 인증을 요구하는 내부 TTS 대역을 만든다.
        val text = "語".repeat(160) + "🗣"
        val received = CopyOnWriteArrayList<Pair<String, String>>()
        val created = ConcurrentHashMap.newKeySet<String>()
        val wave = waveFixture()

        // 첫 제출은 큐에 넣고, 같은 키로 다시 제출하면 기존 작업의 완료 상태를 돌려준다.
        withServer { request ->
            if (request.requestHeaders.getFirst("Authorization") != "Bearer $TOKEN") {
                request.reply(401)
                return@withServer
            }
            val path = request.requestURI.path
            when {
                request.requestMethod == "POST" -> {
                    val key = request.requestHeaders.getFirst("Idempotency-Key")
                    val body = Json.parseToJsonElement(
                        request.requestBody.readAllBytes().decodeToString()
                    ).jsonObject
                    received.add(key to body.getValue("text").jsonPrimitive.content)

                    val id = key.substringAfterLast(':').padStart(32, '0')
                    val first = created.add(key)
                    request.reply(if (first) 202 else 200, status(id, if (first) "queued" else "succeeded"))
                }
                path.endsWith("/audio") -> request.reply(200, "audio/wav", wave)
                else -> request.reply(200, status(path.substringAfterLast('/'), "succeeded"))
            }
        }.use { fixture ->
            HttpListeningTts(fixture.origin, TOKEN, mapOf("fish-audio-01" to "Ono_Anna")).use { client ->
                // 실행: 응답 유실을 재현하도록 LL에서 동일한 requestId로 다시 호출한다.
                val command = command(text)
                val first = client.synthesize(command)
                val repeated = client.synthesize(command)

                // 검증: 멱등 키, 유니코드 경계, 합쳐진 PCM 프레임, 공개 MIME을 모두 대조한다.
                val expected = listOf("fixture:segment:0" to text.dropLast(2), "fixture:segment:1" to "🗣")
                assertEquals(expected + expected, received.toList())
                assertEquals(2, created.size)
                assertEquals("audio/wav", first.contentType)
                AudioSystem.getAudioInputStream(ByteArrayInputStream(first.audioBytes)).use { audio ->
                    assertEquals(32L, audio.frameLength)
                }
                assertEquals(first.audioBytes.toList(), repeated.audioBytes.toList())
            }
        }
    }

    /** 서비스 장애는 LL 재시도 계약에 들어가며 만료된 요청은 TTS로 전달하지 않는다. */
    @Test
    fun mapsUnavailableServiceAndExpiredDeadline() = runBlocking {
        // 루프백 서버가 받은 메서드를 기록해 로컬 거절과 원격 장애를 구별한다.
        val requests = CopyOnWriteArrayList<String>()
        withServer { request ->
            requests.add(request.requestMethod)
            request.reply(503)
        }.use { fixture ->
            HttpListeningTts(fixture.origin, TOKEN, mapOf("fish-audio-01" to "Ono_Anna")).use { client ->
                // 만료 요청을 먼저 보내야 관찰한 POST 한 건을 유효 요청에 귀속할 수 있다.
                val expired = assertFailsWith<ModelExecutionFailure> {
                    client.synthesize(command("語").copy(deadlineUtc = Instant.EPOCH))
                }
                val unavailable = assertFailsWith<ModelExecutionFailure> { client.synthesize(command("語")) }

                // 재시도 결정에 필요한 상태와 실제 전송 횟수를 각각 확인한다.
                assertEquals(504, expired.status)
                assertEquals(false, expired.retryable)
                assertEquals(503, unavailable.status)
                assertEquals(true, unavailable.retryable)
                assertEquals(listOf("POST"), requests.toList())
            }
        }
    }

    private fun command(text: String) =
        SpeechSynthesisCommand(text, "fish-audio-01", "ja-JP", "NORMAL", Instant.now().plusSeconds(5), "fixture", true)

    private fun status(id: String, state: String) =
        """{"job_id":"$id","state":"$state","format":"wav","profile":"fixture-profile"}"""

    // 실제 계약과 같은 24 kHz mono signed PCM으로 짧은 WAV를 만든다.
    private fun waveFixture(): ByteArray {
        val format = AudioFormat(24_000f, 16, 1, true, false)
        val output = ByteArrayOutputStream()
        AudioInputStream(ByteArrayInputStream(ByteArray(32)), format, 16).use { audio ->
            AudioSystem.write(audio, AudioFileFormat.Type.WAVE, output)
        }
        return output.toByteArray()
    }

    private fun withServer(handle: (HttpExchange) -> Unit): Fixture {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/internal/v1/tts/jobs") { request -> request.use(handle) }
        server.start()
        return Fixture(server)
    }

    private fun HttpExchange.reply(code: Int, json: String = "{}") =
        reply(code, "application/json", json.encodeToByteArray())

    private fun HttpExchange.reply(code: Int, type: String, bytes: ByteArray) {
        responseHeaders.set("Content-Type", type)
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private class Fixture(private val server: HttpServer) : AutoCloseable {
        val origin: String = "http://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    private companion object {
        const val TOKEN = "synthetic-only-ll-token-01"
    }
}
