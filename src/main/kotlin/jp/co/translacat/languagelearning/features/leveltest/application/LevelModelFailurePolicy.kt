package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure

/** 범용 transport의 기술 분류를 기존 Python 업무의 예외·status 기준으로 판정한다. */
internal object LevelModelFailurePolicy {
    private val providerCodes = setOf(
        "REFUSAL", "OUTPUT_TOKEN_LIMIT", "RESPONSE_INCOMPLETE", "EMPTY_OUTPUT", "JSON_INVALID",
        "PROVIDER_TIMEOUT", "PROVIDER_UNAVAILABLE", "PROVIDER_CONFIGURATION_ERROR", "PROVIDER_EXECUTION_FAILED",
        "EXECUTION_SCHEMA_INVALID",
    )

    fun originalProvider(failure: ModelExecutionFailure) = failure.code in providerCodes
    fun timeout(failure: ModelExecutionFailure) = failure.code == "MODEL_DEADLINE_EXCEEDED" ||
        failure.failureKind == "TIMEOUT" || (failure.code == "PROVIDER_TIMEOUT" && failure.failureKind == null)

    /** 레벨 문항 생성에서 기술 오류를 다시 시도할지 판정한다. 이전 공급자 HTTP 상태와 파싱 오류 계약을 유지한다. */
    fun retryGeneration(failure: ModelExecutionFailure): Boolean {
        // 기존 Level Test는 retryable 플래그 대신 원본 status를 검사했다. SDK 연결/timeout에는 status가 없었다.
        if (timeout(failure)) return true
        if (failure.failureKind in setOf("SDK_TIMEOUT", "SDK_CONNECTION", "CONNECTION")) return false
        if (failure.failureKind == "HTTP_STATUS") return failure.providerStatus in setOf(429, 500, 502, 503, 504)

        // 공급자 상태가 없는 응답은 내용 거절이나 잘린 출력처럼 생성 자체를 재시도할 수 있는 경우를 구분한다.
        if (failure.code in setOf(
                "REFUSAL", "OUTPUT_TOKEN_LIMIT", "RESPONSE_INCOMPLETE", "EMPTY_OUTPUT", "JSON_INVALID",
            )
        ) return true

        // 마지막으로 실패 종류가 없던 이전 전송 계약의 일반 공급자 오류를 호환 처리한다.
        return failure.failureKind == null && failure.code == "PROVIDER_UNAVAILABLE" && failure.retryable
    }

    fun status(failure: ModelExecutionFailure): Int = when {
        timeout(failure) -> 504
        originalProvider(failure) -> 502
        else -> failure.status
    }
}
