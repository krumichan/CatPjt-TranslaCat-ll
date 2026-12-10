package jp.co.translacat.languagelearning.features.writing.domain.policy

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 확정 난이도 거부를 다음 생성에 반영한다. 번역 작문은 남은 기존 시도에서 새 검증을 반영할 수 있다. */
internal class WritingDifficultyRecovery(
    private val targetBand: Int,
    private val useRemainingRounds: Boolean = false,
) {
    init {
        require(targetBand in 1..5)
    }

    private val observed = mutableMapOf<Int, Int>()
    private var appliedObservations: Map<Int, Int> = emptyMap()
    private var lastObservedAttempt = 0
    var direction: String? = null
        private set

    /** 최종 검증에서 단일 난이도와 불일치가 확정된 후보만 방향 계산에 사용한다. */
    fun record(estimatedBand: Int?, difficultyStatus: String, reason: String, attempt: Int): Boolean {
        if (reason != "VERIFIED_BAND_MISMATCH" || difficultyStatus != "ASSESSED" ||
            estimatedBand == null || estimatedBand !in 1..5 || estimatedBand == targetBand
        ) return false
        observed[estimatedBand] = (observed[estimatedBand] ?: 0) + 1
        lastObservedAttempt = attempt
        return true
    }

    /** 이번 라운드에서 갱신된 같은 방향의 확정 거부가 두 건 이상이면 다음 생성에 적용한다. 예산과 상반된 증거도 확인한다. */
    fun selectAfterRound(attempt: Int, attemptLimit: Int): Boolean {
        if (
            (!useRemainingRounds && direction != null)
            || attempt >= attemptLimit
            || lastObservedAttempt != attempt
        ) {
            return false
        }

        // 기회가 남아 있는지 먼저 확인해야 유효한 수치라도 마지막 시도 이후에 불필요한 방향을 만들지 않는다.
        val lower = observed.filterKeys { it < targetBand }.values.sum()
        val higher = observed.filterKeys { it > targetBand }.values.sum()
        val selected = when {
            lower >= 2 && higher == 0 -> "INCREASE_PRODUCTION_DEMAND"
            higher >= 2 && lower == 0 -> "DECREASE_PRODUCTION_DEMAND"
            else -> null
        }
        if (selected == null) {
            // 번역 재시도 중 반대 판정이 섞이면 이전 방향을 끄고 다음 blueprint의 목표 제약을 사용한다.
            if (useRemainingRounds && lower > 0 && higher > 0) {
                direction = null
                appliedObservations = emptyMap()
                observed.clear()
            }
            return false
        }

        // 선택의 근거를 복사한 뒤 번역의 새 라운드에 쓸 관측만 비워 이전 방향과 새로운 증거를 구분한다.
        direction = selected
        appliedObservations = observed.toMap()
        if (useRemainingRounds) observed.clear()
        return true
    }

    /** 정해진 보정 방향과 난이도별 집계를 프롬프트에 전달한다. 아직 방향을 고르지 못했으면 null이다. */
    fun payload(): JsonObject? {
        val selected = direction ?: return null

        // 적용된 관측만 밴드 순서로 직렬화해 이후 라운드의 변경과 무관한 근거를 전달한다.
        return buildJsonObject {
            put(
                "policyVersion",
                if (useRemainingRounds) "writing-translation-difficulty-control-v2" else "writing-difficulty-control-v1"
            )
            put("direction", selected)
            put("targetBand", targetBand)
            put(
                "observedBandCounts",
                buildJsonObject {
                    for ((band, count) in appliedObservations.toSortedMap()) put(band.toString(), count)
                },
            )
            put("additionalGenerationRounds", 1)
            put(
                "instruction",
                "Use the selected productionBlueprint to change the ACTUAL meaning demands, " +
                    "not the band label, focusReason, sentence padding or specialist vocabulary. " +
                    if (useRemainingRounds) "Apply this correction to the next candidates." else
                        "This is the final targeted generation round.",
            )
        }
    }
}
