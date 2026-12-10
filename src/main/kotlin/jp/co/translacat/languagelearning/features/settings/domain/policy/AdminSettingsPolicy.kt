package jp.co.translacat.languagelearning.features.settings.domain.policy

import jp.co.translacat.languagelearning.features.settings.domain.model.AdminSettings
import jp.co.translacat.languagelearning.features.settings.domain.model.AdminSettingsChange
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException

/** 최신 BE LanguageLearningAdminSetting.update의 범위/필드 간 제약을 유지한다. */
internal object AdminSettingsPolicy {
    /** 기존 정책에 PATCH의 명시값만 덮어쓰고 수치 범위와 상호 제약을 만족하는 후보를 반환한다. 저장은 호출자 책임이다. */
    fun change(current: AdminSettings, request: AdminSettingsChange): AdminSettings {
        // 최소·최대·기본값을 함께 바꿀 수 있으므로 개별 입력 대신 병합한 상태를 검증한다.
        val next = current.copy(
            defaultDailySentenceCount = request.defaultDailySentenceCount ?: current.defaultDailySentenceCount,
            minDailySentenceCount = request.minDailySentenceCount ?: current.minDailySentenceCount,
            maxDailySentenceCount = request.maxDailySentenceCount ?: current.maxDailySentenceCount,
            dailyKeywordMaxCount = request.dailyKeywordMaxCount ?: current.dailyKeywordMaxCount,
            reviewAvailableDays = request.reviewAvailableDays ?: current.reviewAvailableDays,
            levelRecheckRecommendationDays = request.levelRecheckRecommendationDays
                ?: current.levelRecheckRecommendationDays,
            adaptiveWritingEnabled = request.adaptiveWritingEnabled ?: current.adaptiveWritingEnabled,
            aiEvaluationEnabled = request.aiEvaluationEnabled ?: current.aiEvaluationEnabled,
            speakingEnabled = request.speakingEnabled ?: current.speakingEnabled,
            speakingEvaluationEnabled = request.speakingEvaluationEnabled ?: current.speakingEvaluationEnabled,
            defaultDailySpeakingGoalMinutes = request.defaultDailySpeakingGoalMinutes
                ?: current.defaultDailySpeakingGoalMinutes,
            minDailySpeakingGoalMinutes = request.minDailySpeakingGoalMinutes ?: current.minDailySpeakingGoalMinutes,
            maxDailySpeakingGoalMinutes = request.maxDailySpeakingGoalMinutes ?: current.maxDailySpeakingGoalMinutes,
            dailySpeakingHardLimitMinutes = request.dailySpeakingHardLimitMinutes
                ?: current.dailySpeakingHardLimitMinutes,
            dailySpeakingSessionLimit = request.dailySpeakingSessionLimit ?: current.dailySpeakingSessionLimit,
            maxSessionMinutes = request.maxSessionMinutes ?: current.maxSessionMinutes,
            maxTurnsPerSession = request.maxTurnsPerSession ?: current.maxTurnsPerSession,
            minValidAudioSeconds = request.minValidAudioSeconds ?: current.minValidAudioSeconds,
            maxTurnAudioSeconds = request.maxTurnAudioSeconds ?: current.maxTurnAudioSeconds,
            maxAudioFileBytes = request.maxAudioFileBytes ?: current.maxAudioFileBytes,
            rawAudioRetentionDays = request.rawAudioRetentionDays ?: current.rawAudioRetentionDays,
            reportedAudioRetentionDays = request.reportedAudioRetentionDays ?: current.reportedAudioRetentionDays,
            activeSessionResumeHours = request.activeSessionResumeHours ?: current.activeSessionResumeHours,
            automaticRetryLimitPerStage = request.automaticRetryLimitPerStage ?: current.automaticRetryLimitPerStage,
            manualRetryLimitPerStage = request.manualRetryLimitPerStage ?: current.manualRetryLimitPerStage,
            sttTimeoutSeconds = request.sttTimeoutSeconds ?: current.sttTimeoutSeconds,
            ttsTimeoutSeconds = request.ttsTimeoutSeconds ?: current.ttsTimeoutSeconds,
            evaluationTimeoutSeconds = request.evaluationTimeoutSeconds ?: current.evaluationTimeoutSeconds,
            levelTestQuestionPoolTargetSize = request.levelTestQuestionPoolTargetSize
                ?: current.resolvedQuestionPoolTarget(),
            levelTestQuestionPoolReplenishmentEnabled = request.levelTestQuestionPoolReplenishmentEnabled
                ?: current.levelTestQuestionPoolReplenishmentEnabled,
        )

        // 교차 제약을 모두 통과한 정책만 반환해 저장과 감사 기록에 같은 값을 쓰게 한다.
        validate(next)
        return next
    }

    /** 병합된 관리자 정책이 허용 범위를 벗어나면 BE와 같은 설정 오류 코드로 실패한다. */
    fun validate(v: AdminSettings) {
        // 쓰기와 말하기의 기본 목표는 각 최소·최대 사이에 있어야 하며 말하기 절대 한도는 최대치 이상이어야 한다.
        val writingInvalid =
            v.minDailySentenceCount < 1
                || v.maxDailySentenceCount < v.minDailySentenceCount
                || v.maxDailySentenceCount > 100
                || v.defaultDailySentenceCount !in v.minDailySentenceCount..v.maxDailySentenceCount
                || v.dailyKeywordMaxCount !in 0..20
                || v.reviewAvailableDays !in 1..365
                || v.levelRecheckRecommendationDays !in 1..3650
        val goalInvalid =
            v.minDailySpeakingGoalMinutes < 1
                || v.maxDailySpeakingGoalMinutes < v.minDailySpeakingGoalMinutes
                || v.defaultDailySpeakingGoalMinutes !in v.minDailySpeakingGoalMinutes..v.maxDailySpeakingGoalMinutes
                || v.dailySpeakingHardLimitMinutes < v.maxDailySpeakingGoalMinutes
                || v.dailySpeakingHardLimitMinutes > 240

        // 학습 목표와 별개인 세션 한도를 확인한 뒤 업로드 크기·시간과 보존 기간 경계를 검증한다.
        val sessionInvalid =
            v.dailySpeakingSessionLimit !in 1..100
                || v.maxSessionMinutes !in 1..10
                || v.maxTurnsPerSession !in 1..20

        // JSON으로 표현할 수 없는 NaN/Infinity도 내부 호출에서 명확히 거부한다.
        val audioInvalid =
            !v.minValidAudioSeconds.isFinite()
                || v.minValidAudioSeconds !in 0.1..10.0
                || v.maxTurnAudioSeconds < v.minValidAudioSeconds
                || v.maxTurnAudioSeconds > 60
                || v.maxAudioFileBytes !in 1024L..(10L * 1024 * 1024)
        val retentionInvalid =
            v.rawAudioRetentionDays !in 1..365
                || v.reportedAudioRetentionDays < v.rawAudioRetentionDays
                || v.reportedAudioRetentionDays > 365

        // 단계별 재시도 횟수와 시간 한도는 함께 확인하고 기존 계약처럼 첫 항목을 노출하지 않는 단일 오류로 응답한다.
        val retryInvalid = v.automaticRetryLimitPerStage !in 0..2 || v.manualRetryLimitPerStage !in 0..1
        val timeoutInvalid =
            v.sttTimeoutSeconds < 1
                || v.ttsTimeoutSeconds < 1
                || v.evaluationTimeoutSeconds < 1
                || v.activeSessionResumeHours !in 1..24

        if (
            writingInvalid
            || goalInvalid
            || sessionInvalid
            || audioInvalid
            || retentionInvalid
            || retryInvalid
            || timeoutInvalid
            || v.resolvedQuestionPoolTarget() !in 100..100_000
        ) throw LearningBusinessException(
            UserSettingsPolicy.INVALID,
            "언어학습 관리자 설정값이 유효하지 않습니다.",
        )
    }
}
