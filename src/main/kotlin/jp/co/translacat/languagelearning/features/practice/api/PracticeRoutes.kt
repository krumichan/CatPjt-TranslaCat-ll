package jp.co.translacat.languagelearning.features.practice.api

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.practice.application.PracticeAnswerService
import jp.co.translacat.languagelearning.features.practice.application.PracticeContextService
import jp.co.translacat.languagelearning.features.practice.application.PracticeGenerationState
import jp.co.translacat.languagelearning.features.practice.application.PracticeReadService
import jp.co.translacat.languagelearning.features.practice.application.ReadingStudySupport
import jp.co.translacat.languagelearning.features.practice.domain.PracticeDomain
import jp.co.translacat.languagelearning.features.practice.domain.PracticeFailure
import jp.co.translacat.languagelearning.features.practice.domain.PracticePolicy
import jp.co.translacat.languagelearning.shared.http.InternalApiError
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import jp.co.translacat.languagelearning.shared.security.INTERNAL_AUTH
import jp.co.translacat.languagelearning.shared.security.InternalUserPrincipal
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.time.LocalDate

@Serializable
private data class PracticeAnswerRequest(val answer: List<String?>? = null)

/** 인증한 사용자의 일반 연습 조회, 답변 제출, 생성 재시도를 연결한다. ID는 공개 식별자 계약을 따르고 업무 오류는 기존 코드와 상태로 응답한다. */
internal fun Route.practiceRoutes(
    context: PracticeContextService,
    reads: PracticeReadService,
    answers: PracticeAnswerService,
    generation: PracticeGenerationState,
    learningDate: suspend (Long) -> LocalDate,
    study: ReadingStudySupport? = null,
) {
    authenticate(INTERNAL_AUTH) {
        route("/internal/v1/language-learning/practice") {
            get("/today") {
                call.practiceResponse {
                    val userId = call.userId()
                    val domain = call.domain()
                    val mode = call.request.queryParameters["mode"] ?: throw PracticeFailure(
                        "LANGUAGE_LEARNING_SETTING_INVALID", 400,
                    )
                    val set = context.today(userId, domain, mode)
                    reads.get(userId, set.id)
                }
            }

            // 오늘 연습을 여는 동작과 상태 표시를 분리한다. 상태 조회는 학습 날짜에 저장된 정보를 읽는다.
            get("/today/status") {
                call.practiceResponse { reads.statuses(call.userId(), learningDate(call.userId()), call.domain()) }
            }
            get("/today/availability") {
                call.practiceResponse {
                    JsonArray(
                        context.availability(call.userId()).map { (mode, available) ->
                            buildJsonObject {
                                put("mode", mode)
                                put("generationAvailable", available)
                                put(
                                    "reason",
                                    if (available) JsonNull else JsonPrimitive(PracticePolicy.B5_STRUCTURE_DEFERRED),
                                )
                            }
                        },
                    )
                }
            }
            get("/sets/{setId}") {
                call.practiceResponse { reads.get(call.userId(), LearningPublicId.decode(call.parameters["setId"])) }
            }

            // 조회한 회차의 소유 범위에서 재시도 상태를 갱신한 뒤 같은 식별자의 상태를 다시 읽는다.
            post("/sets/{setId}/retry-generation") {
                call.practiceResponse {
                    val set = generation.retry(call.userId(), LearningPublicId.decode(call.parameters["setId"]))
                    reads.get(call.userId(), set.id)
                }
            }
            post("/questions/{questionId}/answers") {
                call.practiceResponse {
                    val body = call.receive<PracticeAnswerRequest>()
                    // 기존 Core와 동일하게 소유권 확인 후 비어 있거나 null인 선택지를 답변 정책에서 거부한다.
                    val answer = body.answer.orEmpty().map { it.orEmpty() }
                    reads.answer(
                        answers.submit(call.userId(), LearningPublicId.decode(call.parameters["questionId"]), answer),
                    )
                }
            }
            if (study != null) {
                route("/sets/{setId}/questions/{questionId}/study") {
                    get {
                        call.practiceResponse {
                            study.get(call.userId(), call.studyId("setId"), call.studyId("questionId"))
                        }
                    }
                    post("/furigana") {
                        call.practiceResponse {
                            study.markFurigana(call.userId(), call.studyId("setId"), call.studyId("questionId"))
                        }
                    }
                    post("/translations") {
                        call.practiceResponse {
                            study.prepareTranslation(call.userId(), call.studyId("setId"), call.studyId("questionId"))
                        }
                    }
                }
            }
            get("/vocabulary/mastery") {
                call.practiceResponse { reads.mastery(call.userId()) }
            }
            get("/report") {
                call.practiceResponse {
                    val from = call.request.queryParameters["from"]?.let(LocalDate::parse) ?: LocalDate.of(1000, 1, 1)
                    val to = call.request.queryParameters["to"]?.let(LocalDate::parse) ?: LocalDate.of(9999, 12, 31)
                    if (to.isBefore(from)) throw PracticeFailure("LANGUAGE_LEARNING_SETTING_INVALID", 400)
                    reads.report(call.userId(), from, to)
                }
            }
        }
    }
}

/** 학습 보조 요청도 나머지 연습 API에서 쓰는 공개 ID를 해석한다. */
private fun ApplicationCall.studyId(name: String): Long = LearningPublicId.decode(parameters[name])

private fun ApplicationCall.userId() = checkNotNull(principal<InternalUserPrincipal>()).user.userId
private fun ApplicationCall.domain() = try {
    PracticeDomain.valueOf(request.queryParameters["domain"] ?: "")
} catch (_: IllegalArgumentException) {
    throw PracticeFailure("LANGUAGE_LEARNING_SETTING_INVALID", 400)
}

/** 연습 작업 결과를 응답하고 알려진 업무 실패에 기존 HTTP 상태와 코드를 전달한다. 다른 오류는 공통 예외 처리로 전파된다. */
private suspend fun ApplicationCall.practiceResponse(action: suspend () -> JsonElement) {
    try {
        respond(action())
    } catch (failure: PracticeFailure) {
        respond(
            HttpStatusCode.fromValue(failure.status),
            InternalApiError(
                failure.code,
                if (failure.code == PracticePolicy.VOCABULARY_RETIRED) "독립 Vocabulary 신규 생성은 종료되었습니다. Reading에서 학습을 시작해 주세요."
                else "Reading/Vocabulary 요청 상태를 확인해 주세요.",
            ),
        )
    }
}
