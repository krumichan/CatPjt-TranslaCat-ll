package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelTestItemType
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelGenerationVerificationPolicy
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionCommand
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionResult
import jp.co.translacat.languagelearning.shared.ai.ModelTier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.*

class LevelGenerationVerificationExecutionTest {
    private val cases = Json.parseToJsonElement(
        checkNotNull(
            javaClass.getResource(
                "/contracts/leveltest-verification-python-golden.json",
            ),
        ).readText(),
    ).jsonArray
    private val now = Instant.parse("2026-09-26T04:00:00Z")

    /** 모의 네트워크 없이 동일한 검증 규칙의 선택 횟수·거절·보정 가능성·선택지 점수·프롬프트를 Python 사례와 대조한다. */
    @Test
    fun `Python 독립 선택지 판정과 두 검증 프롬프트를 보존한다`() {
        // 준비
        val execution = LevelGenerationVerificationExecution(ModelExecutionPort { error("순수 정책 테스트입니다.") })
        for (element in cases) {
            val fixture = element.jsonObject
            val candidate = fixture.getValue("candidate").jsonObject
            val verdicts = fixture.getValue("verdicts").jsonArray.map { it.jsonObject }
            val selection = fixture.getValue("selection").jsonPrimitive.content

            // 실행·검증: 품질 거부 사유와 보정 가능성도 원본 결과 그대로 비교한다.
            assertEquals(
                selection,
                LevelGenerationVerificationPolicy.selection(
                    LevelTestItemType.VOCAB_CONTEXT_CHOICE,
                    candidate.getValue("complexityBand").jsonPrimitive.int,
                ),
            )
            assertEquals(
                fixture.getValue("passes").jsonPrimitive.int, LevelGenerationVerificationPolicy.passes(selection),
            )
            assertEquals(
                fixture.getValue("rejection").jsonPrimitive.contentOrNull,
                LevelGenerationVerificationPolicy.rejection(candidate, verdicts.first(), selection),
            )
            assertEquals(
                fixture.getValue("repairable").jsonPrimitive.boolean,
                LevelGenerationVerificationPolicy.repairable(candidate, verdicts.first(), selection),
            )
            assertEquals(
                fixture.getValue("scores").jsonObject.mapValues { it.value.jsonPrimitive.int },
                LevelGenerationVerificationPolicy.optionScores(candidate, selection, verdicts),
            )
            for (pass in 1..2) assertEquals(
                fixture.getValue("prompts").jsonArray[pass - 1].jsonPrimitive.content,
                execution.choicePrompt(candidate, "ko", "en", selection, pass),
            )
        }
    }

    /** 검증 판정 두 개를 순서대로 응답해 호출 수, 모델 기한·예산과 LL의 최종 선택지 점수 계산을 확인한다. */
    @Test
    fun `BEST ANSWER는 두 번 독립 검증하고 숫자 점수는 LL이 계산한다`() = runBlocking {
        // 준비
        val fixture = cases[2].jsonObject
        val verdicts = fixture.getValue("verdicts").jsonArray
        val calls = mutableListOf<ModelExecutionCommand>()
        val execution = LevelGenerationVerificationExecution(
            ModelExecutionPort { command ->
                calls += command
                ModelExecutionResult(verdicts[calls.size - 1], 5, 4, "synthetic", "synthetic")
            },
            Clock.fixed(now, ZoneOffset.UTC),
        )

        // 서로 다른 판정 응답을 같은 후보에 연결한다. 호출 기록과 최종 합산 결과를 함께 확인한다.
        val result =
            execution.choice("synthetic", "ko", "en", fixture.getValue("candidate").jsonObject, now.plusSeconds(180))

        // 검증
        assertNull(result.reason)
        assertEquals(2, calls.size)
        assertEquals(mapOf("A" to 100, "B" to 10, "C" to 10, "D" to 0), result.optionScores)
        assertTrue(
            calls.all {
                it.maxOutputTokens == 2048 && it.tier == ModelTier.MINI && it.deadlineUtc == now.plusSeconds(
                    30,
                )
            },
        )
    }

    /** 필수 필드가 빠진 검증 응답이 새 후보를 요청할 업무상 거절이 아니라 계약 오류로 호출자에게 전파되는지 확인한다. */
    @Test
    fun `잘못된 검증 Schema는 후보 거부로 변환하지 않는다`() = runBlocking {
        // 준비
        val execution = LevelGenerationVerificationExecution(
            ModelExecutionPort {
                ModelExecutionResult(buildJsonObject { put("verifiable", false) }, 0, 0, "synthetic", "synthetic")
            },
            Clock.fixed(now, ZoneOffset.UTC),
        )

        // 실행·검증
        val failure = assertFailsWith<LevelTestException> {
            execution.choice(
                "synthetic", "ko", "en", cases.first().jsonObject.getValue("candidate").jsonObject,
                now.plusSeconds(180),
            )
        }
        assertEquals("LEVEL_TEST_VERIFIER_SCHEMA_INVALID", failure.code)
    }
}
