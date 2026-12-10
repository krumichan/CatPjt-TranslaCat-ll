package jp.co.translacat.languagelearning.features.settings.domain.policy

import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningTaskType.*
import jp.co.translacat.languagelearning.features.settings.domain.model.GoalPolicy
import jp.co.translacat.languagelearning.features.settings.domain.model.InitialSettingsPolicy
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettingsChange
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.*
import jp.co.translacat.languagelearning.support.SettingsFixtures as F

class UserSettingsPolicyTest {
    /** 첫 학습 설정에 언어와 목표를 함께 넣었을 때 정리된 활성값을 반환하고 예약을 만들지 않는지 확인한다. */
    @Test
    fun `최초 설정의 모든 필드는 즉시 반영된다`() {
        // 양쪽 언어와 목표를 입력하면서 공백과 소문자 재생 속도의 정규화도 확인할 수 있게 한다.
        val result = UserSettingsPolicy.change(
            F.user(),
            UserSettingsChange(
                originLanguage = " ko ", learningLanguage = " JA ", timezone = " Europe/Paris ", dailySentenceCount = 9,
                dailySpeakingGoalMinutes = 12, dailyListeningGoalCount = 8, speakingVoiceId = " cedar ",
                speakingPlaybackSpeed = " slow ", defaultListeningTaskTypes = listOf(REPEAT_AFTER_AUDIO, DICTATION),
            ),
            F.policy(), F.now,
        )

        // 활성값과 카테고리 순서를 검증해 최초 입력이 다음 학습일로 미뤄지지 않는지 확인한다.
        assertEquals("ko", result.originLanguage); assertEquals("JA", result.learningLanguage)
        assertEquals("Europe/Paris", result.timezone); assertEquals(9, result.dailySentenceCount)
        assertEquals(12, result.dailySpeakingGoalMinutes); assertEquals(8, result.dailyListeningGoalCount)
        assertEquals("cedar", result.speakingVoiceId); assertEquals("SLOW", result.speakingPlaybackSpeed)
        assertEquals("[\"DICTATION\",\"REPEAT_AFTER_AUDIO\"]", result.defaultListeningTaskTypesJson)
        assertNull(result.pendingEffectiveDate); assertTrue(result.configured)
    }

    /** 초기 요청이 양쪽 언어 중 하나라도 빠뜨리면 미설정 상태 오류로 거부되는지 확인한다. */
    @Test
    fun `첫 설정은 두 언어가 모두 필요하다`() {
        // 두 값 모두 누락한 경우와 각각 하나만 제공한 경우는 같은 호출 오류를 사용해야 한다.
        for (request in listOf(
            UserSettingsChange(), UserSettingsChange(originLanguage = "ko"),
            UserSettingsChange(learningLanguage = "ja"),
        )) {
            assertEquals(
                UserSettingsPolicy.NOT_CONFIGURED,
                assertFailsWith<LearningBusinessException> {
                    UserSettingsPolicy.change(F.user(), request, F.policy(), F.now)
                }.code,
            )
        }
    }

    /** 기존 사용자의 한 PATCH에서 언어·목표는 예약되고 음성·속도·과제는 즉시 적용되는지 검사한다. */
    @Test
    fun `기존 사용자 목표와 언어는 내일로 예약하고 음성 속도 Task는 즉시 반영한다`() {
        val current = F.configured()

        // 서로 다른 적용 시점의 필드를 한 번에 변경해야 어느 구역에 값이 기록되는지 구분할 수 있다.
        val next = UserSettingsPolicy.change(
            current,
            UserSettingsChange(
                originLanguage = "ja", learningLanguage = "en", timezone = "UTC", dailySentenceCount = 8,
                dailySpeakingGoalMinutes = 9, dailyListeningGoalCount = 10, speakingVoiceId = "cedar",
                speakingPlaybackSpeed = "slow", defaultListeningTaskTypes = listOf(SUMMARY),
            ),
            F.policy(), F.now,
        )

        // 활성 필드, 예약 필드와 즉시 변경 가능한 필드의 값과 적용일을 각각 확인한다.
        assertEquals("ko", next.originLanguage); assertEquals("ja", next.learningLanguage)
        assertEquals("Asia/Tokyo", next.timezone); assertEquals(5, next.dailySentenceCount)
        assertEquals(5, next.dailySpeakingGoalMinutes); assertEquals(5, next.dailyListeningGoalCount)
        assertEquals("ja", next.pendingOriginLanguage); assertEquals("en", next.pendingLearningLanguage)
        assertEquals("UTC", next.pendingTimezone); assertEquals(8, next.pendingDailySentenceCount)
        assertEquals(9, next.pendingDailySpeakingGoalMinutes); assertEquals(10, next.pendingDailyListeningGoalCount)
        assertEquals(LocalDate.of(2026, 9, 25), next.pendingEffectiveDate)
        assertEquals("cedar", next.speakingVoiceId); assertEquals("SLOW", next.speakingPlaybackSpeed)
        assertEquals("[\"SUMMARY\"]", next.defaultListeningTaskTypesJson)
    }

    /** 예약이 적용일 전에는 유지되고 적용일 이후에는 활성화되며 재적용에 안전한지 확인한다. */
    @Test
    fun `미래 예약은 승격하지 않고 당일 및 지난 예약은 한 번만 승격한다`() {
        // 모든 종류의 예약 목표와 시간대를 변경해 일부만 승격하는 경우도 발견한다.
        val pending = F.configured().copy(
            pendingLearningLanguage = "en",
            pendingDailySentenceCount = 8,
            pendingDailySpeakingGoalMinutes = 9,
            pendingDailyListeningGoalCount = 7,
            pendingTimezone = "UTC",
            pendingEffectiveDate = LocalDate.of(2026, 9, 25),
        )

        // 기존 시간대의 자정 전후를 비교하고, 승격 뒤에는 예약을 비워야 한다.
        assertEquals(pending, UserSettingsPolicy.synchronize(pending, F.policy(), F.now))
        val midnight = LocalDateTime.parse("2026-09-24T15:00:00")
        val result = UserSettingsPolicy.synchronize(pending, F.policy(), midnight)
        assertEquals("en", result.learningLanguage); assertEquals(8, result.dailySentenceCount)
        assertEquals(9, result.dailySpeakingGoalMinutes); assertEquals(7, result.dailyListeningGoalCount)
        assertEquals("UTC", result.timezone)
        assertNull(result.pendingOriginLanguage); assertNull(result.pendingLearningLanguage); assertNull(
            result.pendingTimezone,
        )
        assertNull(result.pendingDailySentenceCount); assertNull(result.pendingDailySpeakingGoalMinutes)
        assertNull(result.pendingDailyListeningGoalCount); assertNull(result.pendingEffectiveDate)

        // 같은 시각에 재조회하거나 예약을 며칠 늦게 처음 읽어도 동일한 활성 상태로 수렴한다.
        assertEquals(result, UserSettingsPolicy.synchronize(result, F.policy(), midnight))
        assertEquals(result, UserSettingsPolicy.synchronize(pending, F.policy(), midnight.plusDays(2)))
    }

    /** 새로 예약한 시간대가 더 이른 날짜를 가리켜도 이전 시간대의 자정까지 승격을 보류하는지 확인한다. */
    @Test
    fun `예약 timezone으로 미리 자정을 계산하지 않는다`() {
        // 날짜 변경선 양쪽 시간대를 비교해 같은 순간에 현지 날짜가 달라지도록 한다.
        val pending = F.configured().copy(
            timezone = "America/Los_Angeles",
            pendingTimezone = "Pacific/Kiritimati",
            pendingDailySentenceCount = 8,
            pendingEffectiveDate = LocalDate.of(2026, 9, 25),
        )

        // 새 시간대만 적용일에 도달했을 때와 이전 시간대도 자정을 지난 뒤를 나눠 검사한다.
        val now = LocalDateTime.parse("2026-09-25T00:30:00")
        assertEquals(pending, UserSettingsPolicy.synchronize(pending, F.policy(), now))
        assertNull(UserSettingsPolicy.synchronize(pending, F.policy(), now.plusHours(7)).pendingEffectiveDate)
    }

    @Test
    fun `잘못된 저장 timezone은 날짜 계산에서만 Tokyo로 대체한다`() {
        val value = F.configured().copy(timezone = "bad-zone")
        assertEquals(
            LocalDate.of(2026, 9, 25),
            UserSettingsPolicy.today(value.timezone, LocalDateTime.parse("2026-09-24T15:00:00")),
        )
        assertEquals("bad-zone", UserSettingsPolicy.synchronize(value, F.policy(), F.now).timezone)
        assertEquals(UserSettingsPolicy.today(null, F.now), UserSettingsPolicy.today("", F.now))
    }

    @Test
    fun `UTC 자정이 아니라 활성 timezone 날짜에서 적용한다`() {
        val current = F.configured().copy(timezone = "America/Los_Angeles")
        val result = UserSettingsPolicy.change(
            current, UserSettingsChange(dailySentenceCount = 7), F.policy(), LocalDateTime.parse("2026-09-24T01:00:00"),
        )
        assertEquals(LocalDate.of(2026, 9, 24), result.pendingEffectiveDate)
    }

    /** 서로 다른 필드를 예약하는 연속 PATCH가 처음 예약의 값과 적용일을 지우지 않는지 확인한다. */
    @Test
    fun `여러 PATCH는 누락된 예약값을 유지한다`() {
        val first = UserSettingsPolicy.change(
            F.configured(), UserSettingsChange(learningLanguage = "en", dailySentenceCount = 8), F.policy(), F.now,
        )

        // 첫 PATCH의 결과를 상태로 넘기고 두 번째 요청에서 듣기 목표만 제공한다.
        val second = UserSettingsPolicy.change(
            first, UserSettingsChange(dailyListeningGoalCount = 9), F.policy(), F.now.plusMinutes(1),
        )

        // 먼저 예약한 언어와 쓰기 목표, 나중에 요청한 듣기 목표가 모두 남아야 한다.
        assertEquals("en", second.pendingLearningLanguage); assertEquals(8, second.pendingDailySentenceCount)
        assertEquals(9, second.pendingDailyListeningGoalCount)
        assertEquals(first.pendingEffectiveDate, second.pendingEffectiveDate)
    }

    @Test
    fun `음성만 변경하거나 빈 PATCH면 예약 날짜를 갱신하지 않는다`() {
        val current =
            F.configured().copy(pendingDailySentenceCount = 8, pendingEffectiveDate = LocalDate.of(2026, 10, 1))
        assertEquals(current, UserSettingsPolicy.change(current, UserSettingsChange(), F.policy(), F.now))
        val changed =
            UserSettingsPolicy.change(current, UserSettingsChange(speakingVoiceId = "Aoede"), F.policy(), F.now)
        assertEquals(current.pendingEffectiveDate, changed.pendingEffectiveDate)
        assertEquals("Aoede", changed.speakingVoiceId)
    }

    @Test
    fun `같은 목표를 명시해도 원본처럼 내일 예약한다`() {
        val result =
            UserSettingsPolicy.change(F.configured(), UserSettingsChange(dailySentenceCount = 5), F.policy(), F.now)
        assertEquals(5, result.pendingDailySentenceCount); assertNotNull(result.pendingEffectiveDate)
    }

    /** 부분 PATCH의 비교 대상은 요청·예약·활성 순으로 우선하며 언어 코드의 대소문자는 무시하는지 확인한다. */
    @Test
    fun `언어쌍은 요청 예약 활성 순서로 판단하고 대소문자를 무시한다`() {
        // 아직 예약이 없으면 현재 학습 언어와 같은 코드의 대소문자·공백 변형을 거부한다.
        for (value in listOf("ja", "JA", " ja ")) {
            assertFailsWith<LearningBusinessException> {
                UserSettingsPolicy.change(
                    F.configured(), UserSettingsChange(originLanguage = value), F.policy(), F.now,
                )
            }
        }

        // 학습 언어 예약이 생긴 뒤에는 활성 코드 ja 대신 예약된 en과 충돌하는지 검증한다.
        val pending =
            F.configured().copy(pendingLearningLanguage = "en", pendingEffectiveDate = LocalDate.of(2026, 9, 25))
        assertFailsWith<LearningBusinessException> {
            UserSettingsPolicy.change(
                pending, UserSettingsChange(originLanguage = "EN"), F.policy(), F.now,
            )
        }
        assertEquals(
            "ja",
            UserSettingsPolicy.change(
                pending, UserSettingsChange(originLanguage = "ja"), F.policy(), F.now,
            ).pendingOriginLanguage,
        )
    }

    @Test
    fun `부분 손상 언어 상태를 최초 설정으로 잘못 간주하지 않는다`() {
        val current = F.user().copy(originLanguage = "ko")
        val result = UserSettingsPolicy.change(current, UserSettingsChange(learningLanguage = "ja"), F.policy(), F.now)
        assertNull(result.learningLanguage); assertEquals(
            "ja", result.pendingLearningLanguage,
        ); assertFalse(result.configured)
    }

    /** 쓰기·말하기·듣기 목표의 활성값과 적용 전 예약이 각각 자신의 정책 범위로 보정되는지 확인한다. */
    @Test
    fun `활성값과 미래 예약값 세 종류를 정책 범위로 보정한다`() {
        // 미래 적용일을 두어 승격되지 않아도 예약 목표 자체가 보정되는지 확인할 수 있게 한다.
        val current = F.configured().copy(
            dailySentenceCount = 50,
            dailySpeakingGoalMinutes = 1,
            dailyListeningGoalCount = 40,
            pendingDailySentenceCount = 0,
            pendingDailySpeakingGoalMinutes = 100,
            pendingDailyListeningGoalCount = 0,
            pendingEffectiveDate = LocalDate.of(2027, 1, 1),
        )

        // 상한과 하한을 오가는 입력을 같은 조회에서 보정한 뒤 활성값과 예약값을 따로 비교한다.
        val next = UserSettingsPolicy.synchronize(current, F.policy(), F.now)
        assertEquals(20, next.dailySentenceCount); assertEquals(3, next.dailySpeakingGoalMinutes); assertEquals(
            20, next.dailyListeningGoalCount,
        )

        assertEquals(1, next.pendingDailySentenceCount); assertEquals(
            20, next.pendingDailySpeakingGoalMinutes,
        ); assertEquals(1, next.pendingDailyListeningGoalCount)
    }

    @Test
    fun `허용범위 안의 기존 사용자값을 관리자 기본값으로 초기화하지 않는다`() {
        val current =
            F.configured().copy(dailySentenceCount = 10, dailySpeakingGoalMinutes = 15, dailyListeningGoalCount = 8)
        val policy = InitialSettingsPolicy(GoalPolicy(3, 1, 20), GoalPolicy(3, 3, 20), GoalPolicy(2, 1, 20))
        assertEquals(current, UserSettingsPolicy.synchronize(current, policy, F.now))
    }

    /** 기존 설정의 PATCH 필드가 형식 또는 목표 범위를 벗어나면 동일한 설정 오류를 반환하는지 확인한다. */
    @Test
    fun `잘못된 언어 timezone voice speed와 목표는 거부한다`() {
        val cases = listOf(
            UserSettingsChange(originLanguage = "x"),
            UserSettingsChange(learningLanguage = "x".repeat(21)),
            UserSettingsChange(timezone = "Tokyo"),
            UserSettingsChange(timezone = ""),
            UserSettingsChange(speakingVoiceId = " "),
            UserSettingsChange(speakingVoiceId = "a".repeat(101)),
            UserSettingsChange(speakingVoiceId = "\u2003"),
            UserSettingsChange(speakingPlaybackSpeed = "FAST"),
            UserSettingsChange(dailySentenceCount = 0),
            UserSettingsChange(dailySentenceCount = 21),
            UserSettingsChange(dailySpeakingGoalMinutes = 2),
            UserSettingsChange(dailySpeakingGoalMinutes = 21),
            UserSettingsChange(dailyListeningGoalCount = 0),
            UserSettingsChange(dailyListeningGoalCount = 21),
        )

        // 입력마다 같은 유효 상태에서 시작해 이전 시도에 의존하지 않고 오류 코드를 확인한다.
        cases.forEach {
            assertEquals(
                UserSettingsPolicy.INVALID,
                assertFailsWith<LearningBusinessException> {
                    UserSettingsPolicy.change(F.configured(), it, F.policy(), F.now)
                }.code,
            )
        }

        // Java String.isBlank와 Kotlin isBlank의 NBSP 차이까지 원본 규칙에 맞춘다.
        val nbsp =
            UserSettingsPolicy.change(F.configured(), UserSettingsChange(speakingVoiceId = "\u00a0"), F.policy(), F.now)
        assertEquals("\u00a0", nbsp.speakingVoiceId)
    }

    /** 쓰기·말하기·듣기의 목표를 각 허용 구간 끝에 지정해 기존 사용자의 예약으로 받아들이는지 확인한다. */
    @Test
    fun `목표의 최소 및 최대 경계를 모두 허용한다`() {
        // 모든 하한을 먼저, 같은 정책의 모든 상한을 이어서 적용해 경계값 포함 여부를 확인한다.
        for ((w, s, l) in listOf(Triple(1, 3, 1), Triple(20, 20, 20))) {
            val next = UserSettingsPolicy.change(
                F.configured(),
                UserSettingsChange(dailySentenceCount = w, dailySpeakingGoalMinutes = s, dailyListeningGoalCount = l),
                F.policy(),
                F.now,
            )

            assertEquals(w, next.pendingDailySentenceCount); assertEquals(
                s, next.pendingDailySpeakingGoalMinutes,
            ); assertEquals(l, next.pendingDailyListeningGoalCount)
        }
    }

    @Test
    fun `학습 진입 설정 검사는 양쪽 언어의 null 여부를 따른다`() {
        assertFailsWith<LearningBusinessException> { UserSettingsPolicy.requireConfigured(F.user()) }
        assertFailsWith<LearningBusinessException> {
            UserSettingsPolicy.requireConfigured(
                F.user().copy(originLanguage = "ko"),
            )
        }
        UserSettingsPolicy.requireConfigured(F.configured())
    }

    @Test
    fun `뉴욕 DST 시작과 종료일도 LocalDate 규칙을 유지한다`() {
        assertEquals(
            LocalDate.of(2026, 3, 8),
            UserSettingsPolicy.today("America/New_York", LocalDateTime.parse("2026-03-08T07:30:00")),
        )
        assertEquals(
            LocalDate.of(2026, 11, 1),
            UserSettingsPolicy.today("America/New_York", LocalDateTime.parse("2026-11-01T06:30:00")),
        )
    }
}
