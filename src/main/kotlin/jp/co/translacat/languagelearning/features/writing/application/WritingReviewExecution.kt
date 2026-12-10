package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.writing.domain.policy.*
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.shared.ai.*
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Mini 독립 검증을 실행하며 기존 일반 2회·보정/재판정 1회 한도를 유지한다. */
internal class WritingReviewExecution(
    private val model: ModelExecutionPort,
    private val clock: Clock = Clock.systemUTC(),
) {
    internal data class Result(val review: WritingReview, val contentHash: String)

    /**
     * 후보의 검증 근거를 결속해 모델에 요청하고 검증 응답과 원래 내용의 해시를 반환한다.
     * 보정과 원문 복구는 동시에 요청할 수 없다. 검증 또는 모델 오류는 제한된 시도가 끝나면 전파한다.
     */
    suspend fun assess(
        request: JsonObject,
        draft: WritingCandidateDraft,
        candidateId: String,
        deadlineUtc: Instant,
        repairPlan: WritingDifficultyRepairPlan? = null,
        adjudicator: Boolean = false,
        sourceRecovery: WritingSourceRecovery.Evidence? = null,
        recoveryDeadlineUtc: Instant = deadlineUtc,
        onModelCall: () -> Unit = {},
    ): Result {
        require(repairPlan == null || sourceRecovery == null)
        val writingType = WritingType.valueOf(request.getValue("writingType").jsonPrimitive.content)
        if (repairPlan != null) require(repairPlan.changeReason(request, draft) == null) {
            "DIFFICULTY_REPAIR_CHANGED_OUTSIDE_SCOPE"
        }

        // 요청 범위의 검사가 끝난 뒤 내용과 보정 해시를 고정해 다른 후보에 대한 검증 결과가 섞이지 않게 한다.
        val contentHash = WritingCandidatePolicy.contentHash(request, draft)
        val revisionHash = repairPlan?.revisionHash(request, draft)
        val recoveryHash = sourceRecovery?.bindingHash(request, draft)
        val evidence = WritingDraftEvidence(
            draft.originText,
            draft.providedFacts,
            draft.requiredIntents,
            draft.responseConstraints,
            draft.focusReason,
        )
        val fixedEvidence = writingType == WritingType.TRANSLATION
        val schema = WritingReviewSchema.build(evidence, candidateId, contentHash, revisionHash, recoveryHash, writingType)
        val instructions = if (adjudicator) WritingReviewPrompt.adjudicatorInstructions else WritingReviewPrompt.instructions

        // 기존 원문은 최종 학습 문항에서 숨기고, 별도 의미 보존 근거로만 검증 요청에 결합한다.
        val command = ModelExecutionCommand(
            traceId = candidateId,
            instructions = if (fixedEvidence) instructions + "\n" + WritingReviewEvidence.instruction else instructions,
            messages = listOf(
                ModelMessage(
                    "user",
                    WritingReviewPrompt.build(
                        request,
                        draft,
                        candidateId,
                        contentHash,
                        repairPlan,
                        sourceRecovery,
                    ),
                ),
            ),
            tier = ModelTier.MINI,
            maxOutputTokens = if (adjudicator) 2048 else 4096,
            deadlineUtc = deadlineUtc,
            responseSchema = if (fixedEvidence) WritingReviewEvidence.schema(schema) else schema,
            schemaName = "writing_task_review",
            strict = true,
            taskName = if (adjudicator) "LANGUAGE_LEARNING_WRITING_DIFFICULTY_VERIFICATION"
            else "LANGUAGE_LEARNING_WRITING_TASK_VERIFICATION",
        )

        // 재판정과 보정 검증은 한 번으로 제한한다. 일반 검증의 재호출은 같은 요청과 후보를 유지한다.
        val attemptLimit = if (adjudicator || repairPlan != null) 1 else 2
        var activeCommand = command
        for (attempt in 1..attemptLimit) {
            try {
                // 일반 검증의 기존 1회 복구만 허용하고 후보 ID와 스키마를 고정한다.
                onModelCall()
                val raw = model.execute(activeCommand).output as? JsonObject
                    ?: throw WritingReviewProtocolException("VERIFIER_RESPONSE_TYPE_INVALID")

                // Provider 출력은 승인 전에 Pydantic과 같은 교차 필드 및 입력 결합 조건을 다시 검사한다.
                val review = WritingReviewParser.parse(
                    if (fixedEvidence) WritingReviewEvidence.decode(raw, evidence) else raw,
                    repaired = repairPlan != null,
                    recovered = sourceRecovery != null,
                    writingType = writingType,
                )
                WritingReviewBinding.failure(
                    review,
                    evidence,
                    candidateId,
                    contentHash,
                    revisionHash,
                    recoveryHash,
                )?.let { throw WritingReviewProtocolException(it) }
                return Result(review, contentHash)
            } catch (failure: WritingReviewProtocolException) {
                if (attempt == attemptLimit || !clock.instant().isBefore(activeCommand.deadlineUtc)) throw failure
            } catch (failure: ModelExecutionFailure) {
                if (attempt == attemptLimit) throw failure
                val now = clock.instant()

                // 가이드 작문은 전체 마감에 여유가 있을 때만 같은 후보의 검증을 한 번 다시 요청한다.
                if (writingType == WritingType.GUIDED && sourceRecovery == null &&
                    failure.code == "MODEL_DEADLINE_EXCEEDED" && recoveryDeadlineUtc > deadlineUtc
                ) {
                    val next = minOf(recoveryDeadlineUtc, now.plusSeconds(45))
                    if (Duration.between(now, next).toMillis() <= 300) throw failure
                    activeCommand = command.copy(deadlineUtc = next)
                    continue
                }


                // 마감 복구 규칙과 별개로 일시적 모델 오류는 대기 뒤 다시 호출할 시간이 있을 때만 재시도한다.
                val remaining = Duration.between(now, activeCommand.deadlineUtc).toMillis()
                if (!failure.retryable || remaining <= 300) throw failure
                delay(250)
            }
        }
        error("WRITING_REVIEW_ATTEMPT_LIMIT")
    }
}
