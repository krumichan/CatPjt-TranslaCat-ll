package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.speaking.domain.*
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** 제출 순간에 평가할 발화와 녹음 버전·음성 근거를 고정해 요청을 만든다.
 * 낭독 문항은 해당 문장의 근거만 사용하며 참조문이 없으면 거절한다. 수동 재시도는 저장 요청을 재사용한다.
 */
internal fun SpeakingTransaction.speakingEvaluationRequest(
    session: SpeakingSessionRecord, problemIndex: Int,
): JsonObject {
    val all = records.turns(session.id)
    val snapshot = session.snapshot
    val problem = problemIndex > 0
    val turns = if (problem) all.filter { it.problemIndex == problemIndex && !it.excludedFromEvaluation } else all

    // 대상 발화를 먼저 확정한 뒤 지문을 계산해 요청 키가 같은 제출 근거를 가리키게 한다.
    val users = JsonArray(turns.map { turn -> evaluationUser(turn) })
    val sourceHash = sha256(users.toString())
    val fingerprint = sha256(turns.joinToString("|") { "${it.id}:${it.recordingRevision}" }).take(16)
    val coaching = snapshot.resultKind == SpeakingResultKind.SESSION_COACHING
    val policy = "speaking-evaluation-policy-v2"
    val requestId = when {
        problem -> "speaking-read-aloud-evaluation-${session.id}-$problemIndex-$fingerprint"
        coaching -> "speaking-coaching-${session.id}-retry-0"
        else -> "speaking-evaluation-${session.id}-retry-0"
    }
    val idempotency = when {
        problem -> "speaking-read-aloud-evaluation:${session.id}:$problemIndex:$fingerprint"
        coaching -> "speaking-coaching:${session.id}:${snapshot.resultPolicyVersion}:$sourceHash"
        else -> "speaking-evaluation:${session.id}:$policy"
    }

    // READ_ALOUD는 해당 문제의 참조문장만 assistant evidence로 보낸다.
    val assistants = if (problem) {
        val script = if (problemIndex == 1) session.opening["assistantText"]?.jsonPrimitive?.contentOrNull
        else all.filter { it.problemIndex == problemIndex - 1 }
            .mapNotNull { it.content.assistantText?.takeIf(String::isNotBlank) }
            .lastOrNull()
        if (script.isNullOrBlank()) throw SpeakingFailure("EVALUATION_FAILED")
        listOf(
            assistant(
                "read-aloud-problem-$problemIndex", (problemIndex - 1).coerceAtLeast(0), script,
                buildJsonObject { put("scriptText", script) },
            ),
        )
    } else buildList {
        session.opening["assistantText"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)?.let { text ->
            add(assistant("opening", 0, text, session.opening["conversation"] as? JsonObject ?: JsonObject(emptyMap())))
        }
        turns.forEach { turn ->
            turn.content.assistantText?.takeIf(String::isNotBlank)?.let { text ->
                add(assistant(turn.id.toString(), turn.turnIndex, text, turn.content.conversation))
            }
        }
    }
    return buildJsonObject {
        put("requestId", requestId)
        put("idempotencyKey", idempotency)
        put("sessionId", if (problem) "${session.id}:read-aloud:$problemIndex" else session.id.toString())
        put("topic", if (problem) "${snapshot.topicTitle} / Problem $problemIndex" else snapshot.topicTitle)
        put("practiceMode", snapshot.practiceMode.name)
        put("evaluationScope", if (problem) "READ_ALOUD_PROBLEM" else "SESSION")
        put("goal", if (problem) JsonNull else snapshot.goal?.let(::JsonPrimitive) ?: JsonNull)
        put(
            "targetLevel",
            snapshot.topicId?.let { records.topic(it)?.recommendedLevel }?.let(::JsonPrimitive) ?: JsonNull,
        )
        put("originLanguage", snapshot.originLanguage)
        put("learningLanguage", snapshot.learningLanguage)
        put("userTurns", users)
        put("assistantTurns", JsonArray(assistants))
        put("sessionSummary", if (problem) JsonNull else session.sessionSummary?.let(::JsonPrimitive) ?: JsonNull)
        put("priorProfileSummary", snapshot.learningProfile ?: JsonNull)
        put(
            "evaluationPolicyVersion",
            if (problem) "$policy:read-aloud-problem:$problemIndex:evidence:$fingerprint" else policy,
        )
        put("manualRetryAttempt", 0)
        if (coaching) {
            put("resultKind", snapshot.resultKind.name)
            put("resultPolicyVersion", snapshot.resultPolicyVersion)
            put("sourceSnapshotHash", sourceHash)
        }
    }
}

/** 한 발화의 전사·도움 사용·녹음 버전과 현재 찾을 수 있는 음성 참조를 평가 요청 값으로 기록한다. */
private fun SpeakingTransaction.evaluationUser(turn: SpeakingTurnRecord): JsonObject {
    val content = turn.content
    val audio = records.audio(turn.sessionId, turn.id, "USER")

    // 음성 존재 여부와 참조는 같은 조회 결과를 사용해 서로 모순되는 근거를 보내지 않는다.
    return buildJsonObject {
        put("turnId", turn.id.toString())
        put("turnIndex", turn.turnIndex)
        put("transcript", content.transcript ?: "")
        put("sttConfidence", content.sttConfidence ?: 0.0)
        put("durationSeconds", content.durationSeconds)
        put("segments", JsonArray(content.sttSegments))
        put("audioReference", audio?.objectKey?.let(::JsonPrimitive) ?: JsonNull)
        put("audioAvailable", audio != null)
        put("audioQualitySignals", content.sttMetadata["audioQualitySignals"] ?: JsonNull)
        put("excludedFromEvaluation", turn.excludedFromEvaluation)
        put(
            "assistanceUsage",
            JsonArray(
                SpeakingAssistanceType.entries.mapNotNull { type ->
                    val count = content.assistanceUsage.count { it == type }
                    if (count == 0) null else buildJsonObject { put("type", type.name); put("count", count) }
                },
            ),
        )
        put("sttMetadata", content.sttMetadata.takeUnless { it.isEmpty() } ?: JsonNull)
        put("recordingRevision", turn.recordingRevision)
    }
}

private fun assistant(id: String, index: Int, text: String, conversation: JsonObject) = buildJsonObject {
    put("turnId", id)
    put("turnIndex", index)
    put("text", text)
    put("scriptText", conversation["scriptText"] ?: JsonNull)
    listOf("providedFacts", "requiredIntents", "responseConstraints").forEach { key ->
        put(key, conversation[key]?.takeUnless { it == JsonNull } ?: JsonArray(emptyList()))
    }
}

private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
