package jp.co.translacat.languagelearning.features.growth.api

import jp.co.translacat.languagelearning.features.growth.domain.model.*
import kotlinx.serialization.json.*

/** 지정 필드를 명시적 JSON null, 숫자, 불리언 또는 문자열로 추가해 기존 wire 타입을 보존한다. */
internal fun JsonObjectBuilder.nullable(name: String, value: Any?) {
    put(
        name,
        when (value) {
            null -> JsonNull
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            else -> JsonPrimitive(value.toString())
        },
    )
}

/** 성장 프로필의 기준점, 영역별 성과와 보정 상태를 API의 현재 필드명 및 nullable 형태로 반환한다. */
internal fun GrowthProfile.toJson() = buildJsonObject {
    nullable("profileVersion", profileVersion)
    nullable("state", state)
    nullable("baseLevelScore", baseLevelScore)
    nullable("calibrationStartedDate", calibrationStartedDate)
    nullable("calibrationCompletedDate", calibrationCompletedDate)

    // 기준점과 보정 상태 뒤에 개별 영역 점수와 훈련 난이도별 성과를 담는다.
    nullable("meaningScore", meaningScore)
    nullable("grammarScore", grammarScore)
    nullable("vocabularyScore", vocabularyScore)
    nullable("naturalnessScore", naturalnessScore)
    nullable("expressionScore", expressionScore)
    nullable("reviewPerformance", reviewPerformance)
    nullable("normalPerformance", normalPerformance)
    nullable("challengePerformance", challengePerformance)

    // 표시용 평가 수·경향과 기준점 완료 식별자를 같은 프로필 버전으로 묶는다.
    nullable("evaluationCount", evaluationCount)
    nullable("confidence", confidence)
    nullable("trend", trend)
    nullable("additionalSignalsJson", additionalSignalsJson)
    nullable("baselineCompletionId", baselineCompletionId)
    nullable("baselineCompletedAt", baselineCompletedAt)
}

internal fun KeywordMastery.toJson() = buildJsonObject {
    put("canonicalKey", canonicalKey); put("score", score); put("evaluationCount", evaluationCount)
    put("selectedCount", selectedCount); nullable("lastSelectedDate", lastSelectedDate)
}

internal fun GrowthSignal.toJson() = buildJsonObject {
    put("key", key); put("occurrenceCount", occurrenceCount)
}

/** 저장된 활동 메타데이터와 이 활동에 연결된 지표를 기존 배열 형태로 직렬화한다. */
internal fun GrowthActivity.toJson(metrics: List<GrowthMetric>) = buildJsonObject {
    nullable("id", id)
    nullable("source", source)
    nullable("referenceId", referenceId)
    nullable("learningDate", learningDate)
    nullable("title", title)
    nullable("durationSeconds", durationSeconds)
    nullable("status", status)
    nullable("overallScore", overallScore)
    nullable("evaluationConfidence", evaluationConfidence)
    nullable("startedAt", startedAt)
    nullable("completedAt", completedAt)
    nullable("metadataJson", metadataJson)

    // 활동의 요약 필드를 먼저 작성하고 현재 페이지가 조회한 지표를 순서대로 붙인다.
    put("metrics", JsonArray(metrics.map { it.toJson() }))
}

internal fun GrowthMetric.toJson() = buildJsonObject {
    put("metricType", metricType); put("state", state); nullable("score", score)
    nullable("confidence", confidence); nullable("notEvaluableReason", notEvaluableReason)
}

internal fun GrowthSnapshot.toJson() = buildJsonObject {
    put("userId", userId)
    put("profile", profile?.toJson() ?: JsonNull)
    put("masteries", JsonArray(masteries.map { it.toJson() }))
    put(
        "signals",
        buildJsonObject { signals.forEach { (type, values) -> put(type, JsonArray(values.map { it.toJson() })) } },
    )
}

internal fun GrowthActivityPage.toJson() = buildJsonObject {
    put("userId", userId)
    put("activities", JsonArray(activities.map { (activity, metrics) -> activity.toJson(metrics) }))
    nullable("nextAfterId", nextAfterId)
    put("projectionRevision", projectionRevision)
}
