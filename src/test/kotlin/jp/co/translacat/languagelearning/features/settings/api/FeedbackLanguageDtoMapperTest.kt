package jp.co.translacat.languagelearning.features.settings.api

import jp.co.translacat.languagelearning.features.settings.application.model.UserSettingsResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import jp.co.translacat.languagelearning.support.SettingsFixtures as F

class FeedbackLanguageDtoMapperTest {
    /** 활성·예약 설명 언어가 동시에 있는 설정을 응답으로 만들 때 두 필드와 원문·학습 언어 계약을 비교한다. */
    @Test
    fun `응답은 현재 설명 언어와 다음날 예약 설명 언어를 각각 유지한다`() {
        // 활성값과 다음 적용일의 값에 서로 다른 이름을 넣어 위치가 뒤바뀌는 경우도 검출한다.
        val result = UserSettingsResult(
            F.configured().copy(feedbackLanguage = "en", pendingFeedbackLanguage = "fr"), F.policy(),
        )

        // 변환 결과의 현재 필드와 예약 필드를 따로 읽는다.
        val response = result.toResponse()

        // 설명 언어 선택으로 원문·학습 언어 응답이 달라지면 안 된다.
        assertEquals("en", response.feedbackLanguage)
        assertEquals("fr", response.pendingFeedbackLanguage)
        assertEquals("ko", response.originLanguage)
        assertEquals("ja", response.learningLanguage)
    }

    /** 설정 이관 직후의 누락값과 사용자의 최초 미설정 응답을 따로 비교한다. */
    @Test
    fun `기존 설정의 누락된 설명 언어는 원문 언어로 응답하고 미설정 사용자는 null이다`() {
        // 기존 행에는 원문 언어가 있고 최초 설정 전에는 두 값이 모두 없다.
        val legacy = UserSettingsResult(F.configured().copy(feedbackLanguage = null), F.policy())
        val unconfigured = UserSettingsResult(F.user(), F.policy())

        // 같은 변환으로 이전 DB 행과 신규 사용자의 응답을 비교한다.
        val oldResponse = legacy.toResponse()
        val newResponse = unconfigured.toResponse()

        // 원문 보완은 현재 설명 언어에만 일어나며 예약값을 생성하지 않는다.
        assertEquals("ko", oldResponse.feedbackLanguage)
        assertNull(oldResponse.pendingFeedbackLanguage)
        assertNull(newResponse.feedbackLanguage)
    }
}
