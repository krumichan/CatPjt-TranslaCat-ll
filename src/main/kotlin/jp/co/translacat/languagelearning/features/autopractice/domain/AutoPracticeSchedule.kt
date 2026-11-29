package jp.co.translacat.languagelearning.features.autopractice.domain

import kotlinx.serialization.Serializable
import java.time.LocalDate

@Serializable
internal enum class AutoPracticeRepeat { DAILY, WEEKLY, MONTHLY }

/** Web AI와 동일하게 일요일은 0이며, 존재하지 않는 월 날짜는 건너뛴다. */
@Serializable
internal data class AutoPracticeSchedule(
    val repeat: AutoPracticeRepeat = AutoPracticeRepeat.DAILY,
    val weekdays: Set<Int> = emptySet(),
    val monthDays: Set<Int> = emptySet(),
    val includeLastDay: Boolean = false,
) {
    /** 선택한 반복 방식에 필요한 달력 값만 허용한다. */
    fun isValid(): Boolean = when (repeat) {
        AutoPracticeRepeat.DAILY -> weekdays.isEmpty() && monthDays.isEmpty() && !includeLastDay
        AutoPracticeRepeat.WEEKLY -> weekdays.isNotEmpty() && weekdays.all { it in 0..6 } &&
            monthDays.isEmpty() && !includeLastDay
        AutoPracticeRepeat.MONTHLY -> (monthDays.isNotEmpty() || includeLastDay) &&
            monthDays.all { it in 1..31 } && weekdays.isEmpty()
    }

    /** 말일과 해당 날짜가 겹쳐도 하나의 학습일로 판단한다. */
    fun includes(date: LocalDate): Boolean = when (repeat) {
        AutoPracticeRepeat.DAILY -> true
        AutoPracticeRepeat.WEEKLY -> date.dayOfWeek.value % 7 in weekdays
        AutoPracticeRepeat.MONTHLY -> date.dayOfMonth in monthDays ||
            includeLastDay && date.dayOfMonth == date.lengthOfMonth()
    }

    /** 현재 날짜는 아직 끝나지 않았으므로 이전에 종료된 학습 예정일만 반환한다. */
    fun completedBefore(date: LocalDate, from: LocalDate, limit: Int): List<LocalDate> =
        generateSequence(date.minusDays(1)) { it.minusDays(1) }
            .takeWhile { !it.isBefore(from) }
            .filter(::includes)
            .take(limit)
            .toList()
}
