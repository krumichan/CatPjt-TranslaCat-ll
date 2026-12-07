package jp.co.translacat.languagelearning.features.overview.application

import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import kotlinx.serialization.json.*
import java.time.Duration
import java.time.LocalDate

internal object HistoryProjection {
    val sources = listOf("WRITING", "SPEAKING", "LISTENING", "READING", "VOCABULARY", "LEVEL_TEST", "WEB_AI")
    fun days(raw: String?): Int = raw?.trim()?.lowercase()?.takeIf { it.endsWith("d") }
        ?.dropLast(1)?.toIntOrNull()?.coerceIn(1, 365) ?: 30

    /** 이력 목록을 완료 또는 평가 상태로 좁힌 뒤, 최신 학습일과 같은 날짜의 고정 출처 순서로 정렬한다. */
    fun history(values: List<JsonObject>, status: String?): JsonArray = JsonArray(
        // 완료 상태와 평가 상태에 같은 필터를 적용해 둘 중 하나라도 기존 조건을 만족하는 행을 남긴다.
        values.filter {
            status.isNullOrBlank() || status.equals(it.text("completionStatus"), true) || status.equals(
                it.text("evaluationStatus"), true,
            )
        }
            .sortedWith(
                compareByDescending<JsonObject> { it.date("learningDate") }.thenBy {
                    sources.indexOf(
                        it.text("source"),
                    )
                },
            ),
    )

    /** 저장된 읽기·단어 연습 결과를 공통 이력 항목으로 변환한다. 완료한 경우만 경과 시간을 계산하고 기존 공식 점수·상태를 그대로 전달한다. */
    fun practice(set: JsonObject): JsonObject {
        // 미완료 활동의 소요 시간은 0으로 두고 완료 활동만 실제 경과 시간을 사용한다.
        val source = checkNotNull(set.text("domain"))
        val duration = if (set.text("completedAt") == null) 0 else Duration.between(
            set.time("startedAt"), set.time("completedAt"),
        ).seconds.coerceAtLeast(0)

        // 출처와 시간을 반영해 공통 이력의 공개 응답과 상세 링크용 ID를 구성한다.
        return buildJsonObject {
            put("originLanguage", set["originLanguage"] ?: JsonNull)
            put("learningLanguage", set["learningLanguage"] ?: JsonNull)
            put("activityId", "$source:${set.text("setId")}"); put("source", source); put(
            "learningDate", set.getValue("learningDate"),
        )
            put("title", "${if (source == "READING") "Reading" else "Vocabulary"} · ${set.text("mode")}")
            put("topic", set.getValue("mode")); put("durationSeconds", duration); put(
            "overallScore", set.getValue("officialScore"),
        )
            put("completionStatus", set.getValue("status")); put("evaluationStatus", set.getValue("status"))
        }
    }

    /** 완료 날짜 집합과 기준 일자로 현재·최장 연속 학습 일수와 마지막 학습일을 반환한다. 오늘 미완료이면 어제까지의 연속 기록을 현재에 포함한다. */
    fun streak(dates: Set<LocalDate>, today: LocalDate): JsonObject {
        // 오늘이 비어 있어도 어제까지 이어진 학습을 현재 연속 일수로 표시한다.
        var cursor = if (today in dates) today else today.minusDays(1)
        var current = 0
        while (cursor in dates) {
            current++
            cursor = cursor.minusDays(1)
        }

        // 전체 완료일을 날짜 순서로 읽어 가장 긴 연속 구간을 계산한다.
        var longest = 0
        var running = 0
        var previous: LocalDate? = null
        for (date in dates.sorted()) {
            running = if (previous?.plusDays(1) == date) running + 1 else 1
            longest = maxOf(longest, running)
            previous = date
        }

        return buildJsonObject {
            put("current", current);
            put("longest", longest)
            put("lastStudyDate", dates.maxOrNull()?.toString()?.let(::JsonPrimitive) ?: JsonNull)
        }
    }

    fun activity(value: String): Pair<String, Long> {
        // 외부 복합 ID의 출처·숫자 형식 오류는 기존 이력 조회 오류로 유지한다.
        val parts = value.split(':', limit = 2)
        if (parts.size != 2) notFound()
        val source = parts[0].uppercase().takeIf { it in sources } ?: notFound()
        return source to (parts[1].toLongOrNull() ?: notFound())
    }

    fun notFound(): Nothing =
        throw LearningBusinessException("LANGUAGE_LEARNING_DAILY_SET_NOT_FOUND", "학습 이력을 찾을 수 없습니다.")
}
