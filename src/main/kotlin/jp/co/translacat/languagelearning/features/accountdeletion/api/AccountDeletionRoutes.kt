package jp.co.translacat.languagelearning.features.accountdeletion.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import jp.co.translacat.languagelearning.features.accountdeletion.application.*
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.security.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

@Serializable
private data class AccountDeletionCapability(val version: String = "ll-account-deletion-v1", val ready: Boolean)

/** 계정 소유자에게 허용된 내부 삭제 요청과 준비 확인 경로를 등록한다. 준비되지 않은 DB나 음성 저장소에서는 삭제를 받지 않으며 응답은 캐시하지 않는다. */
internal fun Route.accountDeletionRoutes(service: AccountDeletionService, storageReady: () -> Boolean) {
    authenticate(ACCOUNT_DELETION_AUTH) {
        route("/internal/v1/language-learning/accounts/{userId}/deletion") {
            // 삭제 준비 상태라도 다른 사용자에게 노출되지 않도록 먼저 경로 사용자와 인증 주체를 확인한다.
            get("/capabilities") {
                call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                try {
                    call.owner()
                    val ready = storageReady() && service.ready()
                    call.respond(
                        if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
                        AccountDeletionCapability(ready = ready)
                    )
                } catch (failure: AccountDeletionFailure) {
                    call.failure(failure)
                }
            }

            // 인가와 저장소 준비를 확인한 요청만 본문을 읽고 삭제 서비스에 들어간다.
            post {
                call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                try {
                    val user = call.owner()
                    if (!storageReady() || !service.ready()) throw AccountDeletionFailure("ACCOUNT_DELETION_NOT_READY", 503)
                    call.respond(service.delete(user, call.deletionBody()))
                } catch (failure: AccountDeletionFailure) {
                    call.failure(failure)
                }
            }
        }
    }
}

private fun ApplicationCall.owner(): Long {
    val raw = parameters["userId"] ?: throw AccountDeletionFailure("ACCOUNT_DELETION_INVALID", 400)
    if (!Regex("[1-9][0-9]{0,18}").matches(raw)) throw AccountDeletionFailure("ACCOUNT_DELETION_INVALID", 400)
    val user = raw.toLongOrNull() ?: throw AccountDeletionFailure("ACCOUNT_DELETION_INVALID", 400)
    if (principal<AccountDeletionPrincipal>()?.userId != user) throw AccountDeletionFailure("ACCOUNT_DELETION_FORBIDDEN", 403)
    return user
}

private suspend fun ApplicationCall.failure(value: AccountDeletionFailure) {
    respond(HttpStatusCode.fromValue(value.status), InternalApiError(value.code, "계정 삭제 요청을 확인해 주세요."))
}

/** 삭제 JSON 본문을 한 번 소비한다. 미지원 MIME, 초과 크기, 잘못된 UTF-8·필드·중복 키는 해당 상태의 AccountDeletionFailure로 전달한다. */
private suspend fun ApplicationCall.deletionBody(): AccountDeletionRequest {
    if (!request.contentType().match(ContentType.Application.Json)) throw AccountDeletionFailure("ACCOUNT_DELETION_INVALID", 415)
    // 전송 크기/문자 인코딩/중복·알 수 없는 필드를 먼저 제한하며 사용자 입력은 오류 응답에 넣지 않는다.
    val input = receiveChannel()
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(2049)
    while (true) {
        val count = input.readAvailable(buffer)
        if (count == -1) break
        if (bytes.size() + count > 2048) throw AccountDeletionFailure("ACCOUNT_DELETION_INVALID", 413)
        bytes.write(buffer, 0, count)
    }

    // 스트림의 크기가 기준을 통과한 뒤에만 UTF-8을 엄격히 해석한다. 숫자나 불리언을 요청 문자열로 강제 변환하지 않는다.
    try {
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        val json = Json.parseToJsonElement(text) as? JsonObject ?: error("invalid")
        if (json.keys != setOf("operationId", "requestedAtUtc") || topLevelMemberCount(text) != 2) error("invalid")

        // 기본 파서가 중복 키를 잃을 수 있어 원문의 멤버 수도 검사한 후 문자열 값을 읽는다.
        fun string(name: String): String {
            val value = json[name] as? JsonPrimitive ?: error("invalid")
            if (!value.isString) error("invalid")
            return value.content
        }
        return AccountDeletionRequest(string("operationId"), string("requestedAtUtc"))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw AccountDeletionFailure("ACCOUNT_DELETION_INVALID", 400)
    }
}

/** 문법 검사를 이미 통과한 객체의 최상위 멤버 수를 반환한다. 호출자는 파싱한 키 집합과 수를 대조해 원문에 중복 키가 있었는지 판단한다. */
private fun topLevelMemberCount(text: String): Int {
    var quoted = false
    var escaped = false
    var depth = 0
    var members = 0

    // 따옴표 안의 콜론과 escape를 먼저 제외하고, 인용 밖의 괄호 깊이로 최상위 멤버만 센다.
    for (character in text) {
        if (quoted) {
            if (escaped) escaped = false
            else when (character) {
                '\\' -> escaped = true
                '"' -> quoted = false
            }
        } else {
            when (character) {
                '"' -> quoted = true
                '{', '[' -> depth++
                '}', ']' -> depth--
                ':' -> if (depth == 1) members++
            }
        }
    }
    return members
}
