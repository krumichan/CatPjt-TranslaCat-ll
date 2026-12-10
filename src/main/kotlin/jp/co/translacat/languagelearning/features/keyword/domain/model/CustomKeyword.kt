package jp.co.translacat.languagelearning.features.keyword.domain.model

import java.time.LocalDate

/** 저장 상태와 예약 상태를 분리한다. 조회 화면은 desired 값, 문제 생성은 active 값을 사용한다. */
internal data class CustomKeyword(
    val id: Long = 0,
    val userId: Long,
    val text: String,
    val normalizedText: String,
    val type: KeywordType,
    val canonicalKey: String?,
    val parentSystemKeywordId: Long?,
    val active: Boolean,
    val availableFrom: LocalDate,
    val pendingText: String? = null,
    val pendingNormalizedText: String? = null,
    val pendingType: KeywordType? = null,
    val pendingCanonicalKey: String? = null,
    val pendingParentSystemKeywordId: Long? = null,
    val pendingParentChanged: Boolean = false,
    val pendingActive: Boolean? = null,
    val pendingEffectiveDate: LocalDate? = null,
) {
    val desiredText: String get() = pendingText ?: text
    val desiredNormalizedText: String get() = pendingNormalizedText ?: normalizedText
    val desiredType: KeywordType get() = pendingType ?: type
    val desiredCanonicalKey: String? get() = pendingCanonicalKey ?: canonicalKey
    val desiredActive: Boolean get() = pendingActive ?: active
    val desiredParentSystemKeywordId: Long?
        get() = if (pendingParentChanged) pendingParentSystemKeywordId else parentSystemKeywordId

    /** 적용일이 된 예약을 활성값에 복사한다. 최초 학습 전 등 호출자가 즉시 적용을 지정하면 날짜 검사를 건너뛴다. */
    fun promote(date: LocalDate, immediately: Boolean = false): CustomKeyword {
        val effective = pendingEffectiveDate ?: return this
        if (!immediately && effective.isAfter(date)) return this

        // 부모 연결을 명시적으로 지운 예약까지 반영한 뒤 예약 플래그를 비워 다음 조회에서 재적용되지 않게 한다.
        return copy(
            text = desiredText,
            normalizedText = desiredNormalizedText,
            type = desiredType,
            canonicalKey = desiredCanonicalKey,
            parentSystemKeywordId = desiredParentSystemKeywordId,
            active = desiredActive,
            pendingText = null,
            pendingNormalizedText = null,
            pendingType = null,
            pendingCanonicalKey = null,
            pendingParentSystemKeywordId = null,
            pendingParentChanged = false,
            pendingActive = null,
            pendingEffectiveDate = null,
        )
    }

    fun schedule(
        text: String, normalizedText: String, type: KeywordType, canonicalKey: String?,
        parentSystemKeywordId: Long?, active: Boolean?, effectiveDate: LocalDate,
    ): CustomKeyword = copy(
        pendingText = text,
        pendingNormalizedText = normalizedText,
        pendingType = type,
        pendingCanonicalKey = canonicalKey,
        pendingParentSystemKeywordId = parentSystemKeywordId,
        pendingParentChanged = true,
        pendingActive = active ?: desiredActive,
        pendingEffectiveDate = effectiveDate,
    )
}
