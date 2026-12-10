package jp.co.translacat.languagelearning.features.keyword.application

import jp.co.translacat.languagelearning.features.keyword.domain.model.*
import jp.co.translacat.languagelearning.features.keyword.domain.policy.KeywordDisplayPolicy
import jp.co.translacat.languagelearning.features.keyword.domain.policy.KeywordPolicy
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import java.time.LocalDate

/** 카탈로그/예약 상태의 유일한 쓰기 경로다. 숙련도 점수와 선택 횟수는 여기서 변경하지 않는다. */
internal class DefaultKeywordOperations(
    private val work: KeywordUnitOfWork,
    private val dates: KeywordLearningDate,
    private val languagePair: suspend (Long) -> ConfiguredLanguagePair? = { null },
) : KeywordOperations {
    /**
     * 시스템 카탈로그의 활성 키워드와 사용자의 커스텀 키워드를 표시용 목록으로 읽는다.
     * 학습일 기준으로 반영 가능한 예약을 먼저 저장한다. 학습 표시 모드에만 활성 언어쌍을 사용한다.
     */
    override suspend fun list(userId: Long, started: Boolean, locale: String?): KeywordList {
        requireUser(userId)
        val today = dates.today(userId)
        // learning 표시는 UI 로케일이 아니라 활성 학습 설정의 언어쌍으로 결정한다.
        val languages = if (locale?.trim()?.equals("learning", ignoreCase = true) == true) languagePair(userId) else null
        return work.execute(userId) {
            // 오늘부터 반영되는 선택을 먼저 확정하고, 같은 카탈로그에서 로케일 표시와 사용자 선택을 조합한다.
            val catalog = system.findAll()
            val selectionsById = promoteSelections(userId, today, !started).associateBy { it.systemKeywordId }
            val display = KeywordDisplayPolicy.resolve(
                locales.findAll(), locale, languages?.originLanguage, languages?.learningLanguage, catalog,
            )
            val customRows = promoteCustom(userId, today, !started)
            KeywordList(
                catalog.filter { it.active }.map { keyword ->
                    val selection = selectionsById[keyword.id]
                    keyword.view(
                        catalog, selection?.desiredActive ?: false, selection?.pendingEffectiveDate,
                        display[keyword.id],
                    )
                },
                customRows.map { it.view(catalog) },
            )
        }
    }

    /**
     * 사용자 키워드를 만들고 반영 예정일을 반환한다. 이미 학습을 시작했으면 정책에 따라 현재 적용을 예약으로 남긴다.
     * 동일 사용자 내 같은 유형과 정규화 텍스트, 잘못된 부모 관계는 저장 전에 거절한다.
     */
    override suspend fun createCustom(userId: Long, started: Boolean, change: KeywordChange): KeywordView {
        requireUser(userId)
        KeywordPolicy.validate(change.text, change.type)
        val today = dates.today(userId)
        return work.execute(userId) {
            val catalog = system.findAll()
            val normalized = KeywordPolicy.normalize(change.text)
            val type = checkNotNull(change.type)
            validateCustomDuplicate(custom.findForUser(userId), null, normalized, type)
            val parent = parent(catalog, change.parentKeywordId)
            KeywordPolicy.hierarchy(type, parent, system = false)

            // 입력과 부모 조건을 확인한 뒤 반영일을 결정한다. 이미 효력이 시작됐으면 반환 전에 활성값으로 승격한다.
            val effective = KeywordPolicy.effectiveDate(today, started)
            val value = CustomKeyword(
                userId = userId, text = KeywordPolicy.trim(checkNotNull(change.text)), normalizedText = normalized,
                type = type, canonicalKey = KeywordPolicy.canonical(change.canonicalKey, normalized),
                parentSystemKeywordId = parent?.id, active = false, availableFrom = effective,
                pendingActive = true, pendingEffectiveDate = effective,
            ).promote(today)
            custom.save(value, userId, nowUtc).view(catalog)
        }
    }

    /**
     * 사용자에게 속한 커스텀 키워드를 현재 예약 의도와 요청값으로 수정한다.
     * 기존 PATCH의 부모 생략은 null로 해석한다. 유효한 변경만 반영일을 예약하고 표시용 값을 반환한다.
     */
    override suspend fun updateCustom(
        userId: Long, started: Boolean, keywordId: Long, change: KeywordChange,
    ): KeywordView {
        requireUser(userId)
        val today = dates.today(userId)
        return work.execute(userId) {
            val all = custom.findForUser(userId)
            val original = all.firstOrNull { it.id == keywordId } ?: throw KeywordPolicy.notFound()

            // 기존 예약이 오늘 발효됐는지 반영한 뒤 생략된 텍스트와 유형을 채운다. 그 결과를 기준으로 중복을 검사한다.
            val keyword = original.promote(today)
            val text = change.text ?: keyword.desiredText
            val type = change.type ?: keyword.desiredType
            KeywordPolicy.validate(text, type)
            val normalized = KeywordPolicy.normalize(text)
            validateCustomDuplicate(all, keywordId, normalized, type)
            val catalog = system.findAll()
            // 기존 PATCH도 부모 필드가 없으면 null로 처리한다. 보존으로 바꾸지 않는다.
            val parent = parent(catalog, change.parentKeywordId)
            KeywordPolicy.hierarchy(type, parent, system = false)

            // 정규화와 계층 검사를 통과한 변경만 반영일에 맞춰 등록한다.
            val value = keyword.schedule(
                KeywordPolicy.trim(text), normalized, type,
                KeywordPolicy.canonical(change.canonicalKey, keyword.desiredCanonicalKey ?: normalized),
                parent?.id, change.active, KeywordPolicy.effectiveDate(today, started),
            ).promote(today)
            custom.save(value, userId, nowUtc).view(catalog)
        }
    }

    /**
     * 사용자가 소유한 키워드를 비활성화한다. 사용자의 학습 상태에 따라 바로 반영하거나 이후로 예약한다.
     */
    override suspend fun deleteCustom(userId: Long, started: Boolean, keywordId: Long) {
        requireUser(userId)
        val today = dates.today(userId)
        work.execute(userId) {
            val keyword = (custom.findForUser(userId).firstOrNull { it.id == keywordId }
                ?: throw KeywordPolicy.notFound()).promote(today)
            // 원본 deactivate는 텍스트/유형은 활성값, 부모는 예약 의도를 사용한다.
            val value = keyword.schedule(
                keyword.text, keyword.normalizedText, keyword.type, keyword.canonicalKey,
                keyword.desiredParentSystemKeywordId, false, KeywordPolicy.effectiveDate(today, started),
            ).promote(today)
            custom.save(value, userId, nowUtc)
        }
    }

    /**
     * 활성 시스템 키워드에 대한 사용자의 선택 또는 해제를 저장하고 표시값을 반환한다.
     * 선택이 적용될 날짜는 해당 사용자의 학습 상태로 결정한다.
     */
    override suspend fun selectSystem(
        userId: Long,
        started: Boolean,
        keywordId: Long,
        selected: Boolean
    ): KeywordView {
        requireUser(userId)
        val today = dates.today(userId)
        return work.execute(userId) {
            val catalog = system.findAll()
            val keyword = catalog.firstOrNull { it.id == keywordId && it.active } ?: throw KeywordPolicy.notFound()
            val effective = KeywordPolicy.effectiveDate(today, started)

            // 기존 예약을 먼저 현재 날짜에 맞춘 뒤 새 선택 의도를 반영한다. 처음 선택하는 경우에만 기본 행을 사용한다.
            val selection = (selections.findForUser(userId).firstOrNull { it.systemKeywordId == keywordId }
                ?: SystemKeywordSelection(
                    userId = userId,
                    systemKeywordId = keywordId,
                    active = false,
                    availableFrom = effective,
                    pendingActive = true,
                    pendingEffectiveDate = effective,
                )).promote(today).copy(pendingActive = selected, pendingEffectiveDate = effective).promote(today)
            val saved = selections.save(selection, userId, nowUtc)
            keyword.view(catalog, saved.desiredActive, saved.pendingEffectiveDate)
        }
    }

    /**
     * 관리 화면에서 시스템 키워드 카탈로그 전체를 사용자 선택 없이 조회한다.
     */
    override suspend fun listSystem(): List<KeywordView> = work.execute(null) {
        val catalog = system.findAll()
        catalog.map { it.view(catalog) }
    }

    /**
     * 관리자가 등록한 공용 키워드를 검증하고 저장한다. 기존 카탈로그의 정규화 값, 유형과 부모 관계를 대조한다.
     */
    override suspend fun createSystem(actorId: Long, change: KeywordChange): KeywordView {
        requireUser(actorId)
        KeywordPolicy.validate(change.text, change.type)
        return work.execute(null) {
            val catalog = system.findAll()
            val normalized = KeywordPolicy.normalize(change.text)
            val type = checkNotNull(change.type)
            validateSystemDuplicate(catalog, null, normalized, type)
            val parent = parent(catalog, change.parentKeywordId)
            KeywordPolicy.hierarchy(type, parent, system = true)

            // 중복과 계층을 확인한 카탈로그를 기준으로 새 키워드의 정렬과 표시 정보를 구성한다.
            val value = SystemKeyword(
                text = KeywordPolicy.trim(checkNotNull(change.text)), normalizedText = normalized, type = type,
                canonicalKey = KeywordPolicy.canonical(change.canonicalKey, normalized), parentKeywordId = parent?.id,
                sortOrder = KeywordPolicy.sortOrder(change.sortOrder, 0),
            )
            system.save(value, actorId, nowUtc).view(catalog)
        }
    }

    /**
     * 공용 키워드의 속성과 활성 상태를 변경한다. 현재 자식 또는 사용자 참조를 무효로 만드는 변경은 거절한다.
     */
    override suspend fun updateSystem(actorId: Long, keywordId: Long, change: KeywordChange): KeywordView {
        requireUser(actorId)
        return work.execute(null) {
            val catalog = system.findAll()
            val keyword = catalog.firstOrNull { it.id == keywordId } ?: throw KeywordPolicy.notFound()
            val text = change.text ?: keyword.text
            val type = change.type ?: keyword.type
            KeywordPolicy.validate(text, type)
            val normalized = KeywordPolicy.normalize(text)
            validateSystemDuplicate(catalog, keywordId, normalized, type)
            val parent = parent(catalog, change.parentKeywordId)
            KeywordPolicy.hierarchy(type, parent, system = true, currentId = keywordId)

            // 대상 값 자체를 검증한 뒤, 현재 자식과 사용자 키워드가 변경 후에도 같은 부모를 참조할 수 있는지 확인한다.
            val customReference = custom.referencesParent(keywordId)
            val children = catalog.filter { it.parentKeywordId == keywordId }
            if (type != KeywordType.TOPIC && (children.isNotEmpty() || customReference))
                throw KeywordPolicy.invalidHierarchy()

            if (change.active == false && (children.any { it.active } || customReference))
                throw KeywordPolicy.invalidHierarchy()
            val value = keyword.copy(
                text = KeywordPolicy.trim(text), normalizedText = normalized, type = type,
                canonicalKey = KeywordPolicy.canonical(change.canonicalKey, keyword.canonicalKey ?: normalized),
                parentKeywordId = parent?.id, sortOrder = KeywordPolicy.sortOrder(change.sortOrder, keyword.sortOrder),
                active = change.active ?: keyword.active,
            )
            system.save(value, actorId, nowUtc).view(catalog)
        }
    }

    /**
     * 주어진 학습일에 적용되는 사용자·시스템 키워드를 선택 후보로 반환한다.
     * 반영 가능한 예약만 먼저 처리하며, 비활성 시스템 항목은 사용자가 선택한 상태여도 후보로 삼지 않는다.
     */
    override suspend fun candidates(userId: Long, started: Boolean, date: LocalDate): List<KeywordCandidate> {
        requireUser(userId)
        return work.execute(userId) {
            val catalog = system.findAll().associateBy { it.id }
            val customCandidates = promoteCustom(userId, date, !started).filter { it.active }.map {
                KeywordCandidate(
                    "CUSTOM:" + it.id, it.text, KeywordSource.CUSTOM, it.type, it.canonicalKey, it.availableFrom,
                )
            }

            // 시스템 선택의 효력에 더해 현재 카탈로그에서도 해당 항목이 활성인지 확인한다.
            val systemCandidates =
                promoteSelections(userId, date, !started).filter { it.active }.mapNotNull { selection ->
                    catalog[selection.systemKeywordId]?.takeIf { it.active }?.let {
                        KeywordCandidate(
                            "SYSTEM:" + it.id,
                            it.text,
                            KeywordSource.SYSTEM,
                            it.type,
                            it.canonicalKey,
                            selection.availableFrom,
                        )
                    }
                }
            customCandidates + systemCandidates
        }
    }

    // 사용자 소유 커스텀 키워드의 예약을 지정 날짜 기준으로 반영한다. 활성값이 바뀐 행만 저장한다.
    private fun KeywordTransaction.promoteCustom(userId: Long, date: LocalDate, immediately: Boolean) =
        custom.findForUser(userId).map { old ->
            val value = old.promote(date, immediately)
            if (value != old) custom.save(value, userId, nowUtc) else old
        }

    // 선택 예약의 효력을 날짜 또는 즉시 반영 조건으로 확인하고 달라진 행만 저장한다.
    private fun KeywordTransaction.promoteSelections(userId: Long, date: LocalDate, immediately: Boolean) =
        selections.findForUser(userId).map { old ->
            val value = old.promote(date, immediately)
            if (value != old) selections.save(value, userId, nowUtc) else old
        }

    // 부모가 명시된 경우 현재 카탈로그에서 찾아 반환한다. 없는 부모 ID는 계층 오류로 전달한다.
    private fun parent(catalog: List<SystemKeyword>, id: Long?): SystemKeyword? =
        if (id == null) null else catalog.firstOrNull { it.id == id } ?: throw KeywordPolicy.invalidHierarchy()

    // 수정 대상 자신을 제외하고 공용 카탈로그에 같은 정규화 텍스트와 유형이 있는지 확인한다.
    private fun validateSystemDuplicate(
        all: List<SystemKeyword>, excluded: Long?, normalized: String, type: KeywordType,
    ) {
        if (all.any { it.id != excluded && it.normalizedText == normalized && it.type == type })
            throw KeywordPolicy.duplicated()
    }

    // 현재 활성값과 다른 예약값이 있을 수 있어, 커스텀 키워드의 최종 희망 텍스트와 유형으로 중복을 검사한다.
    private fun validateCustomDuplicate(
        all: List<CustomKeyword>, excluded: Long?, normalized: String, type: KeywordType,
    ) {
        if (all.any { it.id != excluded && it.desiredNormalizedText == normalized && it.desiredType == type })
            throw KeywordPolicy.duplicated()
    }

    private fun requireUser(id: Long) {
        require(id > 0) { "사용자 ID는 양수여야 합니다." }
    }

    // 공용 키워드에 표시 로케일, 부모 표준 키와 사용자 선택 상태를 붙여 반환한다.
    private fun SystemKeyword.view(
        catalog: List<SystemKeyword>,
        selected: Boolean = false,
        pending: LocalDate? = null,
        display: KeywordDisplayName? = null,
    ) = KeywordView(
        id,
        text,
        display?.primary ?: text,
        display?.secondary,
        KeywordSource.SYSTEM,
        type,
        canonicalKey,
        parentKeywordId,
        catalog.firstOrNull { it.id == parentKeywordId }?.canonicalKey,
        sortOrder,
        active,
        selected,
        pending,
    )

    // 커스텀 키워드는 활성값과 다를 수 있는 최신 예약 의도와 반영 예정일을 화면에 전달한다.
    private fun CustomKeyword.view(catalog: List<SystemKeyword>) = KeywordView(
        id, desiredText, null, null, KeywordSource.CUSTOM, desiredType, desiredCanonicalKey,
        desiredParentSystemKeywordId, catalog.firstOrNull { it.id == desiredParentSystemKeywordId }?.canonicalKey,
        0, desiredActive, desiredActive, pendingEffectiveDate,
    )
}
