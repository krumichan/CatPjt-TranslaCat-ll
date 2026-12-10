package jp.co.translacat.languagelearning.features.writing.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import jp.co.translacat.languagelearning.features.writing.application.*
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingSet
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingSetStatus
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import jp.co.translacat.languagelearning.shared.security.INTERNAL_AUTH
import jp.co.translacat.languagelearning.shared.security.InternalUserPrincipal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.time.LocalDate

private const val ROOT = "/internal/v1/language-learning/writing/daily"

internal data class WritingAnswerRouteContext(
    val today: LocalDate,
    val reviewDays: Int,
    val aiEvaluationEnabled: Boolean,
    val originLanguage: String,
    val learningLanguage: String,
)

/**
 * 내부 사용자 주체로 세트 준비·조회·재시도·재생성과 답안 제출·평가 재개를 등록한다.
 * 생성과 평가는 저장된 작업을 앱 범위에서 실행하며 재생성은 원자 교체 결과까지 기다린다.
 */
internal fun Route.writingPreparedRoutes(
    state: WritingGenerationState,
    worker: WritingGenerationWorker,
    read: WritingReadService,
    readContext: suspend (Long) -> Pair<LocalDate, Int>,
    answers: WritingAnswerState,
    evaluation: WritingEvaluationWorker,
    answerContext: suspend (Long) -> WritingAnswerRouteContext,
    regenerationAllowed: suspend () -> Boolean,
    createSet: suspend (Long, WritingType) -> WritingSet,
) {
    authenticate(INTERNAL_AUTH) {
        // 인증 주체와 유효한 쓰기 유형을 확인한 뒤 사용자별 저장 스냅샷을 생성하거나 이전 작업을 재사용한다.
        post("$ROOT/sets") {
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            val type = try {
                val body = call.readWritingBody()
                require(body.keys == setOf("writingType"))
                WritingType.valueOf(body.getValue("writingType").jsonPrimitive.content)
            } catch (failure: RuntimeException) {
                if (failure is CancellationException) throw failure
                // 요청 원문 없이 실패 지점과 예외 종류만 남겨 BE 직렬화 계약을 추적한다.
                val line = failure.stackTrace.firstOrNull {
                    it.className.contains("WritingPreparedRoutes")
                }?.lineNumber
                call.application.environment.log.warn(
                    "Writing prepared request rejected. line={} type={}",
                    line,
                    failure.javaClass.simpleName,
                )
                call.respond(
                    HttpStatusCode.BadRequest,
                    InternalApiError(
                        "WRITING_REQUEST_INVALID",
                        "Writing 생성 요청을 확인해 주세요.",
                    ),
                )
                return@post
            }

            // 기존 세트의 재요청은 snapshot을 유지하고, 신규 경로가 선점한 날짜·유형은 충돌로 돌려준다.
            val set = try {
                createSet(userId, type)
            } catch (failure: IllegalArgumentException) {
                if (failure.message != "WRITING_POLICY_CONFLICT") throw failure
                call.respond(HttpStatusCode.Conflict,
                    InternalApiError("WRITING_POLICY_CONFLICT", "같은 날짜와 유형의 Writing 세트가 이미 있습니다."))
                return@post
            }
            if (set.status == WritingSetStatus.GENERATING) {
                val stored = Json.parseToJsonElement(set.snapshotJson).jsonObject
                val app = call.application
                app.launch(CoroutineName("writing-generate-${set.id}")) {
                    try {
                        worker.process(userId, set.id, stored)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        app.environment.log.warn(
                            "Writing dispatch failed. type={}",
                            failure.javaClass.simpleName,
                        )
                    }
                }
            }
            val (today, reviewDays) = readContext(userId)
            call.respond(
                if (set.status == WritingSetStatus.GENERATING) HttpStatusCode.Accepted else HttpStatusCode.OK,
                checkNotNull(read.byId(userId, set.id, today, reviewDays)),
            )
        }

        // 공개 세트 ID를 같은 사용자 조건으로 읽고 복습 가능 여부는 사용자 학습일에서 계산한다.
        get("$ROOT/sets/{setId}") {
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            val setId = LearningPublicId.decode(call.parameters["setId"])
            val (today, reviewDays) = readContext(userId)
            val result = read.byId(userId, setId, today, reviewDays)
            if (result == null) call.respond(
                HttpStatusCode.BadRequest,
                checkNotNull(writingStateError("WRITING_SET_NOT_FOUND")),
            )
            else call.respond(result)
        }

        // 최초 생성 재시도에서는 저장 상태를 먼저 복구하고 아직 생성이 필요한 경우에만 작업을 제출한다.
        post("$ROOT/sets/{setId}/retry-generation") {
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            val setId = LearningPublicId.decode(call.parameters["setId"])
            val set = state.retry(userId, setId)
            if (set == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    checkNotNull(writingStateError("WRITING_SET_NOT_FOUND")),
                )
                return@post
            }

            // 명시 재시도에서만 PARTIAL/FAILED를 생성 상태로 되돌리고 저장된 snapshot을 사용한다.
            if (set.status == WritingSetStatus.GENERATING) {
                val stored = Json.parseToJsonElement(set.snapshotJson).jsonObject
                val app = call.application
                app.launch(CoroutineName("writing-retry-${set.id}")) {
                    try {
                        worker.process(userId, set.id, stored)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        app.environment.log.warn(
                            "Writing retry dispatch failed. type={}",
                            failure.javaClass.simpleName,
                        )
                    }
                }
            }
            val (today, reviewDays) = readContext(userId)
            call.respond(
                if (set.status == WritingSetStatus.GENERATING) HttpStatusCode.Accepted else HttpStatusCode.OK,
                checkNotNull(read.byId(userId, set.id, today, reviewDays)),
            )
        }

        // 현재 정책이 허용하고 세트가 공개된 뒤에만 미응답 슬롯을 다시 만든다.
        post("$ROOT/sets/{setId}/regenerate") {
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            val setId = LearningPublicId.decode(call.parameters["setId"])
            if (!regenerationAllowed()) {
                call.respond(HttpStatusCode.BadRequest, checkNotNull(writingStateError("WRITING_GENERATION_DISABLED")))
                return@post
            }

            // 기존 BE와 같이 재생성은 검증된 모든 교체 문항의 원자 게시가 끝날 때까지 기다린다.
            val result = try {
                state.requireOpen(userId, setId)
                worker.regenerateFromSnapshot(userId, setId)
            } catch (failure: RuntimeException) {
                if (call.respondWritingStateFailure(failure)) return@post
                throw failure
            }
            if (result.failureCode != null) {
                val failure = writingPublicFailure(result.failureCode, result.failureStage)
                call.respond(
                    HttpStatusCode.fromValue(failure.status),
                    InternalApiError(failure.code, "Writing 재생성에 실패했습니다. 기존 문항은 보존되었습니다."),
                )
                return@post
            }
            val (today, reviewDays) = readContext(userId)
            call.respond(checkNotNull(read.byId(userId, setId, today, reviewDays)))
        }

        // 이력은 날짜와 유형으로 요청하도록 해 오늘의 준비 상태나 세트 번호에 의존하지 않는다.
        get("$ROOT/history/{date}") {
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            val date = runCatching { LocalDate.parse(call.parameters["date"]) }.getOrNull()
            val type = runCatching { WritingType.valueOf(call.request.queryParameters["writingType"] ?: "FREE") }
                .getOrNull()
            if (date == null || type == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    InternalApiError(
                        "WRITING_REQUEST_INVALID",
                        "Writing 조회 날짜와 유형을 확인해 주세요.",
                    ),
                )
                return@get
            }
            val (today, reviewDays) = readContext(userId)
            val result = read.byDate(userId, date, type, today, reviewDays)
            if (result == null) call.respond(
                HttpStatusCode.NotFound,
                InternalApiError("WRITING_SET_NOT_FOUND", "Writing 세트를 찾을 수 없습니다."),
            )
            else call.respond(result)
        }

        // 원본과 일치하는 선택적 리비전을 해석하고, 본문 형식이 유효할 때만 답안 트랜잭션을 호출한다.
        post("$ROOT/items/{itemId}/answers") {
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            val itemId = LearningPublicId.decode(call.parameters["itemId"])
            val body = try {
                call.readWritingBody()
            } catch (failure: RuntimeException) {
                if (failure is CancellationException) throw failure
                call.respond(
                    HttpStatusCode.BadRequest,
                    InternalApiError(
                        "WRITING_REQUEST_INVALID",
                        "Writing 답변 요청을 확인해 주세요.",
                    ),
                )
                return@post
            }
            val answerText = (body["answer"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val revisionValue = body["contentRevision"]
            if (answerText == null) {
                call.respond(HttpStatusCode.BadRequest, checkNotNull(writingStateError("WRITING_ANSWER_REQUIRED")))
                return@post
            }
            if (
                revisionValue != null
                && revisionValue !is JsonNull
                && (revisionValue !is JsonPrimitive || !revisionValue.isString)
            ) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    InternalApiError(
                        "WRITING_REQUEST_INVALID",
                        "Writing 답변 요청을 확인해 주세요.",
                    ),
                )
                return@post
            }
            val context = answerContext(userId)

            // 답변·PENDING 평가를 같은 트랜잭션에서 저장한 뒤 앱 범위에 외부 평가를 맡긴다.
            val saved = try {
                answers.submit(
                    userId, itemId, answerText,
                    if (revisionValue == null || revisionValue is JsonNull) null else revisionValue.jsonPrimitive.content,
                    context.today,
                    context.reviewDays, context.aiEvaluationEnabled,
                )
            } catch (failure: RuntimeException) {
                if (call.respondWritingStateFailure(failure)) return@post
                throw failure
            }

            // 저장 직후 응답 값부터 읽고 그 뒤 작업을 시작해 제출 응답이 모델 결과의 타이밍에 의존하지 않게 한다.
            val result = checkNotNull(read.answer(userId, saved.id))
            val app = call.application
            app.launch(CoroutineName("writing-evaluate-${saved.id}")) {
                try {
                    evaluation.process(
                        userId,
                        saved.id,
                        context.originLanguage,
                        context.learningLanguage,
                        context.today,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    app.environment.log.warn(
                        "Writing evaluation dispatch failed. type={}",
                        failure.javaClass.simpleName,
                    )
                }
            }
            call.respond(result)
        }

        // 오늘의 대기 답안만 다시 보내며 실제 평가 시작 여부는 worker의 상태 임대가 결정한다.
        post("$ROOT/items/{itemId}/evaluation/resume") {
            val userId = checkNotNull(call.principal<InternalUserPrincipal>()).user.userId
            val itemId = LearningPublicId.decode(call.parameters["itemId"])
            val context = answerContext(userId)
            val answerId = try {
                answers.pendingToday(userId, itemId, context.today)
            } catch (failure: RuntimeException) {
                if (call.respondWritingStateFailure(failure)) return@post
                throw failure
            }
            if (answerId != null) {
                val app = call.application
                app.launch(CoroutineName("writing-evaluate-$answerId")) {
                    try {
                        evaluation.process(
                            userId, answerId, context.originLanguage,
                            context.learningLanguage, context.today,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        app.environment.log.warn(
                            "Writing evaluation resume failed. type={}",
                            failure.javaClass.simpleName,
                        )
                    }
                }
            }
            call.respond(HttpStatusCode.OK)
        }
    }
}

private suspend fun ApplicationCall.respondWritingStateFailure(failure: RuntimeException): Boolean {
    val code = failure.message ?: return false
    val error = writingStateError(code) ?: return false
    respond(HttpStatusCode.BadRequest, error)
    return true
}

/** 최대 256KiB의 UTF-8 JSON 객체를 읽는다. 잘못된 미디어 타입·크기·JSON 또는 읽기 취소는 호출자에게 전파한다. */
private suspend fun ApplicationCall.readWritingBody(): JsonObject {
    require(request.contentType().match(ContentType.Application.Json))
    val limit = 256 * 1024
    val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    require(declared == null || declared in 0..limit.toLong())

    // Content-Length가 없더라도 수신 바이트를 직접 세어 확인한 상한을 넘기지 않게 한다.
    val input = receiveChannel()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val size = input.readAvailable(buffer, 0, buffer.size)
        if (size < 0) break
        require(output.size() + size <= limit)
        if (size == 0) {
            kotlinx.coroutines.yield()
            continue
        }
        output.write(buffer, 0, size)
    }

    // 읽기가 끝난 뒤 UTF-8로 변환하고 JSON 객체를 요구해 잘린 데이터와 배열 루트를 거부한다.
    return Json.parseToJsonElement(output.toString(Charsets.UTF_8)).jsonObject
}
