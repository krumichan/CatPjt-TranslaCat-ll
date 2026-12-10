package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.writing.domain.model.NewWritingItem
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingDifficulty
import jp.co.translacat.languagelearning.features.writing.domain.model.WritingSetStatus
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingItemRevision
import kotlinx.serialization.json.*
import java.time.Duration
import java.util.UUID
import kotlin.collections.ArrayDeque
import kotlin.collections.List
import kotlin.collections.all
import kotlin.collections.associateBy
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.filterNot
import kotlin.collections.forEach
import kotlin.collections.groupBy
import kotlin.collections.isNotEmpty
import kotlin.collections.map
import kotlin.collections.mapValues
import kotlin.collections.setOf
import kotlin.collections.sortedBy

/** 생성/모델 호출과 별도로 조건부 교체를 관리한다. 호출 중에는 DB 트랜잭션이 없다. */
internal class WritingRegenerationState(private val work: WritingSetUnitOfWork) {
    internal data class Target(
        val itemId: Long, val order: Int, val difficulty: WritingDifficulty, val revision: String,
    )

    internal data class Claim(val userId: Long, val setId: Long, val token: String, val targets: List<Target>)

    /** 재생성이 허용된 세트의 미답변 문항과 리비전을 고정한 뒤 10분 임대를 얻는다. 상태·횟수·임대 충돌은 예외다. */
    suspend fun claim(userId: Long, setId: Long, token: String = UUID.randomUUID().toString()): Claim {
        require(UUID.fromString(token).toString() == token)
        return work.write(userId) {
            // 해당 사용자의 세트 상태와 횟수를 먼저 확인해 허용되지 않는 작업은 문항 조회와 선점 전에 중단한다.
            val set = sets.findById(userId, setId) ?: error("WRITING_SET_NOT_FOUND")
            require(
                set.status == WritingSetStatus.READY || set.status == WritingSetStatus.COMPLETED,
            ) { "WRITING_SET_GENERATING" }
            require(set.regenerationCount < 3) { "WRITING_REGENERATION_LIMIT" }

            // 외부 생성 동안 동일 문항으로 남아 있는지 나중에 검증할 수 있도록 미답변 목록과 리비전을 고정한다.
            val targets = items.list(userId, setId).filterNot { items.hasAnswer(userId, it.id) }
                .map { Target(it.id, it.order, it.difficulty, WritingItemRevision.of(it)) }
            require(targets.isNotEmpty()) { "WRITING_NO_UNANSWERED_ITEM" }

            // 대상이 있을 때만 임대를 획득해 빈 재생성으로 다른 제출이 막히지 않도록 한다.
            check(sets.claimRegeneration(userId, setId, token, nowUtc, nowUtc.plus(Duration.ofMinutes(10)))) {
                "WRITING_REGENERATION_IN_PROGRESS"
            }
            Claim(userId, setId, token, targets)
        }
    }

    /**
     * 유효한 재생성 임대의 후보로 미답변 원래 슬롯을 교체하고 지문을 등록한다. 만료·교체된 임대는 false다.
     * 대상 변경이나 분포 오류는 트랜잭션 전체를 롤백한다.
     */
    suspend fun publish(claim: Claim, replacements: List<NewWritingItem>): Boolean = work.write(claim.userId) {
        val set = sets.findById(claim.userId, claim.setId) ?: return@write false
        // 토큰이 아직 같아도 만료된 생성 결과는 원래 문항·답변·횟수를 바꾸지 않는다.
        if (
            set.generationToken != claim.token
            || set.generationLeaseUntil?.isAfter(nowUtc) != true
            || set.status !in setOf(
                WritingSetStatus.READY,
                WritingSetStatus.COMPLETED,
            )
        )
            return@write false

        // 먼저 슬롯수와 난이도를 맞춘다. 교체할 모든 기존 문항의 소유·리비전·답안도 쓰기 전에 확인한다.
        require(replacements.size == claim.targets.size) { "WRITING_REGENERATION_COUNT" }
        val available =
            replacements.groupBy { it.difficulty }.mapValues { (_, values) -> ArrayDeque(values.sortedBy { it.order }) }
        val current = items.list(claim.userId, claim.setId).associateBy { it.id }
        val updates = claim.targets.sortedBy { it.order }.map { target ->
            val old = current[target.itemId]
            check(
                old != null
                    && old.order == target.order
                    && old.difficulty == target.difficulty
                    && WritingItemRevision.of(old) == target.revision
                    && !items.hasAnswer(claim.userId, target.itemId),
            ) {
                "WRITING_REGENERATION_CONFLICT"
            }
            val next = available[target.difficulty]?.removeFirstOrNull() ?: error("WRITING_REGENERATION_DISTRIBUTION")
            val indexed = next.copy(order = target.order)
            indexed.validateFor(set.writingType)
            target.itemId to indexed
        }
        require(available.values.all { it.isEmpty() }) { "WRITING_REGENERATION_DISTRIBUTION" }

        // 전부 검증한 뒤 새 본문과 지문을 함께 저장하고 마지막에만 임대를 성공으로 마친다.
        updates.forEach { (itemId, replacement) ->
            check(items.replace(claim.userId, itemId, replacement, nowUtc))
            val metadata = replacement.diversityMetadataJson?.let { Json.parseToJsonElement(it).jsonObject }
            if (metadata?.get("contentHash") != null) {
                val snapshot = Json.parseToJsonElement(set.snapshotJson) as? JsonObject
                val learningLanguage = snapshot?.get("learningLanguage")?.jsonPrimitive?.contentOrNull
                    ?: error("WRITING_LEARNING_LANGUAGE_MISSING")
                fingerprints.registerWriting(
                    claim.userId, itemId, learningLanguage,
                    replacement.originText, metadata, nowUtc,
                )
            }
        }

        check(sets.finishRegeneration(claim.userId, claim.setId, claim.token, true, nowUtc))
        true
    }

    suspend fun release(claim: Claim): Boolean = work.write(claim.userId) {
        sets.finishRegeneration(claim.userId, claim.setId, claim.token, false, nowUtc)
    }
}
