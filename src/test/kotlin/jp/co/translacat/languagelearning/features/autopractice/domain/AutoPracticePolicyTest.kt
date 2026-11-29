package jp.co.translacat.languagelearning.features.autopractice.domain

import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.*

/** 자정에 걸친 배정일과 미학습 기간, 관리자 상한을 실제 달력으로 검증한다. */
class AutoPracticePolicyTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private val monday = LocalDate.of(2026, 11, 30)

    @Test
    fun midnightUsesTheNextLearningDayOnlyAfterEligibilityIsKnown() {
        val miss = monday.atTime(21, 0).atZone(zone).toInstant()
        val firstPlacement = monday.minusDays(4)
        assertTrue(AutoPracticePolicy.dueDates(miss, zone, LocalTime.MIDNIGHT, firstPlacement, emptySet()).isEmpty())
        assertEquals(listOf(monday.plusDays(1)), AutoPracticePolicy.dueDates(
            miss.plusSeconds(10), zone, LocalTime.MIDNIGHT, firstPlacement, setOf(monday),
        ))
    }

    @Test
    fun firstDayIsReservedOnceEvenWithoutPriorAnswers() {
        val firstWindow = monday.atTime(21, 0).atZone(zone).toInstant()
        assertEquals(listOf(monday.plusDays(1)), AutoPracticePolicy.dueDates(
            firstWindow, zone, LocalTime.MIDNIGHT, monday, emptySet(),
        ))
        assertFalse(AutoPracticePolicy.shouldPause(monday.plusDays(1), monday, monday, emptySet()))
    }

    @Test
    fun skipsNewWorkAfterOneMissAndPausesAfterTwoCompletedDays() {
        val wednesday = monday.plusDays(2)
        val thursday = monday.plusDays(3)
        val firstPlacement = monday.minusDays(10)
        val answers = setOf(monday)
        assertFalse(AutoPracticePolicy.shouldPause(wednesday, monday, firstPlacement, answers))
        assertTrue(AutoPracticePolicy.dueDates(
            wednesday.atTime(18, 0).atZone(zone).toInstant(), zone, LocalTime.of(18, 0), firstPlacement, answers,
        ).isEmpty())
        assertTrue(AutoPracticePolicy.shouldPause(thursday, monday, firstPlacement, answers))
        assertFalse(AutoPracticePolicy.shouldPause(thursday, monday, firstPlacement, answers + wednesday))
    }

    @Test
    fun writingAggregateAndSubtypeLimitsBothApply() {
        val translation = AutoPracticeArea.WRITING_TRANSLATION
        val guided = AutoPracticeArea.WRITING_GUIDED
        val limits = AutoPracticeArea.entries.associateWith { 5 }
        val input = AutoPracticePlanInput(
            "Practice", "00:00", mapOf(translation to AutoPracticeQuantity(1, 2, 2),
                guided to AutoPracticeQuantity(standard = 3)),
        )
        AutoPracticePolicy.validatePlan(input, limits, 8)
        assertFailsWith<LearningBusinessException> { AutoPracticePolicy.validatePlan(input, limits, 7) }
        assertFailsWith<LearningBusinessException> {
            AutoPracticePolicy.validatePlan(input, limits + (translation to 4), 8)
        }
    }

    @Test
    fun weeklyUsesTheSelectedDayAndDoesNotPauseOnDaysOff() {
        // 준비: 월요일에 첫 레벨을 정한 사용자는 한 주에 금요일만 학습한다.
        val friday = monday.plusDays(4)
        val week = AutoPracticeSchedule(AutoPracticeRepeat.WEEKLY, weekdays = setOf(5))
        val next = friday.plusWeeks(1)
        val time = LocalTime.MIDNIGHT

        // 검증: 목요일 21시부터 금요일 첫 회차를 준비하고 예정일을 두 번 놓쳐야 중지한다.
        val firstWindow = friday.minusDays(1).atTime(21, 0).atZone(zone).toInstant()
        assertEquals(listOf(friday), AutoPracticePolicy.dueDates(firstWindow, zone, time, monday, emptySet(), week, monday))
        assertFalse(AutoPracticePolicy.shouldPause(next, monday, monday, emptySet(), week))
        assertTrue(AutoPracticePolicy.shouldPause(next.plusDays(1), monday, monday, emptySet(), week))

        // 직전 예정일부터의 실제 풀이로 다음 회차가 열린다.
        val secondWindow = next.minusDays(1).atTime(21, 0).atZone(zone).toInstant()
        assertTrue(AutoPracticePolicy.dueDates(secondWindow, zone, time, monday, emptySet(), week, monday).isEmpty())
        assertEquals(listOf(next), AutoPracticePolicy.dueDates(
            secondWindow, zone, time, monday, setOf(friday.plusDays(2)), week, monday,
        ))
    }

    @Test
    fun monthlySkipsMissingDatesAndCountsMonthEndOnlyOnce() {
        val lastDay = AutoPracticeSchedule(AutoPracticeRepeat.MONTHLY, monthDays = setOf(31), includeLastDay = true)
        val explicitDay = lastDay.copy(includeLastDay = false)
        assertFalse(explicitDay.includes(LocalDate.of(2027, 2, 28)))
        assertTrue(lastDay.includes(LocalDate.of(2028, 2, 29)))
        assertEquals(
            listOf(LocalDate.of(2027, 3, 31), LocalDate.of(2027, 2, 28)),
            lastDay.completedBefore(LocalDate.of(2027, 4, 1), LocalDate.of(2027, 2, 1), 2),
        )
        assertFalse(lastDay.copy(monthDays = setOf(32)).isValid())
        assertFalse(AutoPracticeSchedule(AutoPracticeRepeat.WEEKLY).isValid())
    }
}
