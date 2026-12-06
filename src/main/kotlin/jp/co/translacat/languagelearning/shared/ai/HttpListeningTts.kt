package jp.co.translacat.languagelearning.shared.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Locale
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem

/**
 * 공용 TTS의 내부 작업 API를 LL의 WAV 합성 포트로 연결한다.
 * 사용자 자격과 오디오 저장을 넘기지 않으며, 모든 구간은 같은 호출 기한을 공유한다.
 */
internal class HttpListeningTts(
    baseUrl: String,
    private val token: String,
    private val voices: Map<String, String>,
    private val clock: Clock = Clock.systemUTC(),
) : SpeechExecutionPort, AutoCloseable {
    private val jobs: URI
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    init {
        val base = URI.create(baseUrl)
        require(base.scheme in setOf("http", "https") && base.host != null && base.rawPath in setOf("", "/"))
        require(base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null)
        require(token.length in 20..256 && token.all { it in '!'..'~' })
        require(voices.isNotEmpty() && voices.values.all { VOICE_NAME.matches(it) })
        jobs = base.resolve("/internal/v1/tts/jobs")
    }

    /**
     * 같은 요청 ID로 제출한 구간을 재사용하고 성공 PCM을 하나의 WAV로 반환한다.
     * 상위 취소를 전달하고 기한·격리 공급자 오류는 기존 LL의 기술 오류 타입으로 변환한다.
     */
    override suspend fun synthesize(command: SpeechSynthesisCommand): SpeechSynthesisResult {
        val deadline = minOf(command.deadlineUtc, clock.instant().plusSeconds(QWEN_LISTENING_TIMEOUT_SECONDS))
        val language = command.language.lowercase(Locale.ROOT).substringBefore('-')
        val voice = voices[command.voice] ?: throw ModelExecutionFailure("SPEECH_VOICE_UNMAPPED", 502, false)
        if (language !in setOf("ja", "en", "ko")) {
            throw ModelExecutionFailure("SPEECH_LANGUAGE_UNSUPPORTED", 502, false)
        }

        // 한도를 넘는 원문은 코드포인트 경계에서 나눈다. 구간별 접수와 폴링도 기존 deadline에 포함한다.
        return try {
            withTimeout(remaining(deadline)) {
                var receivedBytes = 0
                val parts = textSegments(command.text).mapIndexed { index, segment ->
                    val part = synthesizeSegment(command, segment, index, voice, language, deadline)
                    receivedBytes += part.bytes.size
                    if (receivedBytes > MAX_WAVE_BYTES) {
                        throw ModelExecutionFailure("SPEECH_RESPONSE_TOO_LARGE", 502, false)
                    }
                    part
                }
                combineWave(parts)
            }
        } catch (_: TimeoutCancellationException) {
            throw ModelExecutionFailure("SPEECH_DEADLINE_EXCEEDED", 504, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: HttpTimeoutException) {
            throw ModelExecutionFailure("SPEECH_DEADLINE_EXCEEDED", 504, false)
        } catch (_: java.io.IOException) {
            throw ModelExecutionFailure("SPEECH_EXECUTION_TRANSPORT", 503, true)
        }
    }

    // 접수 응답을 잃어도 상위 재시도는 기존 작업을 조회한다. 이 포트는 POST를 자체 재시도하지 않는다.
    private suspend fun synthesizeSegment(
        command: SpeechSynthesisCommand,
        text: String,
        index: Int,
        voice: String,
        language: String,
        deadline: Instant,
    ): WavePart {
        val payload = buildJsonObject {
            put("text", text)
            put("voice", voice)
            put("language", language)
            put("mode", "listening")
            put("speed", if (command.speed == "SLOW") 0.8 else 1.0)
            put("deadline_ms", deadline.toEpochMilli())
        }
        val key = "${command.requestId}:segment:$index"
        var status = readStatus(send(jobs, deadline, JSON_LIMIT, payload, key))
        val id = field(status, "job_id")
        if (!JOB_ID.matches(id)) protocolFailure()
        val job = URI.create("$jobs/$id")

        // 서버가 접수한 기한이 지나면 작업도 정리된다. 이 호출은 새 키로 재제출하지 않는다.
        while (field(status, "state") in setOf("queued", "running")) {
            delay(minOf(100L, remaining(deadline)))
            status = readStatus(send(job, deadline, JSON_LIMIT))
            if (field(status, "job_id") != id) protocolFailure()
        }
        when (field(status, "state")) {
            "succeeded" -> Unit
            "expired" -> throw ModelExecutionFailure("SPEECH_DEADLINE_EXCEEDED", 504, false)
            "failed", "cancelled" -> throw ModelExecutionFailure("SPEECH_PROVIDER_FAILED", 502, false)
            else -> protocolFailure()
        }

        // 완료의 오디오만 가져오고 결과 타입과 크기를 확인한다.
        if (field(status, "format") != "wav") protocolFailure()
        val response = send(URI.create("$job/audio"), deadline, MAX_WAVE_BYTES)
        if (response.type != "audio/wav") protocolFailure()
        return WavePart(response.bytes, field(status, "profile"))
    }

    // 신뢰하는 origin과 현재 기한으로만 HTTP를 열고 전체 응답 본문의 메모리 한도를 적용한다.
    private suspend fun send(
        uri: URI,
        deadline: Instant,
        limit: Int,
        body: JsonObject? = null,
        key: String? = null,
    ): Reply {
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofMillis(remaining(deadline)))
            .header("Authorization", "Bearer $token")
        if (body != null) {
            request.header("Content-Type", "application/json")
                .header("Idempotency-Key", checkNotNull(key))
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        }

        return runInterruptible(Dispatchers.IO) {
            val response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
            response.body().use { stream ->
                val code = response.statusCode()
                when {
                    code == 429 -> throw ModelExecutionFailure("SPEECH_EXECUTION_BUSY", 429, true)
                    code >= 500 -> throw ModelExecutionFailure("SPEECH_EXECUTION_TRANSPORT", 503, true)
                    code !in setOf(200, 202) -> protocolFailure()
                }
                val bytes = stream.readNBytes(limit + 1)
                if (bytes.size > limit) throw ModelExecutionFailure("SPEECH_RESPONSE_TOO_LARGE", 502, false)
                val type = response.headers().firstValue("Content-Type").orElse("").substringBefore(';')
                Reply(type, bytes)
            }
        }
    }

    // JSON 원문이나 파서 예외를 공개 오류에 포함하지 않는다.
    private fun readStatus(reply: Reply): JsonObject {
        if (reply.type != "application/json") protocolFailure()
        return try {
            Json.parseToJsonElement(reply.bytes.toString(Charsets.UTF_8)) as? JsonObject ?: protocolFailure()
        } catch (_: IllegalArgumentException) {
            protocolFailure()
        }
    }

    // 작업 ID와 상태처럼 JSON 문자열로 정의한 필드에서 숫자·null을 거부한다.
    private fun field(status: JsonObject, name: String): String =
        (status[name] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: protocolFailure()

    // 가능한 곳에서 단어 경계를 사용하고 공백이 없는 문장은 코드포인트 수로 제한한다.
    private fun textSegments(text: String): List<String> = buildList {
        var offset = 0
        while (offset < text.length) {
            val length = text.codePointCount(offset, text.length)
            val limit = text.offsetByCodePoints(offset, minOf(length, TEXT_LIMIT))
            val space = text.lastIndexOf(' ', limit - 1)
            val end = if (limit < text.length && space > offset) space + 1 else limit
            text.substring(offset, end).trim().takeIf(String::isNotEmpty)?.let(::add)
            offset = end
        }
    }

    // PCM 구간의 규격을 대조한 뒤 새 RIFF 헤더를 작성한다. 불완전한 오디오는 반환하지 않는다.
    private fun combineWave(parts: List<WavePart>): SpeechSynthesisResult {
        try {
            val pcm = ByteArrayOutputStream()
            val profile = parts.first().profile
            var format: AudioFormat? = null
            for (part in parts) {
                if (part.profile != profile) protocolFailure()
                AudioSystem.getAudioInputStream(ByteArrayInputStream(part.bytes)).use { wav ->
                    val current = wav.format
                    if (current.encoding != AudioFormat.Encoding.PCM_SIGNED || current.sampleSizeInBits != 16 ||
                        current.channels != 1 || current.frameSize != 2 || current.isBigEndian ||
                        !current.sampleRate.isFinite() || current.sampleRate <= 0 ||
                        format?.sampleRate?.let { it != current.sampleRate } == true
                    ) protocolFailure()
                    format = current
                    // AudioInputStream reads whole frames. The extra frame detects aggregate overflow.
                    val frames = wav.readNBytes(MAX_WAVE_BYTES - pcm.size() + 2)
                    if (frames.isEmpty() || frames.size.toLong() != wav.frameLength * current.frameSize ||
                        frames.size + pcm.size() > MAX_WAVE_BYTES - WAVE_HEADER_BYTES
                    ) protocolFailure()
                    pcm.write(frames)
                }
            }

            val wave = ByteArrayOutputStream()
            val waveFormat = checkNotNull(format)
            val frameCount = pcm.size() / waveFormat.frameSize
            AudioInputStream(ByteArrayInputStream(pcm.toByteArray()), waveFormat, frameCount.toLong()).use { audio ->
                AudioSystem.write(audio, AudioFileFormat.Type.WAVE, wave)
            }
            return SpeechSynthesisResult(
                wave.toByteArray(), "audio/wav", "common-tts", profile, frameCount.toDouble() / waveFormat.sampleRate,
            )
        } catch (failure: ModelExecutionFailure) {
            throw failure
        } catch (_: Exception) {
            protocolFailure()
        }
    }

    // 매 호출은 시작 시 확정한 기한을 재사용한다.
    private fun remaining(deadline: Instant): Long =
        Duration.between(clock.instant(), deadline).toMillis().takeIf { it > 0 }
            ?: throw ModelExecutionFailure("SPEECH_DEADLINE_EXCEEDED", 504, false)

    private fun protocolFailure(): Nothing = throw ModelExecutionFailure("SPEECH_EXECUTION_PROTOCOL", 502, false)

    /** LL 애플리케이션을 내릴 때 이 어댑터가 소유한 HTTP 연결을 닫는다. */
    override fun close() = http.shutdownNow()

    private data class Reply(val type: String, val bytes: ByteArray)
    private data class WavePart(val bytes: ByteArray, val profile: String)

    private companion object {
        const val TEXT_LIMIT = 160
        const val JSON_LIMIT = 64 * 1024
        const val MAX_WAVE_BYTES = 8 * 1024 * 1024
        const val WAVE_HEADER_BYTES = 44
        val JOB_ID = Regex("[a-f0-9]{32}")
        val VOICE_NAME = Regex("[A-Za-z0-9_-]{1,40}")
    }
}
