package jp.co.translacat.languagelearning.features.writing.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.policy.UserSettingsPolicy
import jp.co.translacat.languagelearning.features.writing.application.CuratedWritingGenerationService
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.security.INTERNAL_AUTH
import jp.co.translacat.languagelearning.shared.security.InternalUserPrincipal
import kotlinx.serialization.json.*

/** 격리 QA 환경에서 한국어→일본어 쓰기 후보 준비 POST와 저장 결과 GET을 등록한다. 호출자는 내부 인증이 필요하다. */
internal fun Route.curatedWritingGenerationRoutes(
    service: CuratedWritingGenerationService,
    settings: SettingsServiceOperations
) {
    val root = "/internal/v1/language-learning/writing/curated/preparations"
    suspend fun ApplicationCall.owner(): Long {
        val owner = checkNotNull(principal<InternalUserPrincipal>()).user.userId
        val snapshot = settings.userSnapshot(owner)
        UserSettingsPolicy.requireConfigured(snapshot.result.settings)
        require(snapshot.result.settings.originLanguage == "ko" && snapshot.result.settings.learningLanguage == "ja") {
            "WRITING_LANGUAGE_UNSUPPORTED"
        }
        return owner
    }

    // 내부 사용자임을 확인한 뒤 각 요청에서 실제 학습 설정을 조회해 허용 언어쌍을 검증한다.
    authenticate(INTERNAL_AUTH) {
        post(root) {
            call.generationResult {
                require(call.request.contentType().match(ContentType.Application.Json)) { "WRITING_REQUEST_INVALID" }
                val raw = call.receiveText()
                require(raw.length <= 8192) { "WRITING_REQUEST_INVALID" }
                val body = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: error("WRITING_REQUEST_INVALID")
                val required = setOf("requestKey", "writingType", "targetBand", "topicKey")
                require(body.keys == required || body.keys == required + setOf("repairOfRequestKey", "repairNotes")) {
                    "WRITING_REQUEST_INVALID"
                }
                fun text(key: String) = (body[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: error("WRITING_REQUEST_INVALID")
                val type = runCatching { WritingType.valueOf(text("writingType")) }.getOrNull() ?: error("WRITING_REQUEST_INVALID")
                val band = (body["targetBand"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: error("WRITING_REQUEST_INVALID")

                // 허용 키와 형식을 검증한 뒤 사용자와 준비 키로 선점한다. 수정 요청에는 두 보정 필드가 함께 들어온다.
                service.prepare(
                    call.owner(),
                    text("requestKey"),
                    type,
                    band,
                    text("topicKey"),
                    if ("repairOfRequestKey" in body) text("repairOfRequestKey") else null,
                    if ("repairNotes" in body) text("repairNotes") else null
                )
            }
        }

        // 동일한 주체 검사를 거쳐 기존 준비 레코드만 조회한다.
        get("$root/{requestKey}") {
            call.generationResult { service.get(call.owner(), call.parameters["requestKey"].orEmpty()) }
        }
    }
}

/** 후보 준비 결과 또는 공개된 요청·미존재·경합 HTTP 오류를 응답한다. 매핑되지 않은 예외는 공통 처리기에 전파한다. */
private suspend fun ApplicationCall.generationResult(action: suspend () -> JsonObject) {
    val result = try { action() } catch (failure: Exception) {
        val code = failure.message.orEmpty()
        val status = when (code) {
            "WRITING_REQUEST_INVALID", "WRITING_LANGUAGE_UNSUPPORTED" -> HttpStatusCode.BadRequest
            "WRITING_PREPARATION_NOT_FOUND" -> HttpStatusCode.NotFound
            "WRITING_PREPARATION_CONFLICT", "WRITING_PREPARATION_REPAIR_LIMIT",
            "WRITING_CONTENT_NOT_AVAILABLE" -> HttpStatusCode.Conflict
            else -> throw failure
        }
        respond(status, InternalApiError(code, "Writing 후보 준비 요청을 처리할 수 없습니다."))
        return
    }

    respond(result)
}
