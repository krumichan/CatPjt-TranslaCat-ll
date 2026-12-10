package jp.co.translacat.languagelearning.features.writing.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.writing.domain.model.*
import kotlinx.serialization.json.*
import java.time.Duration
import java.time.ZoneOffset
import java.util.*

/** AI HTTP 호출은 이 유스케이스의 짧은 DB 트랜잭션 밖에서 수행한다. */
internal class WritingGenerationState(
    private val work: WritingSetUnitOfWork,
    private val publication: AutoPracticePublication? = null,
) {
    private val generationLease = Duration.ofMinutes(20) // 기존 BE generation lease

    internal data class GenerationClaim(val order: Int, val token: String)

    suspend fun recoverable(limit: Int = 20): List<WritingGenerationJob> = work.read {
        sets.recoverable(nowUtc, limit)
    }

    /** 스냅샷 언어쌍·학습일·쓰기 유형으로 사용자의 기존 세트를 돌려주며 없으면 제공한 입력을 고정해 생성한다. */
    suspend fun getOrCreate(seed: NewWritingSet): WritingSet {
        // 기존 snapshot만 반환한다. 같은 날짜/유형의 재요청은 신규 입력으로 덮어쓰지 않는다.
        val snapshot = Json.parseToJsonElement(seed.snapshotJson) as? JsonObject
        fun language(name: String) = (snapshot?.get(name) as? JsonPrimitive)?.takeIf { it.isString }
            ?.content?.takeIf { it.trim().length in 2..20 }
        val origin = language("originLanguage")
        val learning = language("learningLanguage")

        // 스냅샷의 언어를 먼저 해석한 뒤 같은 잠금 범위 안에서 조회와 최초 생성을 결정한다.
        return work.write(seed.userId) {
            val sourceSets = if (origin != null && learning != null) sets.scoped(origin, learning)
            else sets.scoped(null, null)
            sourceSets.find(seed.userId, seed.learningDate, seed.writingType) ?: sourceSets.create(seed, nowUtc)
        }
    }

    suspend fun claim(userId: Long, setId: Long, token: String = UUID.randomUUID().toString()): String? {
        return claimNext(userId, setId, token)?.token
    }

    /** 현재 생성 세트의 다음 빈 순번에 임대를 건다. 비어 있는 슬롯이 없으면 준비 완료를 표시하고 null을 반환한다. */
    suspend fun claimNext(userId: Long, setId: Long, token: String = UUID.randomUUID().toString()): GenerationClaim? {
        require(token.length == 36 && runCatching { UUID.fromString(token) }.isSuccess)
        return work.write(userId) {
            val set = sets.findById(userId, setId) ?: return@write null
            if (set.status != WritingSetStatus.GENERATING) return@write null

            // 현 상태의 첫 누락 순번부터 찾아야 진행 중 응답과 중단 후 재실행이 같은 슬롯 규칙을 따른다.
            val order = items.firstMissingOrder(userId, setId, set.sentenceCount)
            if (order > set.sentenceCount) {
                sets.markReady(userId, setId, set.generationToken, nowUtc)
                return@write null
            }

            // 빈 슬롯을 찾은 뒤에만 임대를 얻는다. 이미 선점된 요청은 외부 생성을 시작할 권리가 없다.
            if (sets.claimGeneration(userId, setId, token, nowUtc, nowUtc.plus(generationLease)))
                GenerationClaim(order, token) else null
        }
    }

    /**
     * 검증된 문항을 현재 임대의 첫 빈 슬롯에 저장해 게시한다. 임대가 교체·만료되거나 슬롯이 바뀌면 false다.
     * 문항·지문 및 임대 종료는 같은 쓰기 작업에서 처리한다.
     */
    suspend fun publishItem(
        userId: Long,
        setId: Long,
        claim: GenerationClaim,
        item: NewWritingItem,
        promptVersion: String,
    ): Boolean {
        require(promptVersion.length <= 100)
        return work.write(userId) {
            val set = sets.findById(userId, setId) ?: return@write false
            // 재획득 전이라도 만료된 lease의 늦은 응답은 새 문항을 게시할 권한이 없다.
            if (
                set.status != WritingSetStatus.GENERATING
                || set.generationToken != claim.token
                || set.generationLeaseUntil?.isAfter(nowUtc) != true
                || claim.order != item.order
                || items.firstMissingOrder(userId, setId, set.sentenceCount) != claim.order
            ) return@write false

            // 현재 소유권을 확인한 뒤 검증된 문항을 넣고, 자동 학습 게시 및 지문 등록에 새 문항 ID를 사용한다.
            item.validateFor(set.writingType)
            val itemId = items.insert(userId, setId, item, nowUtc)
            set.snapshotJson.autoPracticeReference()?.let { publication?.markPlayable(userId, it) }
            val metadata = item.diversityMetadataJson?.let { Json.parseToJsonElement(it).jsonObject }
            if (metadata?.get("contentHash") != null) {
                val snapshot = Json.parseToJsonElement(set.snapshotJson) as? JsonObject
                val learningLanguage = snapshot?.get("learningLanguage")?.jsonPrimitive?.contentOrNull
                    ?: error("WRITING_LEARNING_LANGUAGE_MISSING")
                fingerprints.registerWriting(userId, itemId, learningLanguage, item.originText, metadata, nowUtc)
            }

            // 저장을 마친 후 임대를 해제하고 마지막 슬롯을 채운 경우에만 세트를 준비 완료로 바꾼다.
            check(sets.releaseGeneration(userId, setId, claim.token, promptVersion, nowUtc))
            if (items.firstMissingOrder(userId, setId, set.sentenceCount) > set.sentenceCount)
                check(sets.markReady(userId, setId, null, nowUtc))
            true
        }
    }

    /** 사용자의 실패·부분 생성 세트를 다시 준비한다. 빈 슬롯이 없으면 완료 상태로 전환하고 존재하지 않는 세트는 null이다. */
    suspend fun retry(userId: Long, setId: Long): WritingSet? = work.write(userId) {
        val existing = sets.findById(userId, setId) ?: return@write null

        // 자동 학습으로 배정된 세트는 재시작하기 전에 게시 일자를 조회해 노출 조건을 적용한다.
        existing.snapshotJson.autoPracticeReference()?.let {
            publication?.openedDate(userId, it, nowUtc.toInstant(ZoneOffset.UTC))
        }

        // 복구 상태를 한정한다. 문항이 전부 있으면 다시 모델 작업을 만들지 않고 저장된 결과를 준비 완료로 전환한다.
        if (existing.status == WritingSetStatus.PARTIAL || existing.status == WritingSetStatus.FAILED) {
            if (items.firstMissingOrder(userId, setId, existing.sentenceCount) > existing.sentenceCount)
                sets.markReady(userId, setId, null, nowUtc)
            else sets.restartGeneration(userId, setId, nowUtc)
        }

        sets.findById(userId, setId)
    }

    suspend fun fail(userId: Long, setId: Long, token: String, failureCode: String): Boolean {
        require(Regex("[A-Z][A-Z0-9_]{0,79}").matches(failureCode))
        return work.write(userId) {
            // 만료 작업의 실패도 재시작 가능한 현재 상태를 덮어쓰지 않는다.
            val set = sets.findById(userId, setId) ?: return@write false
            if (set.generationLeaseUntil?.isAfter(nowUtc) != true) return@write false
            sets.failGeneration(userId, setId, token, failureCode, items.count(userId, setId) > 0, nowUtc)
        }
    }

    suspend fun find(userId: Long, setId: Long): WritingSet? = work.read { sets.findById(userId, setId) }

    /** 利用者が未公開セットの再生成を直接起動することを防ぐ。 */
    suspend fun requireOpen(userId: Long, setId: Long) {
        work.read {
            sets.findById(userId, setId)?.snapshotJson?.autoPracticeReference()?.let {
                publication?.openedDate(userId, it, nowUtc.toInstant(ZoneOffset.UTC))
            }
        }
    }
}
