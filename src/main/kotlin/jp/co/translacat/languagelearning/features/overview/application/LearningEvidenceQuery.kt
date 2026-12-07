package jp.co.translacat.languagelearning.features.overview.application

import jp.co.translacat.languagelearning.features.growth.application.GrowthUnitOfWork
import jp.co.translacat.languagelearning.features.growth.domain.model.*
import jp.co.translacat.languagelearning.features.growth.domain.policy.GrowthPolicy
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Base64

/** 조회 기간은 필터이며 평가 주기가 아니다. 이 경계는 저장소 읽기만 사용한다. */
internal class LearningEvidenceQuery(private val work: GrowthUnitOfWork) {
    /** 인증 사용자의 저장된 학습 근거를 조회 조건에 따라 한 페이지 반환한다. 유효하지 않은 날짜·필터와 다른 조회의 커서를 거절하며 평가·생성 상태를 바꾸지 않는다. */
    suspend fun execute(
        userId: Long, source: String?, language: String?, from: LocalDate, to: LocalDate,
        kind: String?, policy: String?, cursor: String?, limit: Int,
    ): JsonObject {
        // 소유자·필터·기술적 상한을 먼저 확정한다. 알 수 없는 정책을 legacy로 바꾸지 않는다.
        val selectedSource = source?.takeUnless { it == "ALL" }
        if (
            userId <= 0 ||
            selectedSource != null && selectedSource !in GrowthPolicy.sources ||
            language != null && !Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*").matches(language) ||
            language != null && language.length > 20 || limit !in 1..50 ||
            ChronoUnit.DAYS.between(from, to) !in 0..365 ||
            kind != null && kind !in setOf("SCORED_EVALUATION", "SESSION_COACHING", "UNKNOWN") ||
            policy != null && (policy.isBlank() || policy.length > 100)
        ) invalid()

        // 유효한 소유자와 필터를 확정한 뒤 그 조합에 커서를 묶어, 다른 소유자의 페이지나 다른 필터 결과를 이어 붙이지 않는다.
        val scope = listOf(userId.toString(), selectedSource, language, from.toString(), to.toString(), kind, policy)
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(JsonArray(scope.map { it?.let(::JsonPrimitive) ?: JsonNull }).toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val after = cursor?.let { decodeCursor(it, fingerprint) }

        // 한 읽기 트랜잭션 안에서 원본 행을 조회한다. 사용자 설정/모델/worker는 호출하지 않는다.
        val rows = work.read {
            requireActiveIfPresent(userId)
            records.learningEvidence(
                LearningEvidenceFilter(userId, selectedSource, language, from, to, kind, policy, after, limit + 1),
            )
        }

        // 페이지 크기보다 한 행 더 읽어 다음 페이지가 있는지 판단하되, 커서는 실제 응답의 마지막 행에서 만든다.
        val page = rows.take(limit)
        return buildJsonObject {
            put("items", JsonArray(page.map(::view)))
            put("nextCursor", if (rows.size > limit) JsonPrimitive(encodeCursor(page.last(), fingerprint)) else JsonNull)
        }
    }

    /** 저장 행을 목록의 공개 요약으로 변환한다. 확인할 수 없는 언어·정책·결과 항목은 제한으로 표시하며 상세 접근 여부는 이후 상세 조회에서 확인한다. */
    private fun view(row: LearningEvidenceRecord): JsonObject = buildJsonObject {
        val limitations = buildList {
            if (row.learningLanguage == null || row.originLanguage == null) add("LANGUAGE_UNKNOWN")
            if (row.policyVersion == null) add("POLICY_UNKNOWN")
            if (row.resultKind == "UNKNOWN") add("RESULT_KIND_UNKNOWN")
            if (row.resultStatus == null) add("RESULT_STATUS_UNKNOWN")
        }

        // 누락 상태를 확정한 다음 기존 상세 경로와 같은 식별자 규칙을 적용한다.
        val publicId = if (row.source == "LEVEL_TEST") row.id else LearningPublicId.encode(row.id)
        put("activityId", "${row.source}:$publicId")
        put("source", row.source)
        put("learningDate", row.learningDate.toString())
        put("learningLanguage", row.learningLanguage?.let(::JsonPrimitive) ?: JsonNull)
        put("originLanguage", row.originLanguage?.let(::JsonPrimitive) ?: JsonNull)
        put("title", row.title)
        put("resultKind", row.resultKind)
        put("policyVersion", row.policyVersion?.let(::JsonPrimitive) ?: JsonNull)
        put("status", row.status)
        put("resultStatus", row.resultStatus?.let(::JsonPrimitive) ?: JsonNull)
        put("availability", if (limitations.isEmpty()) "AVAILABLE" else "LIMITED")
        put("limitations", JsonArray(limitations.map(::JsonPrimitive)))
        // 연결은 기존 상세 조회에서 현재 소유권·삭제·복습 가능 상태를 다시 확인한다.
        put("detailAvailable", true)
    }

    private fun encodeCursor(row: LearningEvidenceRecord, scope: String): String = Base64.getUrlEncoder()
        .withoutPadding().encodeToString("${row.learningDate}|${row.source}|${row.id}|$scope".toByteArray())

    /** 길이가 제한된 페이지 커서를 해석한다. 현재 조회 범위, 지원되는 출처 및 날짜·양수 ID가 모두 맞아야 이어서 조회할 수 있다. */
    private fun decodeCursor(raw: String, scope: String): LearningEvidenceCursor {
        if (raw.length > 256) invalid()
        return try {
            val parts = String(Base64.getUrlDecoder().decode(raw), Charsets.UTF_8).split('|')
            if (parts.size != 4 || parts[3] != scope || parts[1] !in GrowthPolicy.sources) invalid()
            // 필드 구성이 현재 응답 범위에 맞는 경우에만 저장소에 전달할 정렬 키를 변환한다.
            val id = parts[2].toLong()
            if (id <= 0) invalid()
            LearningEvidenceCursor(LocalDate.parse(parts[0]), parts[1], id)
        } catch (_: IllegalArgumentException) {
            invalid()
        } catch (_: java.time.DateTimeException) {
            invalid()
        }
    }

    private fun invalid(): Nothing =
        throw LearningBusinessException("INVALID_REQUEST", "학습 근거 조회 조건을 확인해 주세요.")
}
