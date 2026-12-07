package jp.co.translacat.languagelearning.features.webaiplan.domain

import jp.co.translacat.languagelearning.features.webaiplan.domain.model.WebAiPlan
import java.time.*

internal object WebAiSchedulePolicy {
    /** 매월 없는 날짜는 건너뛰고, 월말과 지정일이 겹치면 한 번만 실행한다. */
    /** 플랜 시간대와 반복 조건을 기준으로 지금까지의 가장 최근 회차 시각을 반환한다. 제한된 탐색 범위에 유효한 날짜가 없으면 계획 오류를 낸다. */
    fun latestOccurrence(plan: WebAiPlan, now: Instant): ZonedDateTime {
        val zone = ZoneId.of(plan.timezone)
        val time = LocalTime.parse(plan.time)
        val today = now.atZone(zone).toLocalDate()

        // 오늘부터 과거 순서로 살펴본다. 예정 시각이 지나지 않은 날짜를 건너뛰어 미래 회차를 바로 열지 않는다.
        for (offset in 0L..370L) {
            val date = today.minusDays(offset)
            val selected = when (plan.recurrence) {
                "DAILY" -> true
                "WEEKLY" -> date.dayOfWeek.value % 7 in plan.weekdays
                "MONTHLY" -> date.dayOfMonth in plan.monthDays ||
                    (plan.includeLastDay && date.dayOfMonth == date.lengthOfMonth())
                else -> false
            }
            // DST 공백은 해당 지역의 다음 유효 시각, 중복 시각은 첫 오프셋으로 고정한다.
            val occurrence = date.atTime(time).atZone(zone)
            if (selected && !occurrence.toInstant().isAfter(now)) return occurrence
        }

        // 허용된 기간 안에 맞는 회차가 없으면 임의로 날짜를 선택하지 않고 입력 오류를 전파한다.
        WebAiPolicy.invalid("유효한 반복 날짜를 찾을 수 없습니다.")
    }
}
