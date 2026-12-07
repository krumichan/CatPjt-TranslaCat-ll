package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.listening.domain.policy.*
import jp.co.translacat.languagelearning.features.writing.domain.policy.WritingDiversityValidator
import jp.co.translacat.languagelearning.shared.ai.*
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.time.Instant

/** Python의 기존 후보 3회·history 완화 1회 규칙을 그대로 LL에서 실행한다. */
internal class ListeningGenerationExecution(
    private val model: ModelExecutionPort,
    private val timeoutSeconds: Long = 30,
    private val budget: ListeningExecutionBudget = ListeningExecutionBudget(),
) {
    /** 요청 개수와 기한 안에서 듣기 후보를 생성·선별한다. 기술 실패와 유사도 소진을 구분하고 채택한 항목에 1부터 순번을 붙인다. */
    suspend fun generate(
        request: JsonObject,
        deadline: Instant,
        automaticRetryLimit: Int = 2
    ): List<JsonObject> {
        require(automaticRetryLimit in 0..2)
        val set = request.getValue("setContext").jsonObject
        val count = set.getValue("itemCount").jsonPrimitive.int.also { require(it in 1..30) }
        require((request["manualRetryAttempt"] as? JsonPrimitive)?.intOrNull?.let { it in 0..1 } != false)
        if (request["durationCorrection"] is JsonObject) require(count == 1)
        ListeningDuration.demand(request)
        // 요청 모드·회수와 음성 범위를 검증한 뒤 유사도 검증에 쓰는 이력을 한 번 확정한다.
        val context = effectiveContext(request)
        val accepted = mutableListOf<JsonObject>()
        val diversity = mutableListOf<Pair<String, JsonObject>>()
        val candidates = mutableListOf<JsonObject>()
        var retries = 0

        // 후보 채택과 기술 오류는 분리하며 모든 호출에 같은 deadline을 사용한다.
        for (attempt in 0..2) {
            val missing = count - accepted.size
            if (missing <= 0) break
            val pool = maxOf(missing, minOf(missing * 2, 40))
            val current = (context["currentSession"] as? JsonArray).orEmpty() + accepted.map { item ->
                val metadata = item.getValue("diversityMetadata").jsonObject
                JsonObject(
                    metadata + mapOf(
                        "sourceType" to JsonPrimitive("LISTENING"), "content" to item.getValue("sourceText"),
                        "ageDays" to JsonPrimitive(0),
                    ),
                )
            }
            val candidateRequest = JsonObject(
                request + mapOf(
                    "setContext" to JsonObject(set + ("itemCount" to JsonPrimitive(pool))),
                    "diversityContext" to JsonObject(context + ("currentSession" to JsonArray(current))),
                ),
            )

            // 이미 고른 후보를 현재 세션 이력에 포함한 다음 모델을 호출한다. 다음 후보가 같은 내용으로 빈 자리를 채우지 않게 한다.
            val result = try {
                budget.call(deadline, timeoutSeconds) { callDeadline ->
                    model.execute(
                        ModelExecutionCommand(
                            request.getValue("requestId").jsonPrimitive.content,
                            ListeningAssets.instructions("generation"),
                            listOf(ModelMessage("user", prompt(candidateRequest))),
                            ModelTier.LUNA, 8192, callDeadline, ListeningAssets.schema("generation"),
                            "ListeningGenerationPayload",
                            taskName = "LANGUAGE_LEARNING_LISTENING_GENERATION",
                        ),
                    )
                }
            } catch (failure: ModelExecutionFailure) {
                if (failure.retryable && attempt < 2 && retries < automaticRetryLimit) {
                    retries++
                    continue
                }
                throw failure
            }

            // 요청에 성공한 출력에서도 항목을 개별로 해석한다. 스키마·모드·유사도 검증을 통과한 후보만 누적한다.
            val response = result.output as? JsonObject ?: throw ListeningProtocolFailure()
            val raw = response["items"] as? JsonArray ?: JsonArray(emptyList())
            val salvaged = raw.mapNotNull { item -> salvage(item) }
            if (salvaged.isEmpty() && attempt == 2) throw ListeningProtocolFailure()
            val validator = WritingDiversityValidator(context)
            for (candidate in salvaged) {
                candidates += candidate
                val finalized = finalize(request, candidate) ?: continue
                val content = finalized.getValue("sourceText").jsonPrimitive.content
                val decision =
                    validator.validate(content, finalized.getValue("diversityMetadata").jsonObject, diversity)
                if (!decision.accepted) continue
                val metadata = JsonObject(
                    decision.metadata + mapOf(
                        "contentHash" to finalized.getValue("contentHash"),
                        "similarityKey" to finalized.getValue("similarityKey"),
                    ),
                )
                accepted += JsonObject(finalized + ("diversityMetadata" to metadata))
                diversity += content to metadata
                if (accepted.size >= count) break
            }
        }

        // 이전 이력의 유사도 기준만 기존 범위에서 완화하며 같은 batch의 중복은 유지한다.
        if (accepted.size < count) {
            val validator = WritingDiversityValidator(context, relaxedHistory = true)
            for (candidate in candidates) {
                val finalized = finalize(request, candidate) ?: continue
                if (accepted.any { it["contentHash"] == finalized["contentHash"] }) continue
                val content = finalized.getValue("sourceText").jsonPrimitive.content
                val decision =
                    validator.validate(content, finalized.getValue("diversityMetadata").jsonObject, diversity)
                if (!decision.accepted) continue
                val metadata = JsonObject(
                    decision.metadata + mapOf(
                        "contentHash" to finalized.getValue("contentHash"),
                        "similarityKey" to finalized.getValue("similarityKey"),
                    ),
                )
                accepted += JsonObject(finalized + ("diversityMetadata" to metadata))
                diversity += content to metadata
                if (accepted.size >= count) break
            }
        }
        if (accepted.size < count) throw ListeningProtocolFailure("CONTENT_DIVERSITY_EXHAUSTED")

        // 필요한 개수를 확보한 뒤 전체 순번을 다시 매긴다. 개별 모델 응답의 임시 순번은 다른 호출과 겹칠 수 있다.
        return accepted.take(count)
            .mapIndexed { index, item -> JsonObject(item + ("itemIndex" to JsonPrimitive(index + 1))) }
    }

    // 요소 하나에서 기존 형식의 집중 항목 이름을 정규화한다. 항목 계약이 맞지 않으면 이 항목만 선택에서 제외한다.
    private fun salvage(raw: JsonElement): JsonObject? {
        val candidate = raw as? JsonObject ?: return null
        val normalized = candidate.toMutableMap()
        (candidate["comprehensionFocus"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { focus ->
            val value = focus.trim().uppercase().replace('-', '_').replace(' ', '_')
            if (value in setOf(
                    "GIST", "DETAIL", "INTENT", "INFERENCE", "NEXT_ACTION",
                )
            ) normalized["comprehensionFocus"] = JsonPrimitive(value)
        }

        // 알려진 철자 변형만 먼저 보정한 뒤 항목 스키마로 검증한다. 임의 누락이나 잘못된 타입은 통과시키지 않는다.
        return try {
            val root = ListeningAssets.schema("generation")
            ListeningSchema.decode(
                JsonObject(normalized),
                root.getValue("\$defs").jsonObject.getValue("GeneratedListeningItemPayload").jsonObject, root,
            ).jsonObject
        } catch (_: ListeningProtocolFailure) {
            null
        }
    }

    /** 생성 후보에 모드·난이도·안전·음성 교정 조건을 적용한다. 위반하면 null, 채택 가능하면 정규화 원문과 해시·재생 시간 계약을 반환한다. */
    internal fun finalize(request: JsonObject, item: JsonObject): JsonObject? {
        val metadata = item["diversityMetadata"] as? JsonObject ?: return null
        val set = request.getValue("setContext").jsonObject
        val complexity = request["languageComplexity"] as? JsonObject
        val base = (complexity?.get("baseComplexityBand") as? JsonPrimitive)?.intOrNull ?: 3
        val band = (complexity?.get("targetComplexityBand") as? JsonPrimitive)?.intOrNull ?: when (set.getValue(
            "difficulty",
        ).jsonPrimitive.content) {
            "EASY" -> maxOf(1, base - 1)
            "CHALLENGE" -> minOf(5, base + 1)
            else -> base
        }
        if ((item["languageComplexityBand"] as? JsonPrimitive)?.intOrNull != band || item.getValue(
                "safety",
            ).jsonObject.getValue("passed").jsonPrimitive.boolean != true
        ) return null

        // 밴드와 안전 판정을 통과한 뒤 각 모드가 요구하는 질문·선택지·요약 단서와 정답 범위를 확인한다.
        val mode = set.getValue("learningMode").jsonPrimitive.content
        fun none(key: String) = item[key] == null || item[key] == JsonNull
        fun array(key: String) = (item[key] as? JsonArray).orEmpty()
        val modeValid = when (mode) {
            "DICTATION" -> none("question") && array("options").isEmpty() && none("correctOptionKey") && none(
                "comprehensionFocus",
            ) && array("summaryKeyPoints").isEmpty()

            "COMPREHENSION" -> {
                val keys = array("options").map { it.jsonObject.getValue("key").jsonPrimitive.content }
                !((item["question"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) && keys.size == 4 && keys.toSet() == setOf(
                    "A", "B", "C", "D",
                ) &&
                    item["correctOptionKey"]?.jsonPrimitive?.content in keys && item["comprehensionFocus"]?.jsonPrimitive?.content in setOf(
                    "GIST", "DETAIL", "INTENT", "INFERENCE", "NEXT_ACTION",
                ) && array("summaryKeyPoints").isEmpty()
            }

            "SUMMARY" -> array("summaryKeyPoints").count { it.jsonPrimitive.content.isNotBlank() } in 2..6 && none(
                "question",
            ) && array("options").isEmpty() && none("correctOptionKey") && none("comprehensionFocus")

            else -> false
        }
        if (!modeValid) return null

        // 모드에 맞는 항목만 원문 언어로 정규화한다. 기존과 사실상 같은 교체 원문은 새로운 소리 합성에 넘기지 않는다.
        val language = request.getValue("userContext").jsonObject.getValue("learningLanguage").jsonPrimitive.content
        val source = item.getValue("sourceText").jsonPrimitive.content
        val normalized = ListeningText.normalize(source, language)
        val correction = request["durationCorrection"] as? JsonObject
        if (correction != null && normalized.text == ListeningText.normalize(
                correction.getValue("previousSourceText").jsonPrimitive.content, language,
            ).text
        ) return null
        val trimmed = source.trim()
        // 교체 후보의 방향을 확인한 뒤에만 실제 음성 합성을 맡긴다.
        val codePoints = trimmed.codePointCount(0, trimmed.length)
        if (ListeningDuration.correctionFloor(request)?.let { codePoints < it } == true ||
            ListeningDuration.correctionCeiling(request)?.let { codePoints > it } == true
        ) return null
        return JsonObject(
            item + mapOf(
                "normalizedSourceText" to JsonPrimitive(normalized.text),
                "contentHash" to JsonPrimitive(hash(normalized.text)),
                "similarityKey" to JsonPrimitive(hash(normalized.tokens.joinToString(""))),
                "diversityMetadata" to metadata,
                "durationDemand" to ListeningDuration.demand(request).payload(),
                "qualityCorrectionCount" to JsonPrimitive(if (correction == null) 0 else 1),
            ),
        )
    }

    // 현재 diversityContext에 최신·구형 제약의 이전 내용 이력을 합친다. 해시와 내용 이력의 조회 상한은 별도로 적용한다.
    private fun effectiveContext(request: JsonObject): JsonObject {
        val original = request["diversityContext"] as? JsonObject ?: JsonObject(emptyMap())
        val constraints = request["constraints"] as? JsonObject ?: JsonObject(emptyMap())
        val exact =
            ((original["exactContentHashes90d"] as? JsonArray).orEmpty() + (constraints["recentContentHashes"] as? JsonArray).orEmpty()).distinct()
                .take(200)
        val history =
            (original["sameFeatureRecent"] as? JsonArray).orEmpty() + (constraints["recentSimilaritySummaries"] as? JsonArray).orEmpty()
                .filter { it.jsonPrimitive.content.isNotBlank() }
                .map { buildJsonObject { put("sourceType", "LISTENING"); put("content", it) } }
        return JsonObject(
            original + mapOf(
                "exactContentHashes90d" to JsonArray(exact), "sameFeatureRecent" to JsonArray(history.take(80)),
            ),
        )
    }

    /** 요청의 언어·학습 모드·정확한 후보 수를 모델 지시로 만든다. 글자 수 계획과 실제 음성 승인 기준은 별도 조건으로 전달한다. */
    internal fun prompt(request: JsonObject): String {
        val set = request.getValue("setContext").jsonObject
        val user = request.getValue("userContext").jsonObject
        val count = set.getValue("itemCount").jsonPrimitive.int
        val learning = user.getValue("learningLanguage").jsonPrimitive.content
        val origin = user.getValue("originLanguage").jsonPrimitive.content
        val mode = set.getValue("learningMode").jsonPrimitive.content
        return "Generate exactly $count listening items. itemIndex MUST be 1-based and contain each integer from 1 through $count " +
            "exactly once; never return itemIndex=0. sourceText MUST be written only in learningLanguage ($learning). " +
            "referenceMeanings and keyMeaningUnits MUST be written only in originLanguage ($origin); never default them to English unless originLanguage is English. " +
            "The requested learningMode is $mode; apply that mode contract exactly. Plan for the interior duration target; the final waveform, not your estimate, " +
            "must satisfy the effective duration range.\n\n" + JsonObject(
            request + ("generationDurationGuidance" to ListeningDuration.guidance(request)),
        )
    }

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
