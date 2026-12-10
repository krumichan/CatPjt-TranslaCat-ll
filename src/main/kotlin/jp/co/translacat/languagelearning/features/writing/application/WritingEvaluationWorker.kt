package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingEvaluationProtocolException
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.LocalDate

/** pending lease를 단일 worker가 소유한다. 모델 대기 중 트랜잭션을 열지 않는다. */
internal class WritingEvaluationWorker(
    private val state: WritingEvaluationState,
    private val execution: WritingEvaluationExecution,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * 답안 평가의 임대를 획득한 경우에만 모델을 호출하고 결과를 게시한다. 이미 선점됐거나 게시할 수 없으면 false다.
     * 평가 실패는 임대 토큰으로 기록하고 코루틴 취소와 예상 밖 실행 오류는 호출자에게 전파한다.
     */
    suspend fun process(
        userId: Long,
        answerId: Long,
        originLanguage: String,
        learningLanguage: String,
        learningDate: LocalDate,
    ): Boolean {
        // 소유권을 먼저 얻어 다른 worker가 진행 중인 답안에는 입력 조회와 모델 요청을 시작하지 않는다.
        val claim = state.claim(userId, answerId) ?: return false
        try {
            val context = state.context(claim, originLanguage, learningLanguage, learningDate)

            // 문맥을 읽은 뒤부터 모델의 공통 기한을 세며 각 호출의 30초 제한과 더 이른 시점을 적용한다.
            val overallDeadline = clock.instant().plus(Duration.ofSeconds(60))
            var lastFailure: RuntimeException? = null
            for (attempt in 1..2) {
                val remaining = Duration.between(clock.instant(), overallDeadline)
                if (remaining.isNegative || remaining.isZero) break
                val perCallDeadline = minOf(overallDeadline, clock.instant().plus(Duration.ofSeconds(30)))

                // 같은 request ID로 결과를 검증하고 현재 임대에서만 게시한다. 이 구간에서는 DB 쓰기 범위를 유지하지 않는다.
                try {
                    val result = execution.evaluate(
                        context.requestId,
                        "DAILY",
                        context.originLanguage,
                        context.learningLanguage,
                        context.compactRequestJson,
                        perCallDeadline,
                    )
                    return state.publish(claim, result, context.learningDate, context.canonicalKeys)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: WritingEvaluationProtocolException) {
                    lastFailure = failure
                } catch (failure: ModelExecutionFailure) {
                    lastFailure = failure
                    // 원본 평가의 두 번 시도는 합법적 거부·SDK 설정 실패에도 동일하게 적용한다.
                    // 새 HTTP 계약·전송 오류는 기존 모델 응답 실패로 섞지 않는다.
                    if (failure.code !in legacyEvaluationFailures) break
                }
            }

            // 시도 중 얻은 실제 오류를 우선 보존하고 오류 없이 기한을 소진했을 때만 시간 초과 코드로 저장한다.
            val code = when (val failure = lastFailure) {
                is WritingEvaluationProtocolException -> failure.code
                is ModelExecutionFailure -> failure.code
                else -> "WRITING_EVALUATION_DEADLINE_EXCEEDED"
            }
            state.fail(claim, code)
            return false

        } catch (cancelled: CancellationException) {
            // 취소를 평가 실패로 기록하지 않아 임대 만료 뒤 중단된 작업을 회수할 수 있게 한다.
            throw cancelled
        } catch (failure: WritingEvaluationContextException) {
            // 원본 언어가 불명인 과제는 모델 호출과 공식 성장 반영 전에 명시적 실패로 보존한다.
            state.fail(claim, failure.code)
            return false
        } catch (failure: RuntimeException) {
            state.fail(claim, "WRITING_EVALUATION_FAILED")
            throw failure
        }
    }

    private companion object {
        val legacyEvaluationFailures = setOf(
            "REFUSAL", "OUTPUT_TOKEN_LIMIT", "RESPONSE_INCOMPLETE", "EMPTY_OUTPUT", "JSON_INVALID",
            "PROVIDER_TIMEOUT", "PROVIDER_UNAVAILABLE", "PROVIDER_CONFIGURATION_ERROR",
            "PROVIDER_EXECUTION_FAILED", "EXECUTION_SCHEMA_INVALID", "MODEL_DEADLINE_EXCEEDED",
        )
    }
}
