package jp.co.translacat.languagelearning.features.leveltest.domain.policy

import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.leveltest.domain.model.*
import kotlinx.serialization.json.*

internal object LevelQuestionPolicy {
    private val content = LevelContentContract()

    /**
     * 생성된 문항이 세션, 슬롯, 난이도, 시나리오 및 답변 계약과 일치하는지 검사한다.
     * 내용 또는 필수 음원이 준비되지 않은 경우 AI_SCHEMA_INVALID로 거절한다.
     */
    fun validate(question: LevelQuestionData, session: LevelSession, number: Int, band: Int, scenarios: List<String>) {
        // 비용이 적은 문항 식별자와 슬롯 정책을 먼저 확인해 잘못 연결된 문항의 본문 검사를 건너뛴다.
        val slot = LevelTestRules.slot(number)
        if (question.sessionId != session.id
            || question.questionNumber != number
            || question.totalQuestions != 20
            || question.domain != slot.domain
            || question.itemType != slot.itemType
            || question.complexityBand != band
            || question.instructionLanguage != session.learningLanguage
            || question.generationVersion.isBlank()
            || question.diversityMetadata.requiresBackgroundKnowledge == true
            || question.diversityMetadata.contentHash.isBlank()
            || question.diversityMetadata.contentHash.length > 64
            || question.diversityMetadata.similarityKey.isBlank()
            || question.diversityMetadata.similarityKey.length > 255
            || question.instruction.length > 10000
            || question.promptText.length > 20000
        ) {
            invalid("QUESTION_CONTRACT_MISMATCH")
        }
        if (scenarios.isNotEmpty() && question.diversityMetadata.scenarioCategory.trim().uppercase() !in scenarios) {
            invalid("SCENARIO_BALANCE_MISMATCH")
        }

        // 객관식에는 답변 언어를 쓰지 않는다. 듣기 해석만 모국어를 사용하고 나머지 입력은 학습 언어를 사용한다.
        val expectedLanguage = when (question.answerMode) {
            LevelTestAnswerMode.CHOICE -> null
            else -> if (question.itemType == LevelTestItemType.LISTENING_INTERPRETATION) session.originLanguage else session.learningLanguage
        }
        if (expectedLanguage != question.answerLanguage) invalid("ANSWER_LANGUAGE_MISMATCH")

        // 슬롯과 언어 계약을 통과한 문항은 정답과 참조를 공통 내용 검증기의 형식으로 넘긴다.
        val key = question.internalAnswerKey
        val health = content.inspectValues(
            LevelContentContract.LevelTestDomain.valueOf(question.domain.name),
            LevelContentContract.LevelTestItemType.valueOf(question.itemType.name),
            question.instruction, question.instructionLanguage, session.learningLanguage,
            LevelContentContract.LevelTestAnswerMode.valueOf(question.answerMode.name),
            question.answerLanguage, question.promptText,
            question.options.map { LevelContentContract.Option(it.key, it.text) },
            LevelContentContract.AnswerKey(
                key.correctOptionKey, key.correctOrder, key.selectionPolicy, key.optionScores,
            ),
            question.referencePayload.mapValues { (_, value) -> value.toPlainValue() },
            question.maxAnswerLength, question.maxAudioSeconds,
        )
        if (!health.valid) invalid(health.reason)

        // 본문이 유효하더라도 음원이 필수인 문항은 실제 참조 키가 있어야 사용할 수 있다.
        if (LevelTestRules.requiresAudio(
                question.itemType,
            ) && (question.referenceAudio == null || question.referenceAudio.objectKey.isBlank())
        ) {
            invalid("REFERENCE_AUDIO_MISSING")
        }
    }

    /**
     * 채점 응답이 원래 세션과 문항에 해당하는지 확인하고 점수, 신뢰도와 평가 버전의 범위를 검사한다.
     * 평가 가능 응답에는 점수가 필수이며 위반은 AI_SCHEMA_INVALID로 거절한다.
     */
    fun validateEvaluation(value: LevelEvaluationData, session: LevelSession, item: LevelItem) {
        if (value.sessionId != session.id
            || value.itemId != item.id
            || value.domain != item.data.domain
            || value.itemType != item.data.itemType
            || (value.score != null && value.score !in 0..100)
            || (value.confidence != null && (!value.confidence.isFinite()
            || value.confidence !in 0.0..1.0))
            || (value.evaluable && value.score == null)
            || value.evaluationVersion.isBlank()
        ) invalid("EVALUATION_CONTRACT_MISMATCH")
    }

    // 참조 필드를 공통 검증기가 읽는 값으로 바꾸면서 JSON 문자열과 숫자·불리언을 구분한다.
    private fun JsonElement.toPlainValue(): Any? = when (this) {
        JsonNull -> null
        is JsonObject -> mapValues { (_, value) -> value.toPlainValue() }
        is JsonArray -> map { it.toPlainValue() }
        is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
    }

    private fun invalid(reason: String?): Nothing = throw LevelTestException(
        "AI_SCHEMA_INVALID", 502, "레벨 테스트 AI 계약 검증에 실패했습니다: ${reason ?: "UNKNOWN"}",
    )
}
