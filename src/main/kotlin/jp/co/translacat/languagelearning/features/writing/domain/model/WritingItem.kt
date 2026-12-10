package jp.co.translacat.languagelearning.features.writing.domain.model

internal enum class WritingDifficulty { REVIEW, NORMAL, CHALLENGE }

internal data class WritingItem(
    val id: Long,
    val setId: Long,
    val userId: Long,
    val order: Int,
    val difficulty: WritingDifficulty,
    val originText: String,
    val keywordsJson: String,
    val focusMetricsJson: String,
    val focusReason: String,
    val providedFactsJson: String?,
    val requiredIntentsJson: String?,
    val responseConstraintsJson: String?,
    val languageComplexityBand: Int? = null,
    val diversityMetadataJson: String? = null,
)

internal data class NewWritingItem(
    val order: Int,
    val difficulty: WritingDifficulty,
    val originText: String,
    val keywords: List<String>,
    val focusMetrics: List<String>,
    val focusReason: String,
    val providedFacts: List<String> = emptyList(),
    val requiredIntents: List<String> = emptyList(),
    val responseConstraints: List<String> = emptyList(),
    val languageComplexityBand: Int? = null,
    val diversityMetadataJson: String? = null,
) {
    /** 새 슬롯 문항을 저장하기 전에 본문·지표와 쓰기 유형별 안내, 난이도·지문 JSON 계약을 검증한다. */
    fun validateFor(type: WritingType) {
        // 공통 본문·지표를 먼저 검사해 슬롯과 내용이 유효할 때만 유형별 필드를 확인한다.
        require(
            order > 0
            && originText.isNotBlank()
            && originText.length <= 2000
            && focusReason.isNotBlank()
            && focusReason.length <= 1000
            && keywords.size <= 20
            && focusMetrics.size <= 5
            && focusMetrics.all { it in setOf("MEANING", "GRAMMAR", "VOCABULARY", "NATURALNESS", "EXPRESSION") },
        ) {
            "WRITING_ITEM_INVALID"
        }

        // 안내 항목의 형식은 공통으로 검사하지만 전체 안내는 가이드 쓰기에서만 요구한다.
        val guides = listOf(providedFacts, requiredIntents, responseConstraints)
        require(guides.all { it.size <= 12 }) { "WRITING_GUIDE_INVALID" }
        require(guides.flatten().none(String::isBlank)) { "WRITING_GUIDE_INVALID" }
        if (type == WritingType.GUIDED) require(guides.all(List<String>::isNotEmpty)) { "WRITING_GUIDE_MISSING" }
        else require(guides.all(List<String>::isEmpty)) { "WRITING_GUIDE_UNEXPECTED" }

        // 선택 필드를 저장할 때도 난이도 범위와 지문의 JSON 객체 형태는 후속 비교가 읽을 수 있어야 한다.
        require(languageComplexityBand == null || languageComplexityBand in 1..5) { "WRITING_BAND_INVALID" }
        if (diversityMetadataJson != null) {
            require(
                kotlinx.serialization.json.Json.parseToJsonElement(diversityMetadataJson) is
                    kotlinx.serialization.json.JsonObject,
            ) { "WRITING_DIVERSITY_METADATA_INVALID" }
        }
    }
}
