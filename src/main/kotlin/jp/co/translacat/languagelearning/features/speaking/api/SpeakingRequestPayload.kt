package jp.co.translacat.languagelearning.features.speaking.api

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.*
import jp.co.translacat.languagelearning.features.speaking.application.SpeakingProcessRequest
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingFailure
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream

@Serializable
internal data class CompleteRequest(val skipEvaluation: Boolean = false)
@Serializable
internal data class ProcessEnvelope(
    val request: SpeakingProcessRequest, val audioBase64: String,
    val contentType: String? = null, val fileName: String? = null,
)

/** 오디오가 포함된 JSON을 정해진 바이트 상한까지만 읽어 처리 요청으로 변환한다. */
internal suspend fun ApplicationCall.processEnvelope(): ProcessEnvelope {
    // 일반 request DTO보다 큰 오디오 envelope만 별도 상한을 적용해 무제한 Base64 할당을 막는다.
    val channel = receiveChannel()
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (!channel.isClosedForRead) {
        val read = channel.readAvailable(buffer)
        if (read < 0) break
        if (bytes.size() + read > 14_100_000) throw SpeakingFailure("INVALID_AUDIO")
        bytes.write(buffer, 0, read)
    }
    return Json.decodeFromString(bytes.toString(Charsets.UTF_8))
}
