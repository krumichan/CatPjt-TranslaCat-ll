package jp.co.translacat.languagelearning.features.autopractice.domain

import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

internal const val AUTOMATIC_PREPARATION_ATTEMPTS = 3
internal const val MANUAL_PREPARATION_RETRY = "MANUAL_RETRY_REQUESTED"

/** 서비스 모델과 무관한 학습일·예약·수량 판정을 공유한다. */
internal object AutoPracticePolicy {
    val preparationLead: Duration = Duration.ofHours(3)
    const val maxAreaLimit = 100
    const val defaultAreaLimit = 5
    private val timePattern = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

    /** 0은 해당 유형 자동 생성 금지이며 모든 유형의 관리자 설정이 필요하다. */
    fun validateLimits(limits: Map<AutoPracticeArea, Int>) {
        if (limits.keys != AutoPracticeArea.entries.toSet() ||
            limits.any { (area, value) -> value !in 0..maximumSupported(area) }
        ) {
            invalid("세부 유형별 일일 최대 문항 수를 모두 확인해 주세요.")
        }
    }

    /** 기존 Reading 생성 엔진의 두 지문·다섯 문항 계약을 보존한다. */
    fun maximumSupported(area: AutoPracticeArea): Int =
        if (area.name.startsWith("READING_")) 5 else maxAreaLimit

    /** 플랜 이름·시각·반복과 난이도별 수량을 검사한다. 적어도 한 영역을 선택해야 하고 유형별 및 쓰기·말하기 총량을 넘으면 검증 오류다. */
    fun validatePlan(
        input: AutoPracticePlanInput, limits: Map<AutoPracticeArea, Int>, writingLimit: Int, speakingLimit: Int = Int.MAX_VALUE,
    ) {
        if (input.name.trim().length !in 1..100 || !timePattern.matches(input.studyTime)) {
            invalid("플랜 이름과 학습 예정 시각을 확인해 주세요.")
        }
        if (!input.schedule.isValid()) invalid("선택한 반복 방식의 요일과 날짜를 확인해 주세요.")

        // 달력과 입력 형식이 유효한 플랜만 생성 수량을 확인한다. 빈 배정을 활성 플랜으로 저장하지 않게 한다.
        if (input.areas.isEmpty() || input.areas.values.none { it.total > 0 }) {
            invalid("자동 생성할 유형과 문항 수를 선택해 주세요.")
        }

        // 총량이 상한 안에 있어도 음수 난이도로 다른 분량을 상쇄할 수 없도록 각각 검사한다.
        if (input.areas.values.any { it.easy < 0 || it.standard < 0 || it.hard < 0 } ||
            !withinLimits(input.areas, limits, writingLimit, speakingLimit)
        ) {
            invalid("관리자 일일 최대 문항 수를 초과했습니다.")
        }
    }

    /** 플랜별 한도는 세부 유형과 기존 라이팅 전체 한도를 동시에 적용한다. */
    fun withinLimits(
        areas: Map<AutoPracticeArea, AutoPracticeQuantity>,
        limits: Map<AutoPracticeArea, Int>,
        writingLimit: Int,
        speakingLimit: Int = Int.MAX_VALUE,
    ): Boolean = areas.all { (area, quantity) -> quantity.total in 0..limits.getValue(area).toLong() } &&
        areas.filterKeys { it.isWriting }.values.sumOf { it.total } <= writingLimit &&
        areas.filterKeys { it.isPreparedSpeaking }.values.sumOf { it.total } <= speakingLimit

    /** 자정을 넘는 준비도 예약 시각이 속한 현지 학습일의 회차다. */
    fun preparationStartsOn(learningDate: LocalDate, time: LocalTime, zone: ZoneId): Instant =
        learningDate.atTime(time).atZone(zone).toInstant().minus(preparationLead)

    /** 深夜の翌日準備と同じ日付に始める手動回だけを翌日へ繰り越せる。 */
    fun rolloverAt(today: LocalDate, time: LocalTime, zone: ZoneId): Instant? =
        preparationStartsOn(today.plusDays(1), time, zone).takeIf { it.atZone(zone).toLocalDate() == today }

    /** 生成を開始できることと、すでに生成された問題を公開できることを分ける。 */
    fun isVisible(job: AutoPracticeJob, now: Instant): Boolean =
        job.availableAt?.let { now >= Instant.parse(it) } != false &&
            job.rolloverAt?.let { now < Instant.parse(it) } != false

    /** 현지 기준 오늘과 내일의 준비 가능 날짜를 반환한다. 최초 레벨 결과, 반복 일정과 필요한 이전 풀이 기록이 있어야 해당 날짜를 선택한다. */
    fun dueDates(
        now: Instant,
        zone: ZoneId,
        time: LocalTime,
        placementDate: LocalDate?,
        answeredDates: Set<LocalDate>,
        schedule: AutoPracticeSchedule = AutoPracticeSchedule(),
        activatedDate: LocalDate = LocalDate.MIN,
    ): List<LocalDate> {
        val today = now.atZone(zone).toLocalDate()
        if (placementDate == null) return emptyList()

        // 과거 회차를 다시 만들지 않는다. 오늘·내일 두 후보에서 반복일과 준비 시각을 먼저 확인한 다음 풀이 이력 조건을 적용한다.
        return listOf(today, today.plusDays(1)).filter { date ->
            isScheduledDate(date, placementDate, activatedDate, schedule) &&
                !now.isBefore(preparationStartsOn(date, time, zone)) &&
                activityStart(date, placementDate, activatedDate, schedule)?.let { from ->
                    answeredDates.any { it >= from && it < date }
                } != false
        }
    }

    /** 첫 레벨 확정 이후에만 자동 배정하며 매주·매월은 해당 반복의 활성 기간을 적용한다. */
    fun isScheduledDate(
        date: LocalDate, placement: LocalDate, activated: LocalDate, schedule: AutoPracticeSchedule,
    ): Boolean = date.isAfter(placement) && schedule.includes(date) &&
        (schedule.repeat == AutoPracticeRepeat.DAILY || date >= activated)

    /** 첫 회차는 바로 준비하고 이후에는 직전 예정일 이후의 풀이로 다음 회차를 판단한다. */
    fun activityStart(
        date: LocalDate, placement: LocalDate, activated: LocalDate, schedule: AutoPracticeSchedule,
    ): LocalDate? = if (schedule.repeat == AutoPracticeRepeat.DAILY) {
        date.minusDays(1).takeIf { date != placement.plusDays(1) }
    } else {
        schedule.completedBefore(date, maxOf(activated, placement.plusDays(1)), 1).firstOrNull()
    }

    /** 장기 반복에서도 최근 두 예정일과 오늘의 풀이를 포함하도록 조회 시작일을 정한다. */
    fun activityLookback(
        today: LocalDate, activated: LocalDate, placement: LocalDate?, schedule: AutoPracticeSchedule,
    ): LocalDate {
        if (placement == null || schedule.repeat == AutoPracticeRepeat.DAILY) return today.minusDays(2)
        val from = maxOf(activated, placement.plusDays(1))
        return schedule.completedBefore(today, from, 2).lastOrNull() ?: from.coerceAtMost(today)
    }

    /** 첫 분량을 받을 기회를 보존하고, 두 학습일이 모두 종료된 뒤에만 자동으로 끈다. */
    fun shouldPause(
        today: LocalDate,
        activatedDate: LocalDate,
        placementDate: LocalDate?,
        answeredDates: Set<LocalDate>,
        schedule: AutoPracticeSchedule = AutoPracticeSchedule(),
    ): Boolean {
        if (placementDate == null) return false
        val observedFrom = maxOf(activatedDate, placementDate.plusDays(1))
        if (schedule.repeat != AutoPracticeRepeat.DAILY) {
            val completed = schedule.completedBefore(today, observedFrom, 2)
            return completed.size == 2 && answeredDates.none { it >= completed.last() && it < today }
        }
        return !today.minusDays(2).isBefore(observedFrom) &&
            today.minusDays(1) !in answeredDates && today.minusDays(2) !in answeredDates
    }

    private fun invalid(message: String): Nothing =
        throw LearningBusinessException("LANGUAGE_LEARNING_SETTING_INVALID", message)
}
