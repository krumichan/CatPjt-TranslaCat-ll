package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import kotlinx.serialization.json.*
import java.security.MessageDigest

internal data class CuratedWritingManifest(val releaseId: String, val items: List<CuratedWritingItem>)

/** manifest의 정확한 내용 hash를 검사하고 미지 필드를 거절한다. 상태는 승인 자료와 분리한다. */
internal object CuratedWritingManifestCodec {
    private val rootKeys = setOf("releaseId", "items")
    private val itemKeys = setOf(
        "id", "version", "contentHash", "status", "releaseId", "originLanguage", "learningLanguage",
        "writingType", "band", "semanticKey", "topicKey", "prompt", "providedFacts", "requiredIntents",
        "responseConstraints", "checklist", "referenceAnswers", "alternativeNote", "levelEvidence",
        "validAlternative", "clearError", "boundaryAnswer",
    )

    /** 카탈로그 JSON의 릴리스 ID와 검증된 문항을 반환한다. 스키마·해시·언어 범위가 다르거나 ID·버전이 중복되면 실패한다. */
    fun parse(source: String): CuratedWritingManifest {
        val root = Json.parseToJsonElement(source).jsonObject
        require(root.keys == rootKeys) { "WRITING_MANIFEST_SCHEMA_INVALID" }
        val releaseId = root.getValue("releaseId").jsonPrimitive.content
        require(releaseId.matches(Regex("[a-z0-9][a-z0-9-]{2,79}"))) { "WRITING_RELEASE_INVALID" }
        val values = root.getValue("items").jsonArray
        require(values.isNotEmpty()) { "WRITING_MANIFEST_EMPTY" }

        // 각 문항의 허용 필드를 확인한 뒤 내용 해시를 검증한다. 검수 상태는 내용 해시와 독립적으로 바꿀 수 있다.
        val items = values.map { raw ->
            val obj = raw.jsonObject
            require(obj.keys == itemKeys || obj.keys == itemKeys + "visibleRequirements") { "WRITING_ITEM_SCHEMA_INVALID" }
            val hash = obj.getValue("contentHash").jsonPrimitive.content
            val withoutHash = JsonObject(obj.filterKeys { it != "contentHash" && it != "status" })
            require(hash == sha256(canonical(withoutHash))) { "WRITING_CONTENT_HASH_MISMATCH" }
            val item = CuratedWritingItem(
                id = obj.string("id"),
                version = obj.getValue("version").jsonPrimitive.int,
                contentHash = hash,
                status = CuratedReviewStatus.valueOf(obj.string("status")),
                releaseId = obj.string("releaseId"),
                originLanguage = obj.string("originLanguage"),
                learningLanguage = obj.string("learningLanguage"),
                writingType = WritingType.valueOf(obj.string("writingType")),
                band = obj.getValue("band").jsonPrimitive.int, semanticKey = obj.string("semanticKey"),
                topicKey = obj.string("topicKey"), prompt = obj.string("prompt"),
                providedFacts = obj.strings("providedFacts"), requiredIntents = obj.strings("requiredIntents"),
                responseConstraints = obj.strings("responseConstraints"), checklist = obj.strings("checklist"),
                referenceAnswers = obj.strings("referenceAnswers"), alternativeNote = obj.string("alternativeNote"),
                levelEvidence = obj.string("levelEvidence"), validAlternative = obj.string("validAlternative"),
                clearError = obj.string("clearError"), boundaryAnswer = obj.string("boundaryAnswer"),
                visibleRequirements = if ("visibleRequirements" in obj) obj.strings("visibleRequirements") else emptyList(),
            )
            require(item.releaseId == releaseId) { "WRITING_RELEASE_MISMATCH" }
            require(item.originLanguage == "ko" && item.learningLanguage == "ja") { "WRITING_LANGUAGE_UNSUPPORTED" }
            item
        }

        // 개별 문항이 유효해도 같은 ID·버전이 여러 개면 승인과 표시 대상이 모호하므로 전체를 거부한다.
        require(items.map { it.id to it.version }.distinct().size == items.size) { "WRITING_ITEM_DUPLICATE" }
        return CuratedWritingManifest(releaseId, items)
    }

    fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun canonical(value: JsonElement): String = when (value) {
        is JsonObject -> value.keys.sorted().joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
            "${Json.encodeToString(JsonPrimitive(key))}:${canonical(value.getValue(key))}"
        }
        is JsonArray -> value.joinToString(prefix = "[", postfix = "]", separator = ",") { canonical(it) }
        else -> value.toString()
    }

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
    private fun JsonObject.strings(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }
}
