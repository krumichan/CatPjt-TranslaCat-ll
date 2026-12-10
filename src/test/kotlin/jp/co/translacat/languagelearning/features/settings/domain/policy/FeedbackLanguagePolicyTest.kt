package jp.co.translacat.languagelearning.features.settings.domain.policy

import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettingsChange
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import jp.co.translacat.languagelearning.support.SettingsFixtures as F

class FeedbackLanguagePolicyTest {
    /** 처음 언어쌍을 저장할 때 설명 언어를 선택하거나 기본값을 쓰는 두 경로가 즉시 적용되는지 확인한다. */
    @Test
    fun `최초 설정의 설명 언어는 지정값 또는 원문 언어를 사용한다`() {
        // 동일한 원문·학습 언어로 설명 언어의 제공 여부만 바꿔 비교한다.
        val base = UserSettingsChange(originLanguage = "ko", learningLanguage = "ja")

        // 실행
        val defaulted = UserSettingsPolicy.change(F.user(), base, F.policy(), F.now)
        val selected = UserSettingsPolicy.change(
            F.user(), base.copy(feedbackLanguage = " en "), F.policy(), F.now,
        )

        // 선택한 설명 언어의 공백을 제거하며 아직 예약 상태가 생기지 않아야 한다.
        assertEquals("ko", defaulted.feedbackLanguage)
        assertEquals("en", selected.feedbackLanguage)
        assertNull(selected.pendingFeedbackLanguage)
        assertNull(selected.pendingEffectiveDate)
    }

    /** 활성 시간대의 자정 경계를 지나야 예약 설명 언어가 활성화되고 그 뒤 재적용되지 않는지 확인한다. */
    @Test
    fun `설명 언어 변경은 활성 timezone의 다음 학습일에 한 번만 적용한다`() {
        // 기존 활성 설명 언어가 있는 상태에서 PATCH해 최초 설정과 다른 예약 경로를 타게 한다.
        val current = F.configured()

        // 실행: Tokyo 자정 직전과 직후를 나누어 예약 승격을 확인한다.
        val scheduled = UserSettingsPolicy.change(
            current, UserSettingsChange(feedbackLanguage = "en"), F.policy(), F.now,
        )
        val before = UserSettingsPolicy.synchronize(
            scheduled, F.policy(), LocalDateTime.parse("2026-09-24T14:59:59"),
        )
        val after = UserSettingsPolicy.synchronize(
            scheduled, F.policy(), LocalDateTime.parse("2026-09-24T15:00:00"),
        )

        // 자정 직전에는 예약을 유지하고 자정부터는 예약을 비워 같은 변경이 반복되지 않아야 한다.
        assertEquals("ko", before.feedbackLanguage)
        assertEquals("en", before.pendingFeedbackLanguage)
        assertEquals(LocalDate.of(2026, 9, 25), before.pendingEffectiveDate)
        assertEquals("en", after.feedbackLanguage)
        assertNull(after.pendingFeedbackLanguage)
        assertNull(after.pendingEffectiveDate)
        assertEquals(after, UserSettingsPolicy.synchronize(after, F.policy(), F.now.plusDays(2)))
    }

    /** 설명 언어를 건드리지 않는 부분 변경에서 활성값과 이미 예약된 선택이 보존되는지 확인한다. */
    @Test
    fun `누락과 null PATCH는 현재 및 예약 설명 언어를 덮어쓰지 않는다`() {
        // 활성값과 예약값을 다르게 하여 둘 중 하나만 사라지는 경우도 비교한다.
        val pending = F.configured().copy(
            feedbackLanguage = "en", pendingFeedbackLanguage = "ja",
            pendingEffectiveDate = LocalDate.of(2026, 9, 25),
        )

        // 실행
        val unchanged = UserSettingsPolicy.change(pending, UserSettingsChange(), F.policy(), F.now)
        val otherChange = UserSettingsPolicy.change(
            pending, UserSettingsChange(originLanguage = "fr", feedbackLanguage = null), F.policy(), F.now,
        )

        // 빈 PATCH는 기존 설정 그대로이며 다른 언어를 바꿔도 설명 언어 예약은 유지되어야 한다.
        assertEquals(pending, unchanged)
        assertEquals("en", otherChange.feedbackLanguage)
        assertEquals("ja", otherChange.pendingFeedbackLanguage)
        assertEquals("fr", otherChange.pendingOriginLanguage)
    }

    /** 레거시 행의 원문 언어에서 복원한 설명 언어가 나중에 예정된 원문 변경과 함께 바뀌지 않는지 확인한다. */
    @Test
    fun `기존 미지정 설명 언어는 현재 원문 언어를 보존하고 원문 변경과 독립한다`() {
        // 설명 언어가 없는 행에 원문 변경만 준비해 복원과 예약 승격 순서를 드러낸다.
        val legacy = F.configured().copy(
            feedbackLanguage = null, pendingOriginLanguage = "fr",
            pendingEffectiveDate = LocalDate.of(2026, 9, 25),
        )

        // 실행
        val current = UserSettingsPolicy.synchronize(legacy, F.policy(), F.now)
        val promoted = UserSettingsPolicy.synchronize(legacy, F.policy(), F.now.plusDays(1))

        // 비어 있던 설명 언어는 승격 이전 원문을 사용하고 최초 미설정 사용자는 null을 유지한다.
        assertEquals("ko", current.feedbackLanguage)
        assertEquals("fr", promoted.originLanguage)
        assertEquals("ko", promoted.feedbackLanguage)
        assertNull(UserSettingsPolicy.synchronize(F.user(), F.policy(), F.now).feedbackLanguage)
    }

    /** 학습 언어쌍의 상이성 규칙을 선택적 설명 언어에는 확장하지 않는지 확인한다. */
    @Test
    fun `설명 언어는 원문 또는 학습 언어와 같아도 허용한다`() {
        // 서로 다른 두 언어를 준비해 설명 언어에 각각 같은 값을 사용할 수 있는지 비교한다.
        val request = UserSettingsChange(originLanguage = "ko", learningLanguage = "ja")

        // 실행 및 검증
        for (language in listOf("ko", "ja")) {
            val result = UserSettingsPolicy.change(
                F.user(), request.copy(feedbackLanguage = language), F.policy(), F.now,
            )
            assertEquals(language, result.feedbackLanguage)
        }
    }

    /** 설명 언어에 공백이나 길이 범위를 벗어난 코드가 오면 정책 오류를 반환하는지 확인한다. */
    @Test
    fun `설명 언어도 비어있거나 코드 길이가 유효하지 않으면 거부한다`() {
        // 빈 문자열, 정리 후 빈 문자열, 최소·최대 길이 위반을 따로 시도한다.
        val invalidValues = listOf("", " ", "x", "x".repeat(21))

        // 실행 및 검증
        for (language in invalidValues) {
            val error = assertFailsWith<LearningBusinessException> {
                UserSettingsPolicy.change(
                    F.configured(), UserSettingsChange(feedbackLanguage = language), F.policy(), F.now,
                )
            }
            assertEquals(UserSettingsPolicy.INVALID, error.code)
        }
    }
}
