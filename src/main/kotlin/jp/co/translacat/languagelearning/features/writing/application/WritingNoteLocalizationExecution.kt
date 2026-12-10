package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingCandidateDraft
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingCandidatePolicy
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingNotePolicy
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionCommand
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelMessage
import jp.co.translacat.languagelearning.shared.ai.ModelTier
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.*

/** 설명 노트를 현지화하고 독립 검증한다. 과제 본문과 나머지 필드는 원본대로 유지한다. */
internal class WritingNoteLocalizationExecution(private val model: ModelExecutionPort) {
    internal data class Result(val draft: WritingCandidateDraft?, val reason: String)

    /** 원래 후보의 설명 노트만 바꾼 초안을 독립 검증한다. 언어·내용 검증에 실패하면 null 초안과 사유를 반환한다. */
    suspend fun localize(
        request: JsonObject,
        draft: WritingCandidateDraft,
        candidateId: String,
        targetBand: Int,
        deadlineUtc: Instant,
        reviewId: String = UUID.randomUUID().toString().replace("-", ""),
    ): Result {
        require(reviewId != candidateId) { "WRITING_NOTE_CORRELATION_REUSED" }
        val oldHash = WritingCandidatePolicy.contentHash(request, draft)

        // 원래 후보 ID와 전체 내용 해시를 제안에 포함해 다른 과제의 노트가 반영되지 않게 한다.
        val proposal = model.execute(
            ModelExecutionCommand(
                traceId = candidateId,
                instructions = WritingNotePolicy.localizationInstructions,
                messages = listOf(
                    ModelMessage(
                        "user",
                        WritingNotePolicy.localizationPrompt(
                            request,
                            draft,
                            candidateId,
                            oldHash,
                        ),
                    ),
                ),
                tier = ModelTier.NANO,
                maxOutputTokens = 2048,
                deadlineUtc = deadlineUtc,
                responseSchema = WritingNotePolicy.localizationSchema,
                schemaName = "writing_note_localization",
                strict = true,
                taskName = "LANGUAGE_LEARNING_WRITING_NOTE_LOCALIZATION",
            ),
        ).output

        // 제안에서 노트만 가져오고 변경 내용이 실제 원문 언어와 과제 규칙을 만족하는지 먼저 검사한다.
        val revisedNote = WritingNotePolicy.proposal(proposal, candidateId, oldHash)
        if (revisedNote == draft.focusReason) return Result(null, "NOTE_LOCALIZATION_UNCHANGED")
        val revised = draft.copy(focusReason = revisedNote)
        val type = WritingType.valueOf(request.getValue("writingType").jsonPrimitive.content)
        if (WritingCandidatePolicy.noteNeedsLocalization(
                request.getValue("originLanguage").jsonPrimitive.content, revised,
            )
        )
            return Result(null, "NOTE_LOCALIZATION_SCRIPT_MISMATCH")
        WritingCandidatePolicy.reason(request, type, targetBand, revised)?.let { return Result(null, it) }

        // 수정 결과에 새 해시와 독립 검증 ID를 부여해 첫 제안이 자신의 승인 역할까지 하지 못하게 한다.
        val newHash = WritingCandidatePolicy.contentHash(request, revised)
        val reviewed = model.execute(
            ModelExecutionCommand(
                traceId = reviewId,
                instructions = WritingNotePolicy.reviewInstructions,
                messages = listOf(
                    ModelMessage(
                        "user",
                        WritingNotePolicy.reviewPrompt(
                            request,
                            revised,
                            reviewId,
                            newHash,
                        ),
                    ),
                ),
                tier = ModelTier.MINI,
                maxOutputTokens = 2048,
                deadlineUtc = deadlineUtc,
                responseSchema = WritingNotePolicy.reviewSchema(revised),
                schemaName = "writing_note_review",
                strict = true,
                taskName = "LANGUAGE_LEARNING_WRITING_NOTE_VERIFICATION",
            ),
        ).output

        val outcome = WritingNotePolicy.review(reviewed, reviewId, newHash, revised)
        return if (outcome == "VERIFIED_NOTE_LOCALIZED") Result(revised, outcome) else Result(null, outcome)
    }
}
