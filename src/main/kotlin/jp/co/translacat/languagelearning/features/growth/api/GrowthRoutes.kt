package jp.co.translacat.languagelearning.features.growth.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import jp.co.translacat.languagelearning.features.growth.application.GrowthUnitOfWork
import jp.co.translacat.languagelearning.features.growth.application.QueryGrowth
import jp.co.translacat.languagelearning.features.growth.domain.exception.GrowthConflict
import jp.co.translacat.languagelearning.features.growth.domain.policy.GrowthPolicy
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.security.INTERNAL_AUTH
import jp.co.translacat.languagelearning.shared.security.InternalUserPrincipal
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.LocalDate

internal const val GROWTH_MAX_BODY_BYTES = 2_105_344

/** 인증한 사용자의 현재 성장 스냅샷과 활동 페이지를 조회하는 LL 내부 라우트를 설치한다. 조회 결과는 해당 사용자 범위로 제한된다. */
internal fun Route.growthRoutes(work: GrowthUnitOfWork) {
    val query = QueryGrowth(work)
    authenticate(INTERNAL_AUTH) {
        post("/internal/v1/language-learning/growth/snapshot") {
            call.growthResponse {
                // 사용자 식별자는 인증에서만 얻는다. 이전 수신/preview 필드는 현재 조회 계약에 없다.
                val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
                val body = call.growthBody()
                require(body.keys.all { it == "masteryKeys" })
                val keys = body["masteryKeys"]?.takeUnless { it is JsonNull }?.jsonArray?.also {
                    require(it.size <= 500)
                }?.map {
                    val value = it.jsonPrimitive
                    require(value.isString && value.content.length <= 200 && value.content.isNotEmpty())
                    value.content
                }

                // 인증 정보와 필터를 검증한 뒤 현재 트랜잭션의 저장 자료만 조회한다.
                query.snapshot(userId, keys).toJson()
            }
        }
        get("/internal/v1/language-learning/growth/activities") {
            call.growthResponse {
                val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId

                // 요청 계정과 지원되는 쿼리 필드를 정한 뒤 날짜 범위·출처·다음 페이지 위치를 검증한다.
                val p = call.request.queryParameters
                require(p.names().all { it in setOf("source", "from", "to", "afterId") })
                val source = p["source"]?.takeIf { it.isNotEmpty() }?.also { require(it in GrowthPolicy.sources) }
                val from = LocalDate.parse(requireNotNull(p["from"]))
                val to = LocalDate.parse(requireNotNull(p["to"]))
                val after = p["afterId"]?.toLong() ?: 0L
                query.activities(userId, source, from, to, after).toJson()
            }
        }
    }
}

// 조회 결과를 JSON으로 반환하고 성장 조회에서 정한 인증·입력·상태 오류를 기존 HTTP 응답으로 변환한다.
private suspend fun ApplicationCall.growthResponse(block: suspend () -> JsonObject) {
    try {
        respond(block())
    } catch (_: jp.co.translacat.languagelearning.features.learner.domain.exception.LearnerUnavailableException) {
        respond(HttpStatusCode.Forbidden, InternalApiError("LEARNER_UNAVAILABLE", "활성 상태의 학습자가 아닙니다."))
    } catch (failure: GrowthConflict) {
        respond(HttpStatusCode.Conflict, InternalApiError(failure.code, "성장 자료 상태를 확인해 주세요."))
    } catch (_: GrowthBodyTooLarge) {
        respond(HttpStatusCode.PayloadTooLarge, InternalApiError("GROWTH_BODY_TOO_LARGE", "성장 요청이 너무 큽니다."))
    } catch (_: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, InternalApiError("GROWTH_INVALID", "성장 요청 형식을 확인해 주세요."))
    } catch (_: java.time.DateTimeException) {
        respond(HttpStatusCode.BadRequest, InternalApiError("GROWTH_INVALID", "날짜 형식을 확인해 주세요."))
    } catch (_: NoSuchElementException) {
        respond(HttpStatusCode.BadRequest, InternalApiError("GROWTH_INVALID", "필수 필드가 없습니다."))
    } catch (_: java.nio.charset.CharacterCodingException) {
        respond(HttpStatusCode.BadRequest, InternalApiError("GROWTH_INVALID", "UTF-8 요청이 필요합니다."))
    }
}

private class GrowthBodyTooLarge : RuntimeException()

// 본문을 바이트 단위로 제한해 읽고 올바른 UTF-8 JSON 객체만 반환한다. 제한 위반이나 디코딩 실패는 라우트에서 처리한다.
private suspend fun ApplicationCall.growthBody(): JsonObject {
    require(request.contentType().match(ContentType.Application.Json))
    val channel = receiveChannel()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)

    // 채널에서 청크를 읽을 때마다 크기를 확인해 전체 입력을 저장하기 전에 초과를 중단한다.
    while (true) {
        val count = channel.readAvailable(buffer)
        if (count == -1) break
        if (output.size() + count > GROWTH_MAX_BODY_BYTES) throw GrowthBodyTooLarge()
        output.write(buffer, 0, count)
    }

    // 전체 바이트를 확보한 뒤 오류 대체 없이 UTF-8을 검사해야 잘못된 문자열이 JSON으로 해석되지 않는다.
    val text = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(output.toByteArray()))
        .toString()
    return Json.parseToJsonElement(text).jsonObject
}
