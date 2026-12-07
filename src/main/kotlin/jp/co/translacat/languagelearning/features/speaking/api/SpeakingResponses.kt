package jp.co.translacat.languagelearning.features.speaking.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.*
import jp.co.translacat.languagelearning.features.speaking.application.SpeakingAudioResponse
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingFailure
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingSttReportRecord
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingTopic
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingTurnRecord
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.json.*

private val speakingWireJson = Json { encodeDefaults = true }

internal suspend fun ApplicationCall.speakingResponse(action: suspend () -> JsonElement) {
    try {
        respond(action())
    } catch (failure: SpeakingFailure) {
        respond(HttpStatusCode.fromValue(failure.status), InternalApiError(failure.code, "Speaking 요청 상태를 확인해 주세요."))
    } catch (failure: ModelExecutionFailure) {
        respond(HttpStatusCode.fromValue(failure.status), InternalApiError(failure.code, "모델 실행 경로를 확인해 주세요."))
    }
}

internal suspend fun ApplicationCall.speakingAudio(action: suspend () -> SpeakingAudioResponse) {
    try {
        val audio = action()
        respondBytes(audio.bytes, ContentType.parse(audio.contentType))
    } catch (failure: SpeakingFailure) {
        respond(HttpStatusCode.fromValue(failure.status), InternalApiError(failure.code, "Speaking Audio를 찾을 수 없습니다."))
    }
}

internal fun grantView(sessionId: Long, turn: SpeakingTurnRecord) = buildJsonObject {
    put("turnId", LearningPublicId.encode(turn.id)); put("turnIndex", turn.turnIndex); put(
    "uploadToken", turn.uploadToken,
)
    put("uploadUrl", "/api/v1/language-learning/speaking/sessions/${LearningPublicId.encode(sessionId)}/turns")
    put("expiresAt", turn.uploadExpiresAt.toString())
}

internal fun topicView(topic: SpeakingTopic) = JsonObject(
    speakingWireJson.encodeToJsonElement(topic).jsonObject.filterKeys { it != "active" } +
        ("id" to JsonPrimitive(LearningPublicId.encode(topic.id))),
)

internal fun reportView(report: SpeakingSttReportRecord) = buildJsonObject {
    put("id", LearningPublicId.encode(report.id)); put("reportReference", report.reference)
    put("sessionId", LearningPublicId.encode(report.sessionId)); put("turnId", LearningPublicId.encode(report.turnId))
    put("reportType", report.reportType); put("reportStatus", report.status)
    put("expectedText", report.expectedText?.let(::JsonPrimitive) ?: JsonNull)
    put("audioAnalysisConsent", report.audioAnalysisConsent)
    put("audioRetentionUntil", report.audioRetentionUntil?.toString()?.let(::JsonPrimitive) ?: JsonNull)
    put("supportRequested", report.supportRequested); put(
    "supportReference", report.supportReference?.let(::JsonPrimitive) ?: JsonNull,
)
    put("resolvedAt", report.resolvedAt?.toString()?.let(::JsonPrimitive) ?: JsonNull)
}
