package jp.co.translacat.languagelearning.features.writing.application

/** 원본 Python의 생성 후보 거부와 필수 검증 실패를 구분한다. */
internal fun writingGeneratorRejection(code: String): String? = when (code) {
    "REFUSAL" -> "GENERATOR_PROVIDER_REFUSAL"
    "OUTPUT_TOKEN_LIMIT" -> "GENERATOR_OUTPUT_TOKEN_LIMIT"
    "RESPONSE_INCOMPLETE" -> "GENERATOR_RESPONSE_INCOMPLETE"
    "EMPTY_OUTPUT" -> "GENERATOR_EMPTY_RESPONSE"
    "JSON_INVALID" -> "GENERATOR_JSON_INVALID"
    else -> null
}

internal data class WritingPublicFailure(val status: Int, val code: String)

/**
 * 생성 단계와 내부 오류 코드를 받아 외부 HTTP 상태와 공개 메시지 코드를 결정한다.
 * 검증 단계의 일반 실패보다 알려진 설정·기한·입력 검증 오류를 먼저 판단해 기존 응답을 보존한다.
 */
internal fun writingPublicFailure(code: String, stage: String?): WritingPublicFailure = when {
    code in setOf("EXECUTION_SCHEMA_INVALID", "PROVIDER_CONFIGURATION_ERROR") ->
        WritingPublicFailure(502, "WRITING_PROVIDER_CONFIGURATION_ERROR")

    code == "WRITING_GENERATION_DEADLINE_EXCEEDED" -> WritingPublicFailure(504, code)
    code in setOf("WRITING_GENERATION_VALIDATION_EXHAUSTED", "WRITING_SOURCE_LANGUAGE_EXHAUSTED") ->
        WritingPublicFailure(422, code)

    // 직접 매핑되지 않은 검증 장애에 우선 응답하고, 나머지 전송 장애에 생성 불가 코드를 적용한다.
    stage == "VERIFICATION" || code == "VERIFIER_SCHEMA_INVALID" ->
        WritingPublicFailure(503, "WRITING_VERIFICATION_UNAVAILABLE")

    code in setOf(
        "PROVIDER_TIMEOUT", "PROVIDER_UNAVAILABLE", "MODEL_EXECUTION_TRANSPORT",
        "MODEL_DEADLINE_EXCEEDED",
    ) -> WritingPublicFailure(503, "WRITING_GENERATION_UNAVAILABLE")

    else -> WritingPublicFailure(502, "WRITING_INTERNAL_ERROR")
}
