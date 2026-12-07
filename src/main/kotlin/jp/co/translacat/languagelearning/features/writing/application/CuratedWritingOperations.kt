package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.features.writing.domain.policy.CuratedWritingPlanLimits
import jp.co.translacat.languagelearning.features.writing.domain.policy.CuratedWritingSelection
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate

/** 라우트가 인증과 설정을 확인한 뒤 작문 작업에 전달하는 학습 문맥이다. */
internal data class CuratedWritingStart(
    val userId: Long,
    val date: LocalDate,
    val type: WritingType,
    val originLanguage: String,
    val learningLanguage: String,
    val rePractice: Boolean,
    val qaOnly: Boolean,
    val reviewDays: Int,
    val candidateIds: Set<String> = emptySet(),
)

/** 기존 비점수 작문 준비, 조회, 답변과 문제 교체를 제공한다. */
internal interface CuratedWritingOperations {
    suspend fun start(request: CuratedWritingStart): JsonObject

    suspend fun byId(userId: Long, setId: Long, today: LocalDate, reviewDays: Int): JsonObject?

    suspend fun byDate(userId: Long, date: LocalDate, type: WritingType, today: LocalDate, reviewDays: Int): JsonObject?

    suspend fun submit(
        userId: Long,
        itemId: Long,
        answer: String,
        revision: String,
        today: LocalDate,
        reviewDays: Int,
        expectedPolicy: String = CuratedWritingSelection.policyVersion,
    ): JsonObject

    suspend fun replace(
        userId: Long,
        setId: Long,
        today: LocalDate,
        reviewDays: Int,
        rePractice: Boolean,
        qaOnly: Boolean,
    ): JsonObject
}

/** 선택형 작문 계획의 조회와 상태 전이를 제공한다. ID와 리비전은 기존 계약을 따른다. */
internal interface CuratedWritingPlanOperations {
    val limits: CuratedWritingPlanLimits

    fun config(qaOnly: Boolean): JsonObject

    suspend fun preview(request: CuratedWritingStart, target: Int): JsonObject

    suspend fun start(request: CuratedWritingStart, target: Int, allowPartial: Boolean): JsonObject

    suspend fun byId(userId: Long, id: Long, today: LocalDate, reviewDays: Int): JsonObject?

    suspend fun byDate(userId: Long, date: LocalDate, type: WritingType, today: LocalDate, reviewDays: Int): JsonObject?

    suspend fun expand(request: CuratedWritingStart, id: Long, target: Int, revision: Int): JsonObject

    suspend fun restore(request: CuratedWritingStart, id: Long, revision: Int): JsonObject

    suspend fun delete(request: CuratedWritingStart, id: Long, revision: Int): JsonObject

    suspend fun submit(request: CuratedWritingStart, itemId: Long, answer: String, revision: String): JsonObject

    suspend fun replacePrepared(
        request: CuratedWritingStart,
        itemId: Long,
        requestKey: String,
        contentRevision: String,
        planRevision: Int,
    ): JsonObject

    suspend fun retryFeedback(request: CuratedWritingStart, answerId: Long): JsonObject
}
