package jp.co.translacat.languagelearning.features.listening.domain.policy

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningTaskType
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningTaskType.*
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ListeningTaskSelectionPolicyTest {
    /** 실측 음성이 40초이면 실측 비율, 구버전 응답이면 실패 사유로 원문 길이 상한을 낮춘다. 실제 음성의 30초 한도는 유지해야 한다. */
    @kotlin.test.Test
    fun longAudioCorrectionPlansShorterSourceWithoutChangingTheAudioLimit() {
        val source = JsonPrimitive("あ".repeat(100))
        fun request(measured: Int?) = buildJsonObject {
            put("setContext", buildJsonObject { put("difficulty", "CHALLENGE") })
            put("durationCorrection", ListeningDuration.correctionPayload(source, measured, "AUDIO_TOO_LONG"))
        }

        // 같은 원문에서 실측의 유무만 바꿔 보정 상한과 실제 음성 제한을 따로 비교한다.
        kotlin.test.assertEquals(56, ListeningDuration.correctionCeiling(request(40_000)))
        kotlin.test.assertEquals(80, ListeningDuration.correctionCeiling(request(null)))
        kotlin.test.assertEquals(30.0, ListeningDuration.demand(request(40_000)).maximum)
    }

    /** 모든 듣기 유형의 32개 부분집합을 검사한다. 기존 서버가 허용한 8개는 입력 자체를 돌려주고 나머지는 고정 업무 코드로 실패해야 한다. */
    @Test
    fun `32개 모든 조합에서 BE의 8개 허용 집합만 통과한다`() {
        val expected = setOf(
            setOf(DICTATION),
            setOf(REPEAT_AFTER_AUDIO),
            setOf(DICTATION, INTERPRETATION),
            setOf(DICTATION, REPEAT_AFTER_AUDIO),
            setOf(INTERPRETATION, REPEAT_AFTER_AUDIO),
            setOf(DICTATION, INTERPRETATION, REPEAT_AFTER_AUDIO),
            setOf(COMPREHENSION),
            setOf(SUMMARY),
        )

        // 승인 조합을 독립적으로 고정한 뒤 비트마스크로 모든 후보를 빠짐없이 만든다.
        val values = ListeningTaskType.values()
        for (mask in 0 until (1 shl values.size)) {
            val selected = values.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            if (selected.toSet() in expected) assertEquals(selected, ListeningTaskSelectionPolicy.validate(selected))
            else assertEquals(
                "LISTENING_INVALID_TASK_COMBINATION",
                assertFailsWith<LearningBusinessException> {
                    ListeningTaskSelectionPolicy.validate(selected)
                }.code,
            )
        }
    }

    @Test
    fun `중복과 null을 무시하고 통과시키지 않는다`() {
        for (value in listOf(listOf(DICTATION, DICTATION), listOf(DICTATION, null), listOf(null))) {
            assertFailsWith<LearningBusinessException> { ListeningTaskSelectionPolicy.validate(value) }
        }
    }

    @Test
    fun `정상 입력은 enum 순서의 공백 없는 JSON으로 저장한다`() {
        assertEquals(
            "[\"DICTATION\",\"INTERPRETATION\",\"REPEAT_AFTER_AUDIO\"]",
            ListeningTaskSelectionPolicy.toCanonicalJson(listOf(REPEAT_AFTER_AUDIO, DICTATION, INTERPRETATION)),
        )
    }
}
