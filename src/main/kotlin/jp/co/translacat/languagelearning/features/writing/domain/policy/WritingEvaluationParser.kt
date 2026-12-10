package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.*

internal class WritingEvaluationProtocolException(val code: String, val validationPath: String = "output") :
    RuntimeException(code)
internal data class WritingEvaluationResult(val scores: WritingScores, val payload: JsonObject)

/** Python AiWritingEvaluationPayload의 필수 필드와 범위를 업무 경계에서 검사한다. */
internal object WritingEvaluationParser {
    private val scoreKeys = setOf("meaning", "grammar", "vocabulary", "naturalness", "expression")
    private val rootKeys =
        setOf("scores", "strengths", "weaknesses", "corrections", "recommendedAnswers", "explanation", "profileSignals")
    private val signalKeys = setOf(
        "strengthTags", "weaknessTags", "grammarPatterns", "vocabularyPatterns",
        "naturalnessPatterns", "expressionPatterns", "meaningPatterns", "recommendedFocus",
    )

    /** 공급자 응답의 점수·교정·설명과 성장 신호를 검사해 정수 점수와 원래 JSON을 반환한다. 오류에는 검사한 필드 경로를 넣는다. */
    fun parse(output: JsonElement): WritingEvaluationResult {
        // 원문 대신 검사 중인 고정 필드 경로만 보존해 Provider 계약 실패를 진단한다.
        var path = "output"
        try {
            val root = output as? JsonObject ?: invalid()
            require(root.keys.all { it in rootKeys })
            path = "scores"
            val values = requiredObject(root, "scores", scoreKeys)
            require(values.keys == scoreKeys)
            val raw = WritingRawScores(
                number(values, "meaning"),
                number(values, "grammar"),
                number(values, "vocabulary"),
                number(values, "naturalness"),
                number(values, "expression"),
            )

            // 수치 계약을 통과한 뒤 화면에 노출할 강점·약점·교정을 검증한다. 실패 위치에 본문 대신 배열 경로를 남긴다.
            path = "strengths"
            array(root, "strengths", 20).forEachIndexed { index, value ->
                path = "strengths[$index]"
                bilingual(value, 4000)
            }
            path = "weaknesses"
            array(root, "weaknesses", 20).forEachIndexed { index, value ->
                path = "weaknesses[$index]"
                bilingual(value, 4000)
            }
            path = "corrections"
            array(root, "corrections", 30).forEachIndexed { index, element ->
                path = "corrections[$index]"
                val correction = element as? JsonObject ?: invalid()
                require(correction.keys == setOf("original", "corrected", "category", "explanation"))
                path = "corrections[$index].original"
                string(correction, "original", 1000)
                path = "corrections[$index].corrected"
                string(correction, "corrected", 1000)
                path = "corrections[$index].category"
                string(correction, "category", 100)
                path = "corrections[$index].explanation"
                bilingual(correction.getValue("explanation"), 4000)
            }

            // 추천 문안과 이중 언어 설명을 확인한 뒤 누적 학습 신호의 구조를 검증한다.
            path = "recommendedAnswers"
            val recommended = array(root, "recommendedAnswers", 3, required = true)
            require(recommended.size >= 2)
            recommended.forEach { require(it is JsonPrimitive && it.isString) }
            path = "explanation"
            bilingual(root["explanation"] ?: invalid(), 4000)
            path = "profileSignals"
            val signals = requiredObject(root, "profileSignals", signalKeys)
            signalKeys.forEach { key ->
                path = "profileSignals.$key"
                array(signals, key, 30).forEach {
                    require(it is JsonPrimitive && it.isString)
                }
            }

            // 모든 부가 자료가 유효할 때만 점수를 산출해 후속 저장에 같은 응답 전체를 제공한다.
            return WritingEvaluationResult(WritingScoring.score(raw), root)
        } catch (_: Exception) {
            throw WritingEvaluationProtocolException("WRITING_EVALUATION_SCHEMA_INVALID", path)
        }
    }

    private fun requiredObject(parent: JsonObject, key: String, allowed: Set<String>): JsonObject {
        val value = parent[key] as? JsonObject ?: invalid()
        require(value.keys.all { it in allowed })
        return value
    }

    private fun number(parent: JsonObject, key: String): Double {
        val value = parent[key] as? JsonPrimitive ?: invalid()
        require(!value.isString)
        return value.doubleOrNull ?: invalid()
    }

    private fun string(parent: JsonObject, key: String, maximum: Int): String {
        val value = parent[key] as? JsonPrimitive ?: invalid()
        require(value.isString)
        return value.content.trim().also { require(it.isNotEmpty() && it.length <= maximum) }
    }

    private fun bilingual(value: JsonElement, maximum: Int) {
        val obj = value as? JsonObject ?: invalid()
        require(obj.keys == setOf("originText", "learningText"))
        string(obj, "originText", maximum)
        string(obj, "learningText", maximum)
    }

    private fun array(parent: JsonObject, key: String, maximum: Int, required: Boolean = false): JsonArray {
        if (!required && key !in parent) return JsonArray(emptyList())
        val values = parent[key] as? JsonArray ?: invalid()
        require(values.size <= maximum)
        return values
    }

    private fun invalid(): Nothing = throw WritingEvaluationProtocolException("WRITING_EVALUATION_SCHEMA_INVALID")
}
