package jp.co.translacat.languagelearning.shared.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
    private val journal: PrivateListeningTtsJournal? = null,
    private val privateCutoverAt: Instant? = null,
    private val privatePublicationPaused: Boolean = false,
) : SpeechExecutionPort, AutoCloseable {
    private val jobs: URI
    private val privateClient: PrivateListeningTtsClient?
    init {
        val base = URI.create(baseUrl)
        require(base.scheme in setOf("http", "https") && base.host != null && base.rawPath in setOf("", "/"))
        require(base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null)
        require(token.length in 20..256 && token.all { it in '!'..'~' })
        require(voices.isNotEmpty() && voices.values.all { VOICE_NAME.matches(it) })
        jobs = base.resolve("/internal/v1/tts/jobs")
        privateClient = journal?.let { PrivateListeningTtsClient(base, token, clock) }
    }

    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    /** 합성에 실제로 전달할 구간과 음성으로 LL 내부 캐시 키만 계산한다. */
    internal fun privateAudioDigest(command: SpeechSynthesisCommand, profile: String, generation: String): String? {
        val owner = command.listeningTtsOwner ?: return null
        val begin = privateCutoverAt ?: return null
        if (owner.createdAt < begin || !command.useListeningPreset || journal == null) return null

        val language = command.language.lowercase(Locale.ROOT).substringBefore('-')
        val voice = voices[command.voice] ?: return null
        val fields = listOf(
            "ll-private-wav-v1", "common-tts", profile, generation, language, voice, "listening",
            if (command.speed == "SLOW") "0.8" else "1.0", "wav/pcm16-mono",
        ) + textSegments(command.text)
        val framed = JsonArray(fields.map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8)
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(framed))
    }

    /**
     * 같은 요청 ID로 제출한 구간을 재사용하고 성공 PCM을 하나의 WAV로 반환한다.
     * 상위 취소를 전달하고 기한·격리 공급자 오류는 기존 LL의 기술 오류 타입으로 변환한다.
     */
    override suspend fun synthesize(command: SpeechSynthesisCommand): SpeechSynthesisResult {
        // 상위 기한을 현재 호출의 상한과 교차하고 요청 언어와 음성 설정부터 확인한다. 이 기준이 모든 구간에 그대로 적용된다.
        val deadline = minOf(command.deadlineUtc, clock.instant().plusSeconds(QWEN_LISTENING_TIMEOUT_SECONDS))
        val language = command.language.lowercase(Locale.ROOT).substringBefore('-')
        val voice = voices[command.voice] ?: throw ModelExecutionFailure("SPEECH_VOICE_UNMAPPED", 502, false)
        if (language !in setOf("ja", "en", "ko")) {
            throw ModelExecutionFailure("SPEECH_LANGUAGE_UNSUPPORTED", 502, false)
        }

        // 한도를 넘는 원문은 코드포인트 경계에서 나눈다. 구간별 접수와 폴링도 기존 deadline에 포함한다.
        return try {
            withTimeout(remaining(deadline)) {
                val segments = textSegments(command.text)
                val privateSegments = command.listeningTtsOwner?.let {
                    journal?.reserve(it, segments.size, deadline, privateCutoverAt, privatePublicationPaused)
                }
                var receivedBytes = 0
                val parts = segments.mapIndexed { index, segment ->
                    val part = synthesizeSegment(command, segment, index, voice, language, deadline, privateSegments?.get(index))
                    receivedBytes += part.bytes.size
                    if (receivedBytes > MAX_WAVE_BYTES) {
                        throw ModelExecutionFailure("SPEECH_RESPONSE_TOO_LARGE", 502, false)
                    }
                    part
                }

                // 모든 구간이 응답과 전체 바이트 한도를 만족한 뒤에만 PCM 규격을 대조해 WAV를 만든다.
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

    // 요청 ID와 구간 번호로 작업을 접수하고 같은 ID의 WAV와 음성 프로필을 반환한다. 접수 응답 유실은 상위 재시도의 같은 키로 처리한다.
    private suspend fun synthesizeSegment(
        command: SpeechSynthesisCommand,
        text: String,
        index: Int,
        voice: String,
        language: String,
        deadline: Instant,
        privateSegment: PrivateListeningSegment?,
    ): WavePart {
        val payload = buildJsonObject {
            put("text", text)
            put("voice", voice)
            put("language", language)
            put("mode", "listening")
            put("speed", if (command.speed == "SLOW") 0.8 else 1.0)
            put("deadline_ms", (privateSegment?.deadline ?: deadline).toEpochMilli())
        }

        // 구간마다 고정 키로 먼저 접수한다. 유효한 작업 ID를 확보한 뒤에만 조회와 오디오 URL을 만들어 같은 작업을 추적한다.
        val key = "${command.requestId}:segment:$index"
        val first = if (privateSegment == null) readStatus(send(jobs, deadline, JSON_LIMIT, payload, key)) else null
        val id = if (privateSegment == null) field(checkNotNull(first), "job_id") else
            openPrivateSegment(checkNotNull(command.listeningTtsOwner), privateSegment, payload, deadline)
        if (!JOB_ID.matches(id)) protocolFailure()
        val job = URI.create("$jobs/$id")
        var status = first ?: readStatus(send(job, deadline, JSON_LIMIT))
        if (field(status, "job_id") != id) protocolFailure()

        // 서버가 접수한 기한이 지나면 작업도 정리된다. 이 호출은 새 키로 재제출하지 않는다.
        while (field(status, "state") in setOf("queued", "running")) {
            delay(minOf(100L, remaining(deadline)))
            status = readStatus(send(job, deadline, JSON_LIMIT))
            if (field(status, "job_id") != id) protocolFailure()
        }
        when (field(status, "state")) {
            "succeeded" -> Unit
            "expired" -> throw ModelExecutionFailure(
                if (privateSegment == null) "SPEECH_DEADLINE_EXCEEDED" else "PRIVATE_TTS_RESOLVED_EXPIRED", 504, false,
            )
            "failed", "cancelled" -> throw ModelExecutionFailure("SPEECH_PROVIDER_FAILED", 502, false)
            else -> protocolFailure()
        }

        // 완료의 오디오만 가져오고 결과 타입과 크기를 확인한다.
        if (field(status, "format") != "wav") protocolFailure()
        val response = send(URI.create("$job/audio"), deadline, MAX_WAVE_BYTES)
        if (response.type != "audio/wav") protocolFailure()
        return WavePart(response.bytes, field(status, "profile"))
    }

    /** 저장한 키로만 접수·복구하고 성공 ID를 소유자 활성 상태에서 다시 확정한다. */
    private suspend fun openPrivateSegment(
        owner: ListeningTtsOwner, segment: PrivateListeningSegment, payload: JsonObject, deadline: Instant,
    ): String {
        val ownerJournal = checkNotNull(journal)
        ownerJournal.requireActive(owner, segment.handle)
        val id = checkNotNull(privateClient).open(segment, payload, deadline, !privatePublicationPaused) {
            ownerJournal.requireActive(owner, segment.handle)
        }
        ownerJournal.remember(owner, segment.handle, id)
        return id
    }

    // 고정 주소로 남은 시간만큼 요청하고 제한된 본문을 돌려준다. JSON이 있을 때만 키를 포함한 POST를 사용하며 응답 스트림은 항상 닫는다.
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

        // 요청을 구성한 뒤 중단 가능한 IO에서 전송한다. 오류 상태를 먼저 해석해 성공 상태 응답만 바이트로 읽는다.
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

    // 원문을 합성 한도 내 구간으로 나눈다. 단어 경계가 없으면 코드포인트에서 자르고 공백뿐인 조각은 제외한다.
    private fun textSegments(text: String): List<String> = buildList {
        var offset = 0
        while (offset < text.length) {
            val length = text.codePointCount(offset, text.length)
            val limit = text.offsetByCodePoints(offset, minOf(length, TEXT_LIMIT))
            // 코드포인트 한계로 최대 위치를 정한 다음 그 안의 공백으로만 되돌아가 문자를 잘못 쪼개거나 길이를 넘지 않게 한다.
            val space = text.lastIndexOf(' ', limit - 1)
            val end = if (limit < text.length && space > offset) space + 1 else limit
            text.substring(offset, end).trim().takeIf(String::isNotEmpty)?.let(::add)
            offset = end
        }
    }

    // 구간마다 같은 음성 프로필과 PCM 규격을 확인해 하나의 WAV를 생성한다. 헤더와 프레임 수가 맞지 않으면 기존 프로토콜 오류로 처리한다.
    private fun combineWave(parts: List<WavePart>): SpeechSynthesisResult {
        try {
            val pcm = ByteArrayOutputStream()
            val profile = parts.first().profile
            var format: AudioFormat? = null
            for (part in parts) {
                if (part.profile != profile) protocolFailure()
                AudioSystem.getAudioInputStream(ByteArrayInputStream(part.bytes)).use { wav ->
                    val current = wav.format
                    if (
                        current.encoding != AudioFormat.Encoding.PCM_SIGNED ||
                        current.sampleSizeInBits != 16 ||
                        current.channels != 1 ||
                        current.frameSize != 2 ||
                        current.isBigEndian ||
                        !current.sampleRate.isFinite() ||
                        current.sampleRate <= 0 ||
                        format?.sampleRate?.let { it != current.sampleRate } == true
                    ) protocolFailure()
                    format = current
                    // 규격을 먼저 확인한 뒤 한 프레임을 더 읽어 구간 누락과 합산 한도 초과를 모두 판정한다.
                    val frames = wav.readNBytes(MAX_WAVE_BYTES - pcm.size() + 2)
                    if (frames.isEmpty() || frames.size.toLong() != wav.frameLength * current.frameSize ||
                        frames.size + pcm.size() > MAX_WAVE_BYTES - WAVE_HEADER_BYTES
                    ) protocolFailure()
                    pcm.write(frames)
                }
            }

            // PCM 전체를 모은 뒤 실제 프레임 수로 RIFF 헤더와 재생 시간을 함께 계산한다.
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
    override fun close() {
        privateClient?.close()
        http.shutdownNow()
    }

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
