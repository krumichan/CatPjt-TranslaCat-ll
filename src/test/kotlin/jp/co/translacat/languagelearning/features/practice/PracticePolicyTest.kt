package jp.co.translacat.languagelearning.features.practice

import jp.co.translacat.languagelearning.features.practice.domain.*
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PracticePolicyTest {
    /** Core의 고정 슬롯 분포와 사용자 정확도에 따른 강등·승급·기본 band를 검증한다. */
    @Test
    fun `Reading 난이도와 skill 보정은 현재 Core 분포를 보존한다`() {
        // COMPREHENSION의 기존 순서를 고정한다. 난이도가 달라져도 이 활동의 skill 순서는 유지해야 한다.
        val expected = listOf("CONTENT", "DETAIL", "INFERENCE", "INFERENCE", "INFERENCE")

        // 실행
        val slots = PracticePolicy.slots("COMPREHENSION", 3)

        // 먼저 슬롯 분포를 대조하고 정확도 조정은 별도로 검사해 생성 순서와 적응 정책을 구별한다.
        assertEquals(listOf(3, 2, 3, 4, 3), slots.map { it.complexityBand })
        assertEquals(expected, slots.map { it.skillTag })
        assertEquals(
            expected,
            PracticePolicy.slots("COMPREHENSION", 4).map { it.skillTag },
        )
        assertEquals(
            listOf("STRUCTURE", "STRUCTURE", "STRUCTURE", "STRUCTURE", "STRUCTURE"),
            PracticePolicy.slots("STRUCTURE", 3).map { it.skillTag },
        )
        assertEquals(2, PracticePolicy.complexityBand(60.0, listOf(54.0)))
        assertEquals(4, PracticePolicy.complexityBand(60.0, listOf(85.0)))
        assertEquals(3, PracticePolicy.complexityBand(null, emptyList()))
    }

    @Test
    fun `퇴역 Vocabulary와 신규 B5 구조 생성은 유지된 정책대로 거부한다`() {
        // 준비 및 실행
        val vocabulary = assertFailsWith<PracticeFailure> {
            PracticePolicy.requireNewLearning(PracticeDomain.VOCABULARY, "CONTEXTUAL_CHOICE", 3)
        }
        val structure = assertFailsWith<PracticeFailure> {
            PracticePolicy.requireNewLearning(PracticeDomain.READING, "STRUCTURE", 4)
        }

        // 검증
        assertEquals(400, vocabulary.status)
        assertEquals("DAILY_VOCABULARY_RETIRED", vocabulary.code)
        assertEquals("READING_B5_STRUCTURE_DEFERRED", structure.code)
        PracticePolicy.requireNewLearning(PracticeDomain.READING, "COMPREHENSION", 5)
    }

    /** 오답 뒤 보정한 응답의 공백 및 재도전 정책을 검증하고 정답 재시도도 공식 점수를 바꾸지 않는지 확인한다. */
    @Test
    fun `재도전은 정답 뒤 거부하고 첫 시도 점수는 별도로 유지한다`() {
        // 먼저 공식 오답 하나를 기록해 두고 같은 문항에서 두 번째 제출을 준비한다.
        val question = content(1)
        val wrong = PracticeAttempt(1, 1, 1, listOf("B"), false, LocalDateTime.of(2026, 9, 26, 0, 0))

        // 정답으로 바뀌는 재시도에서 공백을 제거한 답안으로 정답 시점을 재현한다.
        val normalized = PracticePolicy.validateAnswer(question, listOf(" A "), listOf(wrong))
        val correct = wrong.copy(id = 2, attemptNo = 2, answer = normalized, correct = true)

        // 정답 이후 잠금과 첫 시도 점수의 독립성을 각각 검증한다.
        assertEquals(listOf("A"), normalized)
        assertFailsWith<PracticeFailure> {
            PracticePolicy.validateAnswer(
                question, listOf("A"), listOf(wrong, correct),
            )
        }
        assertEquals(
            0.0,
            PracticePolicy.metrics(listOf(PracticeQuestion(1, 1, question)), listOf(wrong, correct)).single().score,
        )
        assertEquals(32.5, VocabularyMastery(1, "key", "display").evaluated(false).score)
    }

    /** 한 지문의 모든 첫 응답이 준비돼야 표현을 노출하고 원문에 없는 표현이나 중복은 제거하는지 확인한다. */
    @Test
    fun `표현은 해당 지문의 모든 문항에 첫 답변이 생긴 뒤 공개한다`() {
        // 같은 지문의 필수 세 문항을 고정한다.
        val questions = (1..3).map { PracticeQuestion(it.toLong(), 1, content(it)) }

        // 세 번째 응답 전후를 비교해 중간 상태에서 표현이 미리 열리지 않는지 확인한다.
        val incomplete = PracticePolicy.completedPassages(questions, setOf(1, 2))
        val complete = PracticePolicy.completedPassages(questions, setOf(1, 2, 3))

        // 공개 가능 지문을 확인한 뒤 그 지문의 실제 표현만 남긴다.
        assertTrue(incomplete.isEmpty())
        assertEquals(setOf("p1"), complete)
        assertEquals(
            listOf("Synthetic"),
            PracticePolicy.candidates(
                content(1).copy(vocabularyCandidates = listOf("missing", "Synthetic", "Synthetic")),
            ),
        )
    }

    private fun content(order: Int) = PracticeQuestionContent(
        order, PracticeQuestionType.SINGLE_CHOICE,
        PracticeDifficulty.CURRENT, 3, "p1", "Synthetic passage.", "Synthetic question",
        listOf("A", "B", "C", "D").map { PracticeOption(it, "Option $it") }, listOf("A"), "DETAIL",
        explanationOrigin = "합성 해설", explanationLearning = "Synthetic explanation",
    )
}
