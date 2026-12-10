package jp.co.translacat.languagelearning.features.writing.domain.policy

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.floor

internal data class WritingRawScores(
    val meaning: Double,
    val grammar: Double,
    val vocabulary: Double,
    val naturalness: Double,
    val expression: Double,
) {
    init {
        require(listOf(meaning, grammar, vocabulary, naturalness, expression).all { it.isFinite() && it in 0.0..100.0 })
    }
}

internal data class WritingScores(
    val overall: Int,
    val meaning: Int,
    val grammar: Int,
    val vocabulary: Int,
    val naturalness: Int,
    val expression: Int,
)

/** Python writing.policy의 Decimal(str(value)), ROUND_HALF_UP와 의미 cap을 보존한다. */
internal object WritingScoring {
    const val rubricVersion = "writing-evaluation-rubric"
    const val policyVersion = "writing-scoring-policy"

    /** 다섯 세부 점수에서 가중 종합 점수와 개별 정수 점수를 계산한다. 원래 의미 점수에 따라 종합 상한을 제한한다. */
    fun score(raw: WritingRawScores): WritingScores {
        // 기존 소수 가중치를 정확한 십진수로 합산한 뒤 한 번만 HALF_UP으로 반올림한다.
        val weighted = listOf(
            raw.meaning to "0.30",
            raw.grammar to "0.25",
            raw.vocabulary to "0.15",
            raw.naturalness to "0.20",
            raw.expression to "0.10",
        ).fold(BigDecimal.ZERO) { sum, (value, weight) ->
            sum + BigDecimal.valueOf(value) * BigDecimal(weight)
        }
        val unbounded = weighted.setScale(0, RoundingMode.HALF_UP).toInt()

        // 의미의 상한은 반올림한 개별 표시 점수보다 앞선 원시값으로 선택한다.
        val cap = when {
            raw.meaning <= 29 -> 49
            raw.meaning <= 49 -> 69
            else -> 100
        }

        fun rounded(value: Double): Int = floor(value + 0.5).toInt().coerceIn(0, 100)

        // 상한은 가중 종합 점수에만 적용하고 세부 점수는 기존 개별 반올림을 사용한다.
        return WritingScores(
            unbounded.coerceAtMost(cap),
            rounded(raw.meaning),
            rounded(raw.grammar),
            rounded(raw.vocabulary),
            rounded(raw.naturalness),
            rounded(raw.expression),
        )
    }
}
