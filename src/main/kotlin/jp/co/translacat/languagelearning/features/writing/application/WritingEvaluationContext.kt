package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingAnswer
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingItem
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingSet
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.util.*

internal data class WritingEvaluationContext(
    val requestId: String,
    val compactRequestJson: String,
    val originLanguage: String,
    val learningLanguage: String,
    val learningDate: LocalDate,
    val canonicalKeys: List<String>,
)

internal class WritingEvaluationContextException(val code: String) : RuntimeException(code)

/** BE WritingEvaluationRequestFactory의 snapshot/사용 문항 keyword 선택과 Pydantic field order. */
internal object WritingEvaluationContextBuilder {
    /**
     * 일치하는 세트·문항·답안을 받아 모델 평가 입력과 성장 집계에 쓸 키워드 키를 만든다.
     * 평가 언어는 저장 스냅샷을 사용하며 언어를 확인할 수 없으면 전용 문맥 오류를 반환한다.
     */
    fun build(
        requestId: String,
        set: WritingSet,
        item: WritingItem,
        answer: WritingAnswer,
        originLanguage: String,
        learningLanguage: String,
        learningDate: LocalDate,
    ): WritingEvaluationContext {
        require(
            set.id == item.setId
            && item.id == answer.itemId
            && set.userId == answer.userId
        )
        val snapshot = Json.parseToJsonElement(set.snapshotJson).jsonObject
        // 설정 변경·재시작 후에도 평가 언어는 저장 과제에 결합한다. 현재 언어로 옛 과제를 추정하지 않는다.
        val sourceOriginLanguage = storedLanguage(snapshot, "originLanguage")
        val sourceLearningLanguage = storedLanguage(snapshot, "learningLanguage")

        // 문항에 실제 사용한 이름이나 키가 있으면 해당 스냅샷 키워드를 먼저 고른다. 일치 항목이 없으면 전체를 복원한다.
        val selected = snapshot["selectedKeywords"] as? JsonArray ?: JsonArray(emptyList())
        val used =
            Json.parseToJsonElement(item.keywordsJson).jsonArray.map { it.jsonPrimitive.content.lowercase(Locale.ROOT) }
                .toSet()
        val filtered = if (used.isEmpty()) selected else JsonArray(
            selected.filter { keyword ->
                val value = keyword.jsonObject
                listOf("text", "key", "canonicalKey").any { field ->
                    (value[field] as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ROOT) in used
                }
            },
        )
        val relevant = if (filtered.isEmpty()) selected else filtered
        val canonical = relevant.map { value ->
            val keyword = value.jsonObject
            (keyword["canonicalKey"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                ?: keyword.getValue("text").jsonPrimitive.content.lowercase(Locale.ROOT)
        }

        // 평가에 보낼 과제와 입력을 한 번 조립하고, 성장 투영에도 같은 키워드 집합의 canonical 키를 반환한다.
        val request = buildJsonObject {
            put("requestId", requestId)
            put("context", "DAILY")
            put("writingType", set.writingType.name)
            put("originLanguage", sourceOriginLanguage)
            put("learningLanguage", sourceLearningLanguage)
            put("originSentence", item.originText)
            put("userAnswer", answer.text)
            put("difficulty", item.difficulty.name)
            put("keywords", relevant)
            put("focusMetrics", Json.parseToJsonElement(item.focusMetricsJson))
            put("learningProfileSummary", snapshot["learningProfile"] ?: JsonNull)
            put("taskType", JsonNull)
            put("translationSourceText", JsonNull)
            put("providedFacts", list(item.providedFactsJson))
            put("requiredIntents", list(item.requiredIntentsJson))
            put("responseConstraints", list(item.responseConstraintsJson))
        }
        return WritingEvaluationContext(
            requestId,
            request.toString(),
            sourceOriginLanguage,
            sourceLearningLanguage,
            learningDate,
            canonical,
        )
    }

    private fun storedLanguage(snapshot: JsonObject, key: String): String {
        val value = snapshot[key] as? JsonPrimitive
        if (value == null || !value.isString || value.content.isBlank() || value.content.equals("UNKNOWN", true)) {
            throw WritingEvaluationContextException("WRITING_EVALUATION_LANGUAGE_UNKNOWN")
        }
        return value.content
    }

    private fun list(json: String?): JsonArray =
        json?.let { Json.parseToJsonElement(it).jsonArray } ?: JsonArray(emptyList())
}
