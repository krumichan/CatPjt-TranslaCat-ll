package jp.co.translacat.languagelearning.features.practice.application

import jp.co.translacat.languagelearning.features.practice.domain.PracticeFailure
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import kotlinx.coroutines.CancellationException

internal class PracticeGenerationWorker(
    private val state: PracticeGenerationState, private val generator: ReadingGenerationPort,
) {
    /** 생성 가능한 회차의 실행권을 얻어 모델 결과를 게시한다. 권한을 못 얻으면 종료하고 기술 실패는 재시도 가능 여부와 함께 기록하며 취소는 전파한다. */
    suspend fun process(userId: Long, setId: Long) {
        // 짧은 claim 트랜잭션 밖에서 모델을 실행하고 token이 여전히 유효할 때만 결과를 게시한다.
        val claim = state.claim(userId, setId) ?: return
        // 잠금 밖의 외부 작업이 끝난 뒤 상태 저장소가 같은 claim을 소유한 경우에만 게시한다.
        try {
            state.publish(claim, generator.generate(claim))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ModelExecutionFailure) {
            state.fail(claim, failure.code, failure.retryable)
        } catch (failure: PracticeFailure) {
            state.fail(claim, failure.code, false)
        }
    }

    suspend fun recover() {
        state.recoverable().forEach { (userId, setId) -> process(userId, setId) }
    }
}
