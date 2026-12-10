package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.writing.domain.model.*
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingItemRevision
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.json.*
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime

/** 기존 BE Writing 응답 필드의 의미를 LL 저장 상태에서 조립한다. */
internal class WritingReadService(
    private val work: WritingSetUnitOfWork,
    private val clock: Clock = Clock.systemUTC(),
    private val publication: AutoPracticePublication? = null,
    private val assignedSet: suspend (Long, LocalDate, WritingType) -> Long? = { _, _, _ -> null },
) {
    private data class ItemDetail(val item: WritingItem, val attempts: List<WritingAttemptView>)
    private data class Detail(val set: WritingSet, val items: List<ItemDetail>)

    suspend fun byId(userId: Long, setId: Long, today: LocalDate, reviewDays: Int): JsonObject? {
        val detail = work.read {
            val original = sets.findById(userId, setId) ?: return@read null
            val set = opened(original)
            Detail(set, items.list(userId, set.id).map { ItemDetail(it, answers.history(userId, it.id)) })
        } ?: return null
        return response(detail, today, reviewDays)
    }

    /** 지정한 사용자의 날짜·유형에 게시된 세트 상세를 반환한다. 배정 우선 조회에서 공개 학습일이 다르면 null이다. */
    suspend fun byDate(
        userId: Long,
        date: LocalDate,
        type: WritingType,
        today: LocalDate,
        reviewDays: Int,
    ): JsonObject? {
        // 해당 날짜 배정의 ID가 있으면 날짜 인덱스보다 우선하여 같은 사용자 조건으로 읽는다.
        val assigned = assignedSet(userId, date, type)
        val detail = work.read {
            val original = assigned?.let { sets.findById(userId, it) } ?: sets.find(userId, date, type)
                ?: return@read null

            // 스냅샷의 원래 날짜와 공개 학습일이 다를 수 있으므로 공개 시점을 확정한 뒤 문항과 이력을 읽는다.
            val set = opened(original)
            if (set.learningDate != date) return@read null
            Detail(set, items.list(userId, set.id).map { ItemDetail(it, answers.history(userId, it.id)) })
        } ?: return null

        return response(detail, today, reviewDays)
    }

    suspend fun answer(userId: Long, answerId: Long): JsonObject? = work.read {
        val saved = answers.findById(userId, answerId) ?: return@read null
        answers.history(userId, saved.itemId).firstOrNull { it.answer.id == answerId }?.result()
    }

    /** 閲覧・復習ルールは元の生成日ではなく公開された学習日を使う。 */
    private fun opened(set: WritingSet): WritingSet {
        val job = set.snapshotJson.autoPracticeReference() ?: return set
        val date = publication?.openedDate(set.userId, job, clock.instant()) ?: return set
        return set.copy(learningDate = date)
    }

    /** 먼저 같은 소유자로 읽은 세트와 답안을 직렬화한다. 표시용 복습 가능 여부와 재생성 중 제출 가능 여부를 함께 계산한다. */
    private fun response(detail: Detail, today: LocalDate, reviewDays: Int): JsonObject {
        // 날짜 제한과 활성 재생성 lease는 동일한 조회 시점의 세트에 적용한다.
        val set = detail.set
        val reviewAvailable = !today.isBefore(set.learningDate) &&
            !today.isAfter(set.lastReviewDate(reviewDays))
        val regenerating = set.status in setOf(WritingSetStatus.READY, WritingSetStatus.COMPLETED)
            && set.generationToken != null
            && set.generationLeaseUntil?.isAfter(LocalDateTime.now(clock)) == true

        // 답변·평가의 원문은 소유 사용자에게만 반환하고 성공 평가만 상세 값으로 공개한다.
        return buildJsonObject {
            put("dailySetId", LearningPublicId.encode(set.id))
            put("learningDate", set.learningDate.toString())
            put("writingType", set.writingType.name)
            put("snapshotId", set.snapshotId)
            put("status", set.status.name)
            put("sentenceCount", set.sentenceCount)
            put("generatedItemCount", detail.items.size)
            put("generationFailureMessage", set.failureMessage?.let(::JsonPrimitive) ?: JsonNull)
            put("regenerationCount", set.regenerationCount)
            put("promptVersion", set.promptVersion?.let(::JsonPrimitive) ?: JsonNull)
            put("reviewAvailable", reviewAvailable)
            put("regenerating", regenerating)
            put(
                "items",
                JsonArray(
                    detail.items.map { value ->
                        val attempts = value.attempts
                        val todayAnswer = attempts.firstOrNull { it.answer.attemptDate == today }
                        // 현재 날짜의 평가 누락 답안을 재제출 가능 상태로 표시하지 않는다.
                        val canSubmit = reviewAvailable
                            && !regenerating
                            && (
                                todayAnswer == null
                                || todayAnswer.answer.evaluationStatus == WritingEvaluationStatus.FAILED
                            )
                        buildJsonObject {
                            put("itemId", LearningPublicId.encode(value.item.id))
                            put("order", value.item.order)
                            put("difficulty", value.item.difficulty.name)
                            put("originText", value.item.originText)
                            put("keywords", Json.parseToJsonElement(value.item.keywordsJson))
                            put("focusMetrics", Json.parseToJsonElement(value.item.focusMetricsJson))
                            put("focusReason", value.item.focusReason)
                            put("providedFacts", Json.parseToJsonElement(value.item.providedFactsJson ?: "[]"))
                            put("requiredIntents", Json.parseToJsonElement(value.item.requiredIntentsJson ?: "[]"))
                            put(
                                "responseConstraints",
                                Json.parseToJsonElement(value.item.responseConstraintsJson ?: "[]"),
                            )
                            put("answered", attempts.isNotEmpty())
                            put("answeredToday", todayAnswer != null)
                            put("canSubmit", canSubmit)
                            put("attempts", JsonArray(attempts.map { it.response() }))
                            put("contentRevision", WritingItemRevision.of(value.item))
                        }
                    },
                ),
            )
        }
    }

    /** 소유자의 문항별 답안 이력에 제출 본문과 공개 ID를 매핑한다. 결과가 없는 평가는 null로 유지한다. */
    private fun WritingAttemptView.response(): JsonObject = buildJsonObject {
        put("answerId", LearningPublicId.encode(answer.id))
        put("attemptDate", answer.attemptDate.toString())
        put("answer", answer.text)
        put("submittedAt", submittedAt.toString())
        put("evaluationStatus", answer.evaluationStatus?.name?.let(::JsonPrimitive) ?: JsonNull)
        put("evaluationFailureMessage", failureMessage?.let(::JsonPrimitive) ?: JsonNull)
        put("evaluation", evaluation?.response() ?: JsonNull)
    }

    private fun WritingAttemptView.result(): JsonObject = buildJsonObject {
        put("answerId", LearningPublicId.encode(answer.id))
        put("itemId", LearningPublicId.encode(answer.itemId))
        put("attemptDate", answer.attemptDate.toString())
        put("evaluationStatus", answer.evaluationStatus?.name?.let(::JsonPrimitive) ?: JsonNull)
        put("evaluationFailureMessage", failureMessage?.let(::JsonPrimitive) ?: JsonNull)
        put("evaluation", evaluation?.response() ?: JsonNull)
    }

    /** 저장 평가를 점수·보정 제안·버전이 포함된 응답으로 변환한다. 구조화 필드의 JSON 파싱 오류는 전파한다. */
    private fun WritingEvaluationView.response(): JsonObject = buildJsonObject {
        put("evaluationId", LearningPublicId.encode(id))
        put("context", context)
        put("overall", overall)
        put("meaning", meaning)
        put("grammar", grammar)
        put("vocabulary", vocabulary)
        put("naturalness", naturalness)
        put("expression", expression)

        // 점수의 스칼라 필드 뒤에 저장된 평가 구성 요소를 JSON 값으로 이어 놓는다. 문자열로 이중 인코딩하지 않는다.
        put("strengths", Json.parseToJsonElement(strengthsJson))
        put("weaknesses", Json.parseToJsonElement(weaknessesJson))
        put("corrections", Json.parseToJsonElement(correctionsJson))
        put("recommendedAnswers", Json.parseToJsonElement(recommendedAnswersJson))
        put("explanation", Json.parseToJsonElement(explanationJson))

        // 현재 규칙이 갱신되어도 과거 평가가 어떤 버전에서 계산됐는지 확인할 수 있게 보존한다.
        put("evaluationRubricVersion", evaluationRubricVersion)
        put("scoringPolicyVersion", scoringPolicyVersion)
        put("promptVersion", promptVersion)
        put("evaluatedAt", evaluatedAt.toString())
    }
}
