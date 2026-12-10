package jp.co.translacat.languagelearning.features.autopractice.application

import jp.co.translacat.languagelearning.features.autopractice.domain.*
import jp.co.translacat.languagelearning.features.practice.domain.PracticeFailure
import jp.co.translacat.languagelearning.features.practice.domain.PracticePolicy
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettings
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingFailure
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** 기존 학습 경로가 가진 저장·실행·판정 규칙을 유지하는 자동 생성 입구다. */
internal interface AutoPracticePublisher {
    /** 네이티브 세트를 준비하며 같은 작업은 항상 같은 저장 원본을 반환한다. */
    suspend fun enqueue(owner: Long, job: AutoPracticeJob, checkLease: suspend () -> Unit): AutoPracticeResource

    /** 화면 조회는 저장된 준비 상태만 읽는다. */
    suspend fun state(owner: Long, job: AutoPracticeJob): String

    /** 준비와 학습 시작이 분리된 영역만 공개된 회차에서 네이티브 세션을 시작한다. */
    suspend fun start(owner: Long, job: AutoPracticeJob): Long =
        throw UnsupportedOperationException("No prepared session start for this area.")
}

internal data class AutoPracticeResource(
    val id: String, val usedExistingSet: Boolean = false, val ready: Boolean = false,
)

/** 설정 저장과 스케줄러는 같은 활성 플랜 및 관리자 한도를 사용한다. */
internal class AutoPracticeService(
    private val store: AutoPracticeStore,
    private val settings: SettingsServiceOperations,
    private val publishers: Map<AutoPracticeArea, AutoPracticePublisher>,
    private val keywordsReady: suspend (Long, LocalDate) -> Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val logger = LoggerFactory.getLogger(AutoPracticeService::class.java)

    /** 현재 언어의 자동 연습 플랜과 공개 회차, 재준비 가능 여부를 반환한다. 조회 과정에서 배정일을 갱신하지 않는다. */
    suspend fun workspace(owner: Long): AutoPracticeWorkspace {
        val user = settings.userSnapshot(owner).result.settings
        val admin = settings.adminPolicy()
        val listeningCap = listeningCap()
        val speakingCap = if (admin.speakingEnabled) admin.dailySpeakingSessionLimit else 0
        val now = clock.instant()
        val zone = ZoneId.of(user.timezone)
        val today = now.atZone(zone).toLocalDate()
        // 언어·학습일·관리자 한도를 같은 조회 기준으로 모아 현재 사용 가능한 예약을 판단한다.
        val view = store.read {
            val limits = effectiveLimits(limits(), listeningCap)
            val activePlan = active(owner)?.plan?.takeIf {
                pair(it).matches(user.originLanguage, user.learningLanguage)
            }
            val retryPlan = activePlan?.takeIf {
                AutoPracticePolicy.withinLimits(it.areas, limits, admin.maxDailySentenceCount, speakingCap)
            }
            val assignments = if (user.configured) assignments(
                owner, checkNotNull(user.originLanguage), checkNotNull(user.learningLanguage),
                today.minusDays((admin.reviewAvailableDays - 1).coerceAtLeast(2).toLong()), today.plusDays(1),
            ).map { job ->
                job.copy(canRetryReservation = job.canRetryReservation && retryPlan != null &&
                    retryReservationAvailable(job, retryPlan, user, today, now))
            } else emptyList()
            val manual = activePlan?.let { manualOption(owner, it, today, now, zone) }
            AutoPracticeWorkspace(
                user.timezone, plans(owner), limits,
                admin.maxDailySentenceCount,
                publishers.keys.filterTo(mutableSetOf()) { !it.isPreparedSpeaking || admin.speakingEnabled },
                assignments, manual, speakingCap,
            )
        }

        // 외부 준비 상태를 함께 읽은 뒤에도 공개 시각에 도달하지 않은 회차에는 리소스와 재시도 경로를 숨긴다.
        val jobs = view.jobs.map { job ->
            val publisher = publishers[job.area]
            val state = if (job.resourceId == null || publisher == null) job.state else publisher.state(owner, job)
            val readAt = clock.instant()
            val date = LocalDate.parse(job.learningDate)
            val startOfDay = date.atStartOfDay(zone).toInstant()
            val visible = readAt >= startOfDay && AutoPracticePolicy.isVisible(job, readAt)
            if (visible) job.copy(state = state) else job.copy(
                state = if (state in playableStates || state == "EVALUATING") "LOCKED" else state, resourceId = null,
                availableAt = job.availableAt ?: startOfDay.takeIf { it > readAt }?.toString(),
                canRetryReservation = false,
            )
        }
        val manual = view.manual?.takeIf { keywordsReady(owner, today) }
        return view.copy(jobs = jobs, manual = manual)
    }

    /** 현재 학습일의 준비 실패 예약을 다시 대기로 돌린다. 이미 준비 중이거나 결과가 연결된 경우는 그대로 둔다. */
    suspend fun retryReservation(owner: Long, id: Long) {
        val user = settings.userSnapshot(owner).result.settings
        val admin = settings.adminPolicy()
        val listeningCap = listeningCap()
        val speakingCap = if (admin.speakingEnabled) admin.dailySpeakingSessionLimit else 0
        val now = clock.instant()
        val today = now.atZone(ZoneId.of(user.timezone)).toLocalDate()


        // 예약을 다시 만들기 전에 현재 활성 플랜·언어를 확인해 맥락이 바뀐 회차가 열리지 않게 한다.
        store.writeOwner(owner, utc(now)) {
            val current = active(owner)?.plan ?: invalid("활성 플랜의 회차를 다시 준비할 수 있습니다.")
            val job = job(owner, id)?.takeIf {
                retryReservationAvailable(it, current, user, today, now)
            } ?: invalid("다시 준비할 회차를 찾을 수 없습니다.")
            if (job.resourceId != null || (job.state in setOf("PENDING", "CLAIMED") &&
                    job.reason == MANUAL_PREPARATION_RETRY)
            ) return@writeOwner
            if (!job.canRetryReservation || !AutoPracticePolicy.withinLimits(
                    current.areas, effectiveLimits(limits(), listeningCap), admin.maxDailySentenceCount, speakingCap,
                ) || !retryUnlinkedJob(owner, id, utc(now))
            ) invalid("현재 상태에서는 이 회차를 다시 준비할 수 없습니다.")
        }
    }

    /** 이전 언어, 변경된 플랜, 공개 전·지난 학습일에 대한 새 생성을 막는다. */
    private fun retryReservationAvailable(
        job: AutoPracticeJob, plan: AutoPracticePlan, user: UserSettings, today: LocalDate, now: Instant,
    ): Boolean =
        job.planId == plan.id && job.planRevision == plan.revision && job.learningDate == today.toString() &&
            job.area in publishers && user.configured && pair(plan).matches(user.originLanguage, user.learningLanguage) &&
            ConfiguredLanguagePair(job.originLanguage, job.learningLanguage).matches(user.originLanguage, user.learningLanguage) &&
            AutoPracticePolicy.isVisible(job, now) && !changesLanguages(user, today)

    /** 현재 계정·언어에 속한 유효 공개 말하기 회차를 시작하고 세션 ID를 반환한다. 공개일과 복습 기간 밖의 회차는 거절한다. */
    suspend fun startPreparedSpeaking(owner: Long, id: Long): Long {
        val user = settings.userSnapshot(owner).result.settings
        val now = clock.instant()
        val today = now.atZone(ZoneId.of(user.timezone)).toLocalDate()
        val reviewDays = settings.adminPolicy().reviewAvailableDays.coerceAtLeast(3)
        val prepared = store.read { job(owner, id) }?.takeIf {
            val date = LocalDate.parse(it.learningDate)
            it.area.isPreparedSpeaking && it.resourceId != null && it.state in playableStates &&
                ConfiguredLanguagePair(it.originLanguage, it.learningLanguage).matches(user.originLanguage, user.learningLanguage) &&
                date in today.minusDays((reviewDays - 1).toLong())..today && AutoPracticePolicy.isVisible(it, now)
        } ?: invalid("공개된 말하기 문제를 찾을 수 없습니다.")

        // 예약의 소유권·공개 범위를 확인한 뒤 해당 영역이 실제 시작을 제공하는지 대조한다.
        val publisher = publishers[prepared.area] ?: invalid("현재 말하기 문제를 열 수 없습니다.")
        return try {
            publisher.start(owner, prepared)
        } catch (failure: SpeakingFailure) {
            throw LearningBusinessException(failure.code, "말하기 연습을 시작할 수 없습니다.")
        }
    }

    /** 현재 언어에 맞는 당일 수동 연습을 예약하고 갱신된 화면 상태를 반환한다. 자동 준비와 같은 사용자·일자 잠금을 쓴다. */
    suspend fun prepareManually(owner: Long): AutoPracticeWorkspace {
        val user = settings.userSnapshot(owner).result.settings
        val zone = ZoneId.of(user.timezone)
        val admin = settings.adminPolicy()
        val writingCap = admin.maxDailySentenceCount
        val speakingCap = if (admin.speakingEnabled) admin.dailySpeakingSessionLimit else 0
        val listeningCap = listeningCap()
        val now = clock.instant()
        val today = now.atZone(zone).toLocalDate()
        val utcNow = utc(now)

        // 언어와 키워드 요구를 만족한 뒤에만 플랜 및 오늘의 수동 예약 상태를 확인한다.
        if (!user.configured) invalid("기본 학습 설정을 먼저 저장해 주세요.")
        if (!keywordsReady(owner, today)) missingKeywords()
        store.writeOwner(owner, utcNow) {
            val current = active(owner)?.takeIf { pair(it.plan).matches(user.originLanguage, user.learningLanguage) }
                ?: invalid("현재 학습 언어의 활성 플랜이 필요합니다.")
            val plan = current.plan
            if (manualOption(owner, plan, today, now, zone) == null) return@writeOwner
            if (!AutoPracticePolicy.withinLimits(plan.areas, effectiveLimits(limits(), listeningCap), writingCap, speakingCap) ||
                plan.areas.keys.any { it !in publishers }
            ) invalid("활성 플랜의 문항 수와 유형을 확인해 주세요.")

            // 夜間に翌日の条件を満たす場合も、同じ手動要求として一度だけ予約する。
            val tomorrow = today.plusDays(1)
            val cutoff = rolloverAt(plan, today, zone)
            val first = localPlacement(owner, plan, zone)
            val activated = checkNotNull(current.activatedAt).toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate()
            val from = AutoPracticePolicy.activityLookback(today, activated, first, plan.schedule)
            val answered = answeredDates(owner, plan, from, zone, now)
            if (AutoPracticePolicy.shouldPause(today, activated, first, answered, plan.schedule)) {
                keepManualRounds(owner)
                writePlan(owner, paused(plan, "INACTIVITY"), null, null, true)
                return@writeOwner
            }
            val offerTomorrow = cutoff != null && now >= cutoff && !changesLanguages(user, tomorrow) &&
                eligible(owner, plan, tomorrow, first, activated, zone, now)

            // 수동 요청을 먼저 한 건으로 저장한 뒤 다음날 공개 조건에 맞으면 같은 예약을 이월한다.
            reserve(owner, plan, today, utcNow, manual = true, rolloverAt = cutoff?.takeIf { it > now || offerTomorrow }?.let(::utc))
            if (offerTomorrow) settleManual(owner, plan, today, utc(tomorrow.atStartOfDay(zone).toInstant()))
            defer(owner, plan.id, utcNow)
        }
        return workspace(owner)
    }

    /** 현재 언어의 플랜을 생성하거나 수정한다. 일치하는 revision을 요구하고 활성 플랜 교체와 준비 상태는 사용자 잠금에서 다룬다. */
    suspend fun save(owner: Long, id: String?, input: AutoPracticePlanInput): AutoPracticePlan {
        val snapshot = settings.userSnapshot(owner)
        val user = snapshot.result.settings
        val origin = user.originLanguage ?: invalid("모국어를 먼저 설정해 주세요.")
        val learning = user.learningLanguage ?: invalid("학습 언어를 먼저 설정해 주세요.")
        val admin = settings.adminPolicy()
        val cap = admin.maxDailySentenceCount
        val speakingCap = if (admin.speakingEnabled) admin.dailySpeakingSessionLimit else 0
        val listeningCap = listeningCap()
        val now = utc(clock.instant())
        val prepared = keywordsReady(owner, snapshot.learningDate)
        return store.writeOwner(owner, now) {
            AutoPracticePolicy.validatePlan(input, effectiveLimits(limits(), listeningCap), cap, speakingCap)
            if (input.areas.any { (area, quantity) -> quantity.total > 0 && area !in publishers }) {
                invalid("이 환경에서 자동 생성할 수 없는 유형이 포함되어 있습니다.")
            }

            // 수정 ID와 저장된 revision을 확인해 다른 화면에서 갱신된 플랜에 오래된 입력을 덮지 못하게 한다.
            val previous = id?.let { plan(owner, it) ?: invalid("학습 플랜을 찾을 수 없습니다.") }
            if (previous != null && input.revision != previous.plan.revision) {
                invalid("학습 플랜이 변경되었습니다. 새로고침 후 다시 시도해 주세요.")
            }
            if (previous != null && !pair(previous.plan).matches(origin, learning)) {
                invalid("현재 학습 언어쌍의 학습 플랜만 수정할 수 있습니다.")
            }
            // 키워드가 없더라도 현재 계획을 끄는 조작은 허용한다.
            val disabling = previous?.plan?.let {
                it.enabled && !input.enabled && input.name.trim() == it.name &&
                    input.studyTime == it.studyTime && input.areas == it.areas && input.schedule == it.schedule
            } == true
            if (!prepared && !disabling) missingKeywords()
            val value = AutoPracticePlan(
                id ?: UUID.randomUUID().toString(), (previous?.plan?.revision ?: 0L) + 1L, input.name.trim(),
                input.studyTime, input.areas.filterValues { it.total > 0 }, origin, learning, input.enabled,
                schedule = input.schedule,
            )

            // 새 활성 플랜을 쓰기 전에 현재 활성 슬롯을 비우고 기존 준비 분량은 그대로 둔다.
            if (value.enabled || previous?.plan?.enabled == true) keepManualRounds(owner)
            if (value.enabled) {
                active(owner)?.takeUnless { it.plan.id == value.id }?.let { current ->
                    writePlan(owner, paused(current.plan, "REPLACED"), null, null, update = true)
                }
            }
            val activatedAt = if (value.enabled) {
                previous?.takeIf { it.plan.schedule == value.schedule }?.activatedAt ?: now
            } else null
            writePlan(owner, value, activatedAt, now.takeIf { value.enabled }, update = previous != null)
            value
        }
    }

    /** 플랜이 삭제돼도 저장된 학습 원본과 일일 배정 식별자가 남는다. */
    suspend fun delete(owner: Long, id: String) {
        store.writeOwner(owner, utc(clock.instant())) {
            if (active(owner)?.plan?.id == id) keepManualRounds(owner)
            if (!removePlan(owner, id)) invalid("학습 플랜을 찾을 수 없습니다.")
        }
    }

    suspend fun limits(): Map<AutoPracticeArea, Int> = store.read { limits() }

    /** 권한을 확인한 관리 요청에서 열두 유형의 값을 한 트랜잭션으로 저장한다. */
    suspend fun updateLimits(values: Map<AutoPracticeArea, Int>): Map<AutoPracticeArea, Int> {
        AutoPracticePolicy.validateLimits(values)
        return store.write { saveLimits(values); limits() }
    }

    /** due 플랜을 예약하고 대기 작업을 실행한다. 개별 실패는 호출자의 처리기에 알리며 코루틴 취소는 그대로 전달한다. */
    suspend fun tick(
        launchSpeaking: ((Long, suspend () -> Unit) -> Unit)? = null,
        onFailure: (Exception) -> Unit,
    ) {
        val now = clock.instant()
        val utcNow = utc(now)
        val duePlans = store.read { due(utcNow) }
        val admin = settings.adminPolicy()
        val writingCap = admin.maxDailySentenceCount
        val speakingCap = if (admin.speakingEnabled) admin.dailySpeakingSessionLimit else 0
        val listeningCap = listeningCap()
        for (plan in duePlans) {
            try {
                schedule(plan, now, writingCap, listeningCap, speakingCap)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // 기록은 남기되 실패한 앞 플랜이 due 목록을 계속 차지하지 않도록 다음 확인을 늦춘다.
                onFailure(failure)
                store.write { defer(plan.userId, plan.plan.id, utcNow.plusMinutes(5)) }
            }
        }

        // due 플랜의 예약이 끝난 뒤 대기 목록을 읽어 이번 호출에서 확보된 예약도 작업으로 넘긴다.
        for (job in store.read { pending(utcNow) }) {
            val execute: suspend () -> Unit = {
                try {
                    dispatch(job, writingCap, listeningCap, speakingCap)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    onFailure(failure)
                }
            }
            if (job.job.area.isPreparedSpeaking && launchSpeaking != null) launchSpeaking(job.job.id, execute)
            else execute()
        }
    }

    /** 선택한 플랜과 revision이 현재도 유효하면 사용자 달력 기준으로 자동 회차를 예약한다. 이월·휴식·활동과 다음 확인 시각을 함께 반영한다. */
    private suspend fun schedule(
        selected: AutoPracticeSavedPlan, now: Instant, writingCap: Int, listeningCap: Int, speakingCap: Int,
    ) {
        val owner = selected.userId
        val user = settings.userSnapshot(owner).result.settings
        val zone = ZoneId.of(user.timezone)
        val today = now.atZone(zone).toLocalDate()
        val utcNow = utc(now)
        // 공통 설정의 현재 유효 키워드는 별도 owner 트랜잭션으로 확인한다.
        val prepared = user.configured && keywordsReady(owner, today)
        store.writeOwner(owner, utcNow) {
            val current = active(owner)?.takeIf {
                it.plan.id == selected.plan.id && it.plan.revision == selected.plan.revision
            } ?: return@writeOwner
            // 조회한 예약과 같은 플랜을 확인한 다음 현재 언어를 대조한다. 변경 시 기존 회차를 보존하고 자동 플랜을 정지한다.
            val plan = current.plan
            if (!pair(plan).matches(user.originLanguage, user.learningLanguage)) {
                keepManualRounds(owner)
                writePlan(owner, paused(plan, "LANGUAGE_CHANGED"), null, null, true)
                return@writeOwner
            }

            val first = localPlacement(owner, plan, zone)
            val activated = checkNotNull(current.activatedAt).atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDate()
            val from = AutoPracticePolicy.activityLookback(today, activated, first, plan.schedule)
            val answered = answeredDates(owner, plan, from, zone, now)

            // 이월분은 원본에 둔다. 매주·매월 계획의 휴식일은 미응시 회차로 세지 않는다.
            if (AutoPracticePolicy.shouldPause(today, activated, first, answered, plan.schedule)) {
                keepManualRounds(owner)
                writePlan(owner, paused(plan, "INACTIVITY"), null, null, true)
                return@writeOwner
            }
            val time = LocalTime.parse(plan.studyTime)
            val allowed = prepared &&
                AutoPracticePolicy.withinLimits(plan.areas, effectiveLimits(limits(), listeningCap), writingCap, speakingCap)
            keepManualRounds(owner, today.minusDays(1))

            // Due の自動予約より先に手動回を移す。再起動直後は昨日分の判定も回収する。
            listOf(today.minusDays(1), today).forEach { date ->
                val round = manualRound(owner, plan, date)
                val cutoff = round.firstNotNullOfOrNull { it.rolloverAt }?.let(Instant::parse)
                if (cutoff != null && now >= cutoff) {
                    val target = date.plusDays(1)
                    val move = allowed && !changesLanguages(user, target) &&
                        round.all { it.planId == plan.id && it.planRevision == plan.revision } &&
                        round.any { it.state !in setOf("FAILED", "BLOCKED") } &&
                        dailyRound(owner, plan, target).isEmpty() &&
                        eligible(owner, plan, target, first, activated, zone, cutoff)
                    settleManual(owner, plan, date, target.atStartOfDay(zone).toInstant().takeIf { move }?.let(::utc))
                }
            }
            if (allowed) {
                AutoPracticePolicy.dueDates(now, zone, time, first, answered, plan.schedule, activated)
                    .filter { !changesLanguages(user, it) }
                    .forEach { date ->
                        if (manualRound(owner, plan, date).isEmpty() &&
                            dailyRound(owner, plan, date).none { it.requestedDate != null }
                        ) reserve(owner, plan, date, utcNow, availableAt = utc(date.atStartOfDay(zone).toInstant()))
                    }
            }

            // 이월과 신규 예약을 마친 뒤 공개 창과 자정을 기준으로 다음 확인 시간을 정한다.
            val midnight = today.plusDays(1).atStartOfDay(zone).toInstant()
            val todayWindow = AutoPracticePolicy.preparationStartsOn(today, time, zone)
            val tomorrowWindow = AutoPracticePolicy.preparationStartsOn(today.plusDays(1), time, zone)
            val watchLateSubmission = if (tomorrowWindow <= now) now.plusSeconds(60) else tomorrowWindow
            val next = if (prepared) listOfNotNull(
                midnight,
                todayWindow.takeIf { plan.schedule.includes(today) },
                watchLateSubmission.takeIf { plan.schedule.includes(today.plusDays(1)) },
            ).filter { it > now }.min()
            else minOf(midnight, now.plusSeconds(60))
            defer(owner, plan.id, utc(next))
        }
    }

    /** 대기 작업의 플랜·공개일·관리 한도를 다시 확인해 확보한다. 외부 준비는 잠금 밖에서 실행하며 임대가 일치하는 결과만 저장한다. */
    private suspend fun dispatch(queued: AutoPracticeQueuedJob, writingCap: Int, listeningCap: Int, speakingCap: Int) {
        val owner = queued.userId
        val now = utc(clock.instant())
        val user = settings.userSnapshot(owner).result.settings
        val localDate = now.toInstant(ZoneOffset.UTC).atZone(ZoneId.of(user.timezone)).toLocalDate()
        val prepared = user.configured && keywordsReady(owner, localDate)
        val lease = UUID.randomUUID().toString()
        val job = store.writeOwner(owner, now) {
            val selected = active(owner)?.plan
            val fresh = this.job(owner, queued.job.id) ?: return@writeOwner null
            val date = LocalDate.parse(fresh.learningDate)
            val manualRetry = queued.attempts == AUTOMATIC_PREPARATION_ATTEMPTS &&
                fresh.state == "PENDING" && fresh.reason == MANUAL_PREPARATION_RETRY
            val reason = when {
                selected == null || selected.id != fresh.planId || selected.revision != fresh.planRevision -> "PLAN_CHANGED"
                !pair(selected).matches(user.originLanguage, user.learningLanguage) -> "LANGUAGE_CHANGED"
                changesLanguages(user, date) -> "LANGUAGE_CHANGED"
                date.isBefore(localDate) -> "DAY_EXPIRED"
                queued.attempts >= AUTOMATIC_PREPARATION_ATTEMPTS && !manualRetry -> "RETRY_LIMIT"
                !AutoPracticePolicy.withinLimits(selected.areas, effectiveLimits(limits(), listeningCap), writingCap, speakingCap) ->
                    "LIMIT_CHANGED"
                fresh.area !in publishers -> "AREA_UNAVAILABLE"
                else -> null
            }
            if (reason == null && !prepared) {
                waitForKeywords(queued, now)
                return@writeOwner null
            }
            // 준비할 작업뿐 아니라 막힌 작업의 최종 상태도 임대 확보 뒤에만 기록한다.
            if (!claim(queued, now, lease)) return@writeOwner null
            if (reason == null) fresh else {
                finish(queued, lease, "BLOCKED", now, null, reason)
                null
            }
        } ?: return

        try {
            // 一度開始したネイティブ生成は同じ日付と ID で再試行し、公開日だけ予約側で変更する。
            val source = job.copy(learningDate = job.requestedDate ?: job.learningDate)
            val resource = publishers.getValue(job.area).enqueue(owner, source) {
                // 말하기는 예약 하나에 여러 음성을 순차 준비하므로 다음 모델 호출 전에 lease를 연장한다.
                val owned = store.write { renew(queued, utc(clock.instant()), lease) }
                check(owned) { "Automatic practice lease expired." }
            }

            // 외부 준비가 끝난 뒤 현재 회차의 이월 조건을 다시 보고 같은 예약의 최종 상태를 확정한다.
            store.writeOwner(owner, utc(clock.instant())) {
                val readyBeforeCutoff = resource.ready && this.job(owner, job.id)?.rolloverAt
                    ?.let { clock.instant() < Instant.parse(it) } == true
                if ((resource.usedExistingSet || readyBeforeCutoff) && job.requestedDate != null) {
                    this.job(owner, job.id)?.takeIf { it.rolloverAt != null }?.let {
                        active(owner)?.plan?.takeIf { plan -> plan.id == job.planId }?.let { plan ->
                            settleManual(owner, plan, LocalDate.parse(job.requestedDate))
                        }
                    }
                }
                finish(queued, lease, if (resource.ready) "READY" else "QUEUED", now, resource.id, null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val code = when (failure) {
                is PracticeFailure -> failure.code
                is LearningBusinessException -> failure.code
                else -> "PREPARATION_FAILED"
            }

            // 정해진 난이도 제한은 같은 입력으로 풀리지 않는다. 정책 코드와 단계만 남긴다.
            val state = when {
                code == PracticePolicy.B5_STRUCTURE_DEFERRED -> "BLOCKED"
                queued.attempts + 1 >= AUTOMATIC_PREPARATION_ATTEMPTS -> "FAILED"
                else -> "PENDING"
            }
            val failedAt = utc(clock.instant())
            val next = if (state == "PENDING") failedAt.plusMinutes(2) else failedAt
            logger.warn(
                "Automatic practice preparation rejected. area={} state={} code={} type={}",
                job.area, state, code, failure.javaClass.simpleName,
            )
            store.write { finish(queued, lease, state, next, null, code) }
        }
    }

    /** 画面表示と POST が同じ条件で手動出題の入口を開く。 */
    private fun AutoPracticeTransaction.manualOption(
        owner: Long, plan: AutoPracticePlan, today: LocalDate, now: Instant, zone: ZoneId,
    ): AutoPracticeManualOption? {
        if (dailyRound(owner, plan, today).isNotEmpty() || manualRound(owner, plan, today).isNotEmpty() ||
            placement(owner, plan.originLanguage, plan.learningLanguage) == null
        ) return null
        val cutoff = rolloverAt(plan, today, zone)
        if (cutoff != null && now >= cutoff && dailyRound(owner, plan, today.plusDays(1)).isNotEmpty()) return null
        return AutoPracticeManualOption(today.toString(), cutoff?.takeIf { it > now }?.toString())
    }

    /** 翌日が計画の学習日である場合だけ、その回の準備開始時刻を通知する。 */
    private fun rolloverAt(plan: AutoPracticePlan, today: LocalDate, zone: ZoneId): Instant? =
        if (plan.schedule.includes(today.plusDays(1))) {
            AutoPracticePolicy.rolloverAt(today, LocalTime.parse(plan.studyTime), zone)
        } else null

    /** 日付衝突は現在の計画 ID に関係なく同じ言語対の回を優先する。 */
    private fun AutoPracticeTransaction.dailyRound(owner: Long, plan: AutoPracticePlan, date: LocalDate) =
        assignments(owner, plan.originLanguage, plan.learningLanguage, date, date)

    /** カットオフ後に届いた回答が、すでに作った当日回を遡って動かさないようにする。 */
    private fun AutoPracticeTransaction.eligible(
        owner: Long, plan: AutoPracticePlan, date: LocalDate, first: LocalDate?, activated: LocalDate,
        zone: ZoneId, latest: Instant,
    ): Boolean {
        if (first == null || !AutoPracticePolicy.isScheduledDate(date, first, activated, plan.schedule)) return false
        val preceding = AutoPracticePolicy.activityStart(date, first, activated, plan.schedule) ?: return true
        return submissions(
            owner, plan.originLanguage, plan.learningLanguage,
            utc(preceding.atStartOfDay(zone).toInstant()), utc(latest.plusNanos(1_000)),
        ).isNotEmpty()
    }

    /** レベル確定の暦日は学習者の時間帯で比較する。 */
    private fun AutoPracticeTransaction.localPlacement(owner: Long, plan: AutoPracticePlan, zone: ZoneId): LocalDate? =
        placement(owner, plan.originLanguage, plan.learningLanguage)
            ?.toInstant(ZoneOffset.UTC)?.atZone(zone)?.toLocalDate()

    /** 確定した回答時刻から、計画に必要な期間の活動を学習者の暦日で集計する。 */
    private fun AutoPracticeTransaction.answeredDates(
        owner: Long, plan: AutoPracticePlan, from: LocalDate, zone: ZoneId, now: Instant,
    ): Set<LocalDate> = submissions(
        owner, plan.originLanguage, plan.learningLanguage,
        utc(from.atStartOfDay(zone).toInstant()), utc(now.plusNanos(1_000)),
    ).mapTo(mutableSetOf()) { it.toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate() }

    // Listening 세트의 기존 운영 상한도 함께 확인한다. 준비하지 않는 환경에는 조회가 필요 없다.
    private suspend fun listeningCap(): Int {
        if (publishers.keys.none { it.name.startsWith("LISTENING_") }) return 0
        val policy = settings.listeningPolicy()
        return if (policy.enabled) minOf(policy.maxItemCount, policy.hardItemLimit) else 0
    }

    private fun effectiveLimits(configured: Map<AutoPracticeArea, Int>, listeningCap: Int) =
        configured.mapValues { (area, maximum) ->
            if (area.name.startsWith("LISTENING_")) minOf(maximum, listeningCap) else maximum
        }

    // 아직 승격되지 않은 다른 언어쌍에 이전 설정으로 미래 분량을 만들지 않는다.
    private fun changesLanguages(user: UserSettings, date: LocalDate): Boolean =
        user.pendingEffectiveDate?.let { date >= it } == true &&
            (user.pendingOriginLanguage?.let { it != user.originLanguage } == true ||
                user.pendingLearningLanguage?.let { it != user.learningLanguage } == true)

    private fun utc(now: Instant) = LocalDateTime.ofInstant(now, ZoneOffset.UTC)
    private fun pair(plan: AutoPracticePlan) = ConfiguredLanguagePair(plan.originLanguage, plan.learningLanguage)
    private fun paused(plan: AutoPracticePlan, reason: String) =
        plan.copy(enabled = false, revision = plan.revision + 1, pauseReason = reason)

    private fun invalid(message: String): Nothing =
        throw LearningBusinessException("LANGUAGE_LEARNING_SETTING_INVALID", message)

    /** Web AI와 마찬가지로 실제 출제에 쓸 키워드가 준비되어야 한다. */
    private fun missingKeywords(): Nothing = throw LearningBusinessException(
        "AUTO_PRACTICE_KEYWORDS_REQUIRED", "현재 학습에 사용할 키워드를 한 개 이상 먼저 설정해 주세요.",
    )

    private companion object {
        val playableStates = setOf("READY", "PARTIAL", "COMPLETED")
    }
}
