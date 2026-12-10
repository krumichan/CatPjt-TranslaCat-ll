package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.features.writing.domain.policy.*
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionCommand
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.ModelMessage
import jp.co.translacat.languagelearning.shared.ai.ModelTier
import kotlinx.serialization.json.*
import java.time.Instant

/** 기존 Luna 생성 한 번을 실행한다. 슬롯 재시도·보정·게시 예산은 상위 worker가 관리한다. */
internal class WritingGenerationExecution(private val model: ModelExecutionPort) {
    internal data class Batch(val drafts: List<WritingCandidateDraft>, val rejections: Map<String, Int>)

    /** 슬롯의 쓰기 유형·난이도·누적 거부 정보를 받아 기한 안에 한 번 생성하고 최대 두 후보와 거부 사유를 반환한다. */
    suspend fun generate(
        request: JsonObject,
        writingType: WritingType,
        targetBand: Int,
        attempt: Int,
        deadlineUtc: Instant,
        feedback: Map<String, Int> = emptyMap(),
        sourceRecoveryMode: Boolean = false,
        difficultyRecovery: JsonObject? = null,
    ): Batch {
        val prompt = WritingGenerationPrompt.build(
            request,
            writingType,
            targetBand,
            attempt,
            feedback,
            sourceRecoveryMode,
            difficultyRecovery,
        )
        val instructions = requireNotNull(javaClass.getResource("/writing/generation-system-prompt.txt"))
            .readText().replace("\r\n", "\n").trimEnd()

        // 대상 난이도와 원문 언어를 스키마에도 적용해 모델의 출력을 현재 슬롯 계약에 제한한다.
        val result = model.execute(
            ModelExecutionCommand(
                traceId = request.getValue("requestId").jsonPrimitive.content,
                instructions = instructions,
                messages = listOf(ModelMessage("user", prompt)),
                tier = ModelTier.LUNA,
                maxOutputTokens = 8192,
                deadlineUtc = deadlineUtc,
                responseSchema = WritingGenerationSchema.build(
                    request, writingType, targetBand,
                    request.getValue("originLanguage").jsonPrimitive.content,
                ),
                schemaName = "writing_candidate_batch",
                strict = true,
                taskName = "LANGUAGE_LEARNING_DAILY_WRITING_GENERATION",
            ),
        )

        // 통신은 한 번만 수행하고 응답을 초안으로 파싱한다. 검증·게시와 재호출 여부는 worker가 정한다.
        return parseBatch(result.output, 2)
    }

    /** 원래 후보에 결속된 난이도 보정 계획으로 한 후보를 요청한다. 변경 허용 범위를 위반한 초안은 거부 집계에 넣는다. */
    suspend fun repair(
        request: JsonObject,
        plan: WritingDifficultyRepairPlan,
        deadlineUtc: Instant,
    ): Batch {
        val instructions = requireNotNull(javaClass.getResource("/writing/generation-system-prompt.txt"))
            .readText().replace("\r\n", "\n").trimEnd()
        val result = model.execute(
            ModelExecutionCommand(
                traceId = request.getValue("requestId").jsonPrimitive.content,
                instructions = instructions,
                messages = listOf(ModelMessage("user", plan.generationPrompt(request))),
                tier = ModelTier.LUNA,
                maxOutputTokens = 8192,
                deadlineUtc = deadlineUtc,
                responseSchema = plan.generationSchema(request),
                schemaName = "writing_candidate_batch",
                strict = true,
                taskName = "LANGUAGE_LEARNING_DAILY_WRITING_GENERATION",
            ),
        )

        // 응답 형태와 개수를 먼저 검증해야 보정 계획에 비춰 원문 유지 여부를 비교할 수 있다.
        val batch = parseBatch(result.output, 1)
        val valid = mutableListOf<WritingCandidateDraft>()
        val rejected = batch.rejections.toMutableMap()
        for (draft in batch.drafts) {
            val reason = plan.changeReason(request, draft)
            if (reason == null) valid += draft else rejected[reason] = (rejected[reason] ?: 0) + 1
        }

        return Batch(valid, rejected)
    }

    /** 정확한 배치 구조와 개수만 받아 초안으로 변환한다. 항목 하나의 스키마 오류는 집계하고 유효한 나머지는 유지한다. */
    private fun parseBatch(output: JsonElement, candidateLimit: Int): Batch {
        val raw = output as? JsonObject ?: return Batch(emptyList(), mapOf("GENERATOR_BATCH_SCHEMA" to 1))
        if (raw.keys != setOf("items") || raw["items"] !is JsonArray)
            return Batch(emptyList(), mapOf("GENERATOR_BATCH_SCHEMA" to 1))
        val items = raw.getValue("items").jsonArray
        if (items.size !in 1..candidateLimit) return Batch(emptyList(), mapOf("GENERATOR_CANDIDATE_COUNT" to 1))

        // 응답 전체의 형태가 맞는 경우에만 항목을 따로 검사해 일부 실패가 같은 배치의 다른 후보를 버리지 않게 한다.
        val drafts = mutableListOf<WritingCandidateDraft>()
        var invalid = 0
        for (item in items) {
            val candidate = item as? JsonObject
            if (candidate == null) {
                invalid++;
                continue
            }
            try {
                drafts += WritingCandidatePolicy.parse(candidate)
            } catch (_: WritingCandidateProtocolException) {
                invalid++
            }
        }

        return Batch(drafts, if (invalid > 0) mapOf("CANDIDATE_SCHEMA" to invalid) else emptyMap())
    }
}
