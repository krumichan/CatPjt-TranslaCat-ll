package jp.co.translacat.languagelearning.features.practice.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.practice.domain.*
import java.time.Duration
import java.time.ZoneOffset
import java.util.*
import kotlinx.serialization.json.Json

internal data class PracticeGenerationClaim(
    val set: PracticeSet, val token: String, val firstOrder: Int, val previous: List<PracticeQuestionContent>,
)

internal data class ReadingGeneratedBundle(val promptVersion: String, val questions: List<PracticeQuestionContent>)

internal class PracticeGenerationState(
    private val work: PracticeUnitOfWork,
    private val publication: AutoPracticePublication? = null,
) {
    suspend fun recoverable() = work.read { records.recoverable(nowUtc, 20) }

    /** 생성 가능한 사용자 세트를 선점해 토큰과 첫 누락 문항을 반환한다. 유효한 선점, 아직 오지 않은 시각 또는 소진한 회수 한도는 null을 반환한다. */
    suspend fun claim(userId: Long, setId: Long): PracticeGenerationClaim? = work.write(userId) {
        val set = records.find(userId, setId) ?: return@write null
        if (
            set.generationStatus !in setOf(PracticeGenerationStatus.PENDING, PracticeGenerationStatus.GENERATING) ||
            set.nextAttemptAt?.isAfter(nowUtc) == true ||
            set.generationLeaseUntil?.isAfter(nowUtc) == true
        ) return@write null

        // 만료 lease도 기존 재시도 상한 안에서만 회수한다. 늦은 작업의 token은 새 claim에 의해 폐기된다.
        val recovered = set.generationStatus == PracticeGenerationStatus.GENERATING
        if (recovered && set.retryCount >= 3) {
            records.save(
                set.copy(
                    generationStatus = failureStatus(set.id), generationToken = null,
                    generationLeaseUntil = null, failureCode = "AI_GENERATION_FAILED",
                ),
            )
            return@write null
        }

        // 기존 공개 문항을 먼저 읽어 다음 생성이 이어갈 위치를 잡는다. 새 토큰은 같은 트랜잭션에 기록한다.
        val previous = records.questions(setId)
        val token = UUID.randomUUID().toString()
        val claimed = records.save(
            set.copy(
                generationStatus = PracticeGenerationStatus.GENERATING,
                generationToken = token, generationLeaseUntil = nowUtc.plus(Duration.ofMinutes(30)),
                nextAttemptAt = null,
                retryCount = set.retryCount + if (recovered) 1 else 0,
            ),
        )
        PracticeGenerationClaim(
            claimed, token, PracticePolicy.firstMissing(previous, set.questionCount), previous.map { it.content },
        )
    }

    /** 현재 선점의 다음 지문 묶음을 검증해 저장하고 자동 연습을 플레이 가능하게 표시한다. 토큰·문항 순서가 바뀌면 false다. */
    suspend fun publish(claim: PracticeGenerationClaim, bundle: ReadingGeneratedBundle): Boolean =
        work.write(claim.set.userId) {
            // 지문 전체가 검증된 다음 한 번에 공개한다. 재시작 뒤의 늦은 결과와 기존 문항 덮어쓰기는 거부한다.
            val set = records.find(claim.set.userId, claim.set.id) ?: return@write false
            if (
                set.generationToken != claim.token ||
                set.generationStatus != PracticeGenerationStatus.GENERATING
            ) return@write false
            val existing = records.questions(set.id)
            if (PracticePolicy.firstMissing(existing, set.questionCount) != claim.firstOrder) return@write false
            validateBundle(set, claim.firstOrder, bundle)

            // 모든 문항을 검증한 다음 한 번에 추가한다. 공개 상태는 문항이 존재할 때만 기록하고 다음 작업의 시작 위치도 함께 확정한다.
            bundle.questions.forEach { records.addQuestion(set.id, it) }
            set.requestJson.autoPracticeReference()?.let { publication?.markPlayable(set.userId, it) }
            val complete = claim.firstOrder + bundle.questions.size > set.questionCount
            records.save(
                set.copy(
                    generationStatus = if (complete) PracticeGenerationStatus.READY else PracticeGenerationStatus.PENDING,
                    generationToken = null, generationLeaseUntil = null, nextAttemptAt = null, retryCount = 0,
                    failureCode = null, promptVersion = bundle.promptVersion,
                ),
            )
            true
        }

    /** 현재 선점의 공개 오류 코드와 재시도 여부로 다음 시각 또는 실패 상태를 기록한다. 이전 선점의 실패는 무시한다. */
    suspend fun fail(claim: PracticeGenerationClaim, code: String, retryable: Boolean) = work.write(claim.set.userId) {
        require(Regex("[A-Z][A-Z0-9_]{0,99}").matches(code))
        val set = records.find(claim.set.userId, claim.set.id) ?: return@write
        if (set.generationToken != claim.token) return@write

        // 현재 토큰을 확인한 뒤 재시도 한도를 적용한다. 최종 종료 상태에서 이미 공개한 문항이 있다면 부분 완료로 보존한다.
        if (retryable && set.retryCount < 3) {
            val delaySeconds = (10L shl set.retryCount).coerceAtMost(120)
            records.save(
                set.copy(
                    generationStatus = PracticeGenerationStatus.PENDING, generationToken = null,
                    generationLeaseUntil = null, nextAttemptAt = nowUtc.plusSeconds(delaySeconds),
                    retryCount = set.retryCount + 1,
                    failureCode = null,
                ),
            )
        } else {
            records.save(
                set.copy(
                    generationStatus = failureStatus(set.id), generationToken = null,
                    generationLeaseUntil = null, nextAttemptAt = null, failureCode = code,
                ),
            )
        }
    }

    /** 소유자가 부분 완료·실패 상태의 읽기 생성을 다시 대기시킨다. 현재 공개 권한과 학습 정책을 먼저 확인한다. */
    suspend fun retry(userId: Long, setId: Long): PracticeSet = work.write(userId) {
        val set = records.find(userId, setId) ?: throw PracticeFailure("LANGUAGE_LEARNING_DAILY_SET_NOT_FOUND", 400)
        set.requestJson.autoPracticeReference()?.let { publication?.openedDate(userId, it, nowUtc.toInstant(ZoneOffset.UTC)) }
        val request = Json.decodeFromString<ReadingRequest>(set.requestJson)
        PracticePolicy.requireNewLearning(set.domain, set.mode, set.complexityBand, request.scheduledDifficulties)
        if (set.generationStatus !in setOf(
                PracticeGenerationStatus.PARTIAL, PracticeGenerationStatus.FAILED,
            )
        ) return@write set

        // 정책과 상태를 확인한 뒤 오류와 재시도 지연을 초기화한다. 이미 공개한 문항은 다음 선점의 시작 위치 계산에 남겨 둔다.
        records.save(
            set.copy(
                generationStatus = PracticeGenerationStatus.PENDING, generationToken = null,
                generationLeaseUntil = null, nextAttemptAt = null, retryCount = 0, failureCode = null,
            ),
        )
    }

    private fun PracticeTransaction.failureStatus(setId: Long) =
        if (records.questions(setId).isEmpty()) PracticeGenerationStatus.FAILED else PracticeGenerationStatus.PARTIAL

    // 저장 전에 모델 결과가 요청한 지문 묶음과 슬롯·정답 계약을 모두 만족하는지 검사한다. 위반하면 AI_SCHEMA_INVALID를 던진다.
    private fun validateBundle(set: PracticeSet, firstOrder: Int, bundle: ReadingGeneratedBundle) {
        val request = Json.decodeFromString<ReadingRequest>(set.requestJson)
        if (firstOrder !in listOf(1, 4)) throw PracticeFailure("AI_SCHEMA_INVALID", 422)
        val slots = ReadingPrompts.slots(request, firstOrder)
        val count = slots.size
        val passageId = if (firstOrder == 1) "p1" else "p2"
        if (count == 0 || bundle.promptVersion.isBlank() || bundle.questions.size != count || bundle.questions.map { it.passageText }
                .distinct().size != 1) {
            throw PracticeFailure("AI_SCHEMA_INVALID", 422)
        }

        // 묶음 전체의 지문이 같은지 먼저 확인한 뒤 개별 문항이 각 슬롯의 순서·난이도와 유일한 정답을 지키는지 비교한다.
        bundle.questions.forEachIndexed { index, question ->
            val slot = slots[index]
            if (
                question.order != slot.globalOrder ||
                question.difficulty != slot.difficulty ||
                question.complexityBand != slot.complexityBand ||
                question.skillTag != slot.skillTag ||
                question.passageId != passageId ||
                question.passageText.isNullOrBlank() ||
                question.prompt.isBlank() ||
                question.explanationOrigin.isBlank() ||
                question.explanationLearning.isBlank() ||
                question.questionType != PracticeQuestionType.SINGLE_CHOICE ||
                question.options.size != 4 ||
                question.options.any { it.key.isBlank() || it.text.isBlank() } ||
                question.options.map { it.key }.distinct().size != 4 ||
                question.options.map { PracticePolicy.normalize(it.text) }.distinct().size != 4 ||
                question.correctAnswer.size != 1 ||
                question.correctAnswer.single() !in question.options.map { it.key }
            ) throw PracticeFailure("AI_SCHEMA_INVALID", 422)
        }
    }
}
