package jp.co.translacat.languagelearning.shared.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 사용자 소유 듣기 outbox 작업의 식별자와 고정된 생성 시각이다. */
internal data class ListeningTtsOwner(val userId: Long, val jobId: Long, val createdAt: Instant)

/** 저장된 합성 구간이다. 전달이나 작업 조회가 불명확해도 키와 기한은 바꾸지 않는다. */
internal data class PrivateListeningSegment(
    val handle: String,
    val deadline: Instant,
    val providerJobId: String? = null,
)

/** LL이 동일한 탈퇴 작업에서 재사용하는 비공개 음성 삭제 대상이다. */
internal data class PrivateListeningDeletion(val segment: PrivateListeningSegment, val deletionId: String)

/** 짧은 소유자 트랜잭션으로 원장 및 발행 상태를 관리한다. HTTP는 락 바깥에서 호출한다. */
internal interface PrivateListeningTtsJournal {
    /** 기존 구간을 복원하거나, 전환 이후 작업의 모든 구간을 첫 전송 전에 함께 기록한다. */
    suspend fun reserve(
        owner: ListeningTtsOwner, segments: Int, deadline: Instant, cutoverAt: Instant?, paused: Boolean,
    ): List<PrivateListeningSegment>?

    /** 동일 사용자가 여전히 활성이고 해당 구간이 원장에 있는지 외부 호출 전에 확인한다. */
    suspend fun requireActive(owner: ListeningTtsOwner, handle: String)

    /** 알려진 공급자 ID와의 일치를 보존하고 동일 작업 재조회에 사용할 ID를 기록한다. */
    suspend fun remember(owner: ListeningTtsOwner, handle: String, providerJobId: String)
}

/** 공용 TTS의 개인 전용 접수·복구·삭제 계약을 사용한다. 핸들과 자격은 호출 헤더에서만 넘긴다. */
internal class PrivateListeningTtsClient(base: URI, private val token: String, private val clock: Clock = Clock.systemUTC()) :
    AutoCloseable {
    private val jobs = base.resolve("/internal/v1/tts/private/jobs")
    private val content = base.resolve("/internal/v1/tts/private/jobs/content")
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    /** 재개 시 먼저 같은 핸들의 GET으로 복구한다. POST의 응답 유실도 원래 핸들의 GET으로 처리한다. */
    suspend fun open(
        segment: PrivateListeningSegment,
        payload: JsonObject,
        deadline: Instant,
        allowSubmit: Boolean,
        requireActive: suspend () -> Unit,
    ): String {
        requireActive()
        val recovered = find(segment, deadline)
        segment.providerJobId?.let { known ->
            // 저장한 ID가 있어도 원격 보유를 다시 조회한다. 명시적인 미발견은 같은 ID를 반복하지 않는다.
            if (recovered == null) throw ModelExecutionFailure("PRIVATE_TTS_RESOLVED_MISSING", 502, false)
            if (recovered != known) fail()
            return known
        }
        if (recovered != null) return recovered
        if (!allowSubmit) throw ModelExecutionFailure("PRIVATE_TTS_PAUSED", 503, true)
        // TTS는 만료된 요청을 새로 접수하지 않는다. 정확한 미접수 응답을 확인한 경우에만 이전 키를 종료로 분류한다.
        if (!clock.instant().isBefore(segment.deadline)) {
            throw ModelExecutionFailure("PRIVATE_TTS_RESOLVED_MISSING", 502, false)
        }

        // 404는 접수 미확인이다. 고정 기한 안의 같은 키만 쓸 수 있고, 상태가 바뀌면 전송을 멈춘다.
        requireActive()
        val accepted = try {
            val response = send(jobs, "POST", segment.handle, deadline, payload = payload)
            if (response.code !in setOf(200, 202)) fail(response.code)
            jobId(response)
        } catch (transport: IOException) {
            requireActive()
            find(segment, deadline) ?: throw transport
        }
        return accepted
    }

    /** 동일 작업 ID로 DELETE를 보내고 별도 GET의 일치하는 완료 영수증이 있을 때만 참으로 판정한다. */
    suspend fun delete(target: PrivateListeningDeletion): Boolean {
        val deadline = clock.instant().plusSeconds(5)
        val segment = target.segment
        val deleted = send(content, "DELETE", segment.handle, deadline, operation = target.deletionId)
        val id = deletionJob(deleted, target)
        val confirmed = send(content, "GET", segment.handle, deadline, operation = target.deletionId)
        return deletionJob(confirmed, target) == id && confirmed.code == 200
    }

    private suspend fun find(segment: PrivateListeningSegment, deadline: Instant): String? {
        val received = send(jobs, "GET", segment.handle, deadline)
        if (received.code == 404) {
            // 비활성 구버전의 404, HTML 응답, 인증 오류를 미접수로 취급하지 않는다.
            val error = received.json?.get("error") as? JsonPrimitive
            if (error?.isString == true && error.content == "not_found") return null
        }
        if (received.code != 200) fail(received.code)
        return jobId(received)
    }

    private fun jobId(reply: Reply): String {
        val json = reply.json ?: fail()
        if (json.string("consumer") != "ll") fail()
        return json.string("job_id")?.takeIf(JOB_ID::matches) ?: fail()
    }

    private fun deletionJob(reply: Reply, target: PrivateListeningDeletion): String {
        if (reply.code !in setOf(200, 202)) fail(reply.code)
        val id = jobId(reply)
        val body = checkNotNull(reply.json)
        val complete = body["complete"] as? JsonPrimitive
        if (
            body.string("version") != "private-v1" || body.string("handle") != target.segment.handle ||
            body.string("operation_id") != target.deletionId ||
            target.segment.providerJobId?.let { it != id } == true ||
            complete == null || complete.isString || complete.content != (reply.code == 200).toString()
        ) fail()
        return id
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content

    private suspend fun send(
        uri: URI, method: String, handle: String, deadline: Instant,
        payload: JsonObject? = null, operation: String? = null,
    ): Reply {
        val remaining = Duration.between(clock.instant(), deadline)
        if (remaining.isZero || remaining.isNegative) throw ModelExecutionFailure("SPEECH_DEADLINE_EXCEEDED", 504, false)
        val request = HttpRequest.newBuilder(uri).timeout(remaining)
            .header("Authorization", "Bearer $token")
            .header("Idempotency-Key", handle)
        if (operation != null) request.header("X-TTS-Deletion-Id", operation)
        if (payload != null) request.header("Content-Type", "application/json")
        val body = payload?.let { HttpRequest.BodyPublishers.ofString(it.toString()) }
        return runInterruptible(Dispatchers.IO) {
            val response = http.send(
                request.method(method, body ?: HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofInputStream(),
            )
            response.body().use { stream ->
                val bytes = stream.readNBytes(JSON_LIMIT + 1)
                val type = response.headers().firstValue("Content-Type").orElse("").substringBefore(';')
                if (bytes.size > JSON_LIMIT) fail()
                val json = if (type == "application/json") {
                    try {
                        Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                } else null
                Reply(response.statusCode(), json)
            }
        }
    }

    private fun fail(code: Int = 502): Nothing = when (code) {
        429 -> throw ModelExecutionFailure("SPEECH_EXECUTION_BUSY", 429, true)
        in 500..599 -> throw ModelExecutionFailure("PRIVATE_TTS_UNAVAILABLE", 503, code != 502)
        else -> throw ModelExecutionFailure("PRIVATE_TTS_PROTOCOL", 502, false)
    }

    /** 서비스 종료 시 HTTP 리소스를 닫는다. */
    override fun close() = http.shutdownNow()

    private data class Reply(val code: Int, val json: JsonObject?)

    private companion object {
        const val JSON_LIMIT = 16 * 1024
        val JOB_ID = Regex("[a-f0-9]{32}")
    }
}
