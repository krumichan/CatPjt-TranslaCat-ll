package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingAnswer
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingEvaluationStatus
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingItemRevision
import java.time.LocalDate
import java.time.ZoneOffset

/** 설정 조회와 평가 dispatch는 상위 계층; 이 트랜잭션은 재생성·제출 경합을 직렬화한다. */
internal class WritingAnswerState(
    private val work: WritingSetUnitOfWork,
    private val publication: AutoPracticePublication? = null,
) {
    suspend fun pendingToday(userId: Long, itemId: Long, today: LocalDate): Long? = work.read {
        checkNotNull(items.find(userId, itemId)) { "WRITING_ITEM_NOT_FOUND" }
        val answer = checkNotNull(answers.find(userId, itemId, today)) { "WRITING_ANSWER_NOT_FOUND" }
        answer.takeIf {
            it.evaluationStatus == WritingEvaluationStatus.PENDING
        }?.id
    }

    /**
     * 인증된 사용자가 오늘 제출한 답안을 정리해 저장한다. 허용된 복습 기간과 요청의 선택적 문항 리비전을 확인한다.
     * 임대 중인 재생성이나 실패 이외의 기존 평가와 충돌하면 저장 전에 실패한다.
     */
    suspend fun submit(
        userId: Long,
        itemId: Long,
        answer: String,
        contentRevision: String?,
        today: LocalDate,
        reviewAvailableDays: Int,
        aiEvaluationEnabled: Boolean,
    ): WritingAnswer {
        // 기능이 꺼졌거나 본문이 빈 요청은 트랜잭션을 열기 전에 거절한다.
        require(aiEvaluationEnabled) { "WRITING_EVALUATION_DISABLED" }
        require(answer.isNotBlank()) { "WRITING_ANSWER_REQUIRED" }

        // 같은 사용자 문항과 세트를 읽은 뒤 공개 일자가 따로 있는 자동 연습은 그 날짜로 복습 범위를 계산한다.
        return work.write(userId) {
            val item = items.find(userId, itemId) ?: error("WRITING_ITEM_NOT_FOUND")
            val source = sets.findById(userId, item.setId) ?: error("WRITING_SET_NOT_FOUND")
            val publicDate = source.snapshotJson.autoPracticeReference()
                ?.let { publication?.openedDate(userId, it, nowUtc.toInstant(ZoneOffset.UTC)) }
            val set = source.copy(learningDate = publicDate ?: source.learningDate)

            // 재생성 임대와 문항 리비전을 먼저 확인해 제출한 답안이 현재 문항과 다른 본문에 붙지 않게 한다.
            require(
                set.generationToken == null
                    || set.generationLeaseUntil == null
                    || !set.generationLeaseUntil.isAfter(nowUtc)
                    || set.status !in setOf(
                        jp.co.translacat.languagelearning.features.writing.domain.model.WritingSetStatus.READY,
                        jp.co.translacat.languagelearning.features.writing.domain.model.WritingSetStatus.COMPLETED,
                    ),
            ) {
                "WRITING_REGENERATION_IN_PROGRESS"
            }
            if (!contentRevision.isNullOrBlank())
                require(contentRevision == WritingItemRevision.of(item)) { "WRITING_ITEM_STALE" }

            // 최초 공개일부터 마지막 복습일까지 포함한다. 같은 날 답안이 이미 있으면 평가 실패 항목만 다시 제출한다.
            require(
                !today.isBefore(set.learningDate)
                    && !today.isAfter(set.lastReviewDate(reviewAvailableDays)),
            ) {
                "WRITING_REVIEW_EXPIRED"
            }
            val old = answers.find(userId, itemId, today)
            require(
                old == null || old.evaluationStatus == WritingEvaluationStatus.FAILED,
            ) { "WRITING_ANSWER_NOT_ALLOWED" }

            answers.submit(userId, itemId, today, answer.trim(), nowUtc, old)
        }
    }
}
