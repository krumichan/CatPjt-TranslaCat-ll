package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.speaking.domain.*
import jp.co.translacat.languagelearning.features.speaking.execution.SpeakingAssistanceExecution
import jp.co.translacat.languagelearning.features.speaking.execution.SpeakingStageFailure
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class SpeakingAssistanceRequest(val type: SpeakingAssistanceType? = null, val targetTurnId: Long? = null)

internal class SpeakingAssistanceService(
    private val work: SpeakingUnitOfWork, private val execution: SpeakingAssistanceExecution,
) {
    /** 사용자의 현재 말하기 세션에서 지정한 질문의 보조 기능을 제공한다.
     * 만료·낭독 모드·잘못된 질문은 거절하고, 새로 모델을 실행한 경우에만 사용량을 저장한다.
     */
    suspend fun get(userId: Long, sessionId: Long, input: SpeakingAssistanceRequest): JsonObject {
        val type = input.type ?: throw SpeakingFailure("SPEAKING_ASSISTANCE_FAILED")

        // 세션 소유권과 만료를 사용자 잠금에서 해석한 다음 모델에 넘길 질문과 차례를 고정한다.
        val context = work.write(userId) {
            val stored = records.session(userId, sessionId) ?: throw SpeakingFailure("SESSION_NOT_FOUND")
            val session = stored.expireIfNeeded(nowUtc)
            if (stored != session) records.saveSession(session)
            if (!session.active) throw SpeakingFailure("SESSION_NOT_ACTIVE")
            if (session.snapshot.practiceMode == SpeakingPracticeMode.READ_ALOUD) throw SpeakingFailure(
                "SPEAKING_ASSISTANCE_FAILED",
            )
            val turns = records.turns(sessionId)
            val turn = if (input.targetTurnId != null) records.turn(
                sessionId, LearningPublicId.decode(input.targetTurnId.toString()),
            )
                ?: throw SpeakingFailure(
                    "TURN_NOT_FOUND",
                ) else turns.lastOrNull { !it.content.assistantText.isNullOrBlank() }
            val text =
                turn?.content?.assistantText ?: (session.opening["assistantText"] as? JsonPrimitive)?.contentOrNull
            if (text.isNullOrBlank()) throw SpeakingFailure("SPEAKING_ASSISTANCE_FAILED")
            val index = (session.completedTurns + 1).coerceIn(1, session.snapshot.maxTurns)
            val path = "/api/v1/language-learning/speaking/sessions/${LearningPublicId.encode(session.id)}"
            val audio = records.audio(sessionId, turn?.id, if (turn == null) "OPENING" else "ASSISTANT")
            val audioUrl = if (audio == null) null else if (turn == null) "$path/audio/opening"
            else "$path/turns/${LearningPublicId.encode(turn.id)}/audio"
            AssistanceContext(
                session, turn, index, text, audioUrl, assistanceRequest(session, turn, turns, type, text, index),
            )
        }

        // 재생·속도·질문 보기는 원본과 같이 모델 호출과 사용량 기록 없이 반환한다.
        when (type) {
            SpeakingAssistanceType.REPLAY -> return response(context, type, null, context.audioUrl, 1.0)
            SpeakingAssistanceType.SLOW_PLAYBACK -> return response(context, type, null, context.audioUrl, .75)
            SpeakingAssistanceType.SHOW_QUESTION -> return response(context, type, context.text, null, 1.0)
            else -> Unit
        }

        // 저장된 질문만으로 처리할 수 없는 보조 기능은 세션을 읽는 잠금 밖에서 생성한다.
        val generated = try {
            execution.generate(context.request)
        } catch (failure: SpeakingStageFailure) {
            throw SpeakingFailure(failure.code)
        }

        // 생성 응답의 종류와 내용을 검증해야 실패한 결과를 정상 사용량으로 기록하지 않는다.
        val content = generated.getValue("content").jsonPrimitive.content
        if (generated.getValue("type").jsonPrimitive.content != type.name || content.isBlank()) throw SpeakingFailure(
            "SPEAKING_ASSISTANCE_FAILED",
        )

        // 성공 응답의 캐시 재생은 사용량을 다시 기록하지 않는다.
        if (!generated.getValue("idempotentReplay").jsonPrimitive.boolean) work.write(userId) {
            records.addUsage(sessionId, context.turn?.id, generated.getValue("usage").jsonObject, 0, nowUtc)
        }
        return response(context, type, content, null, 1.0)
    }

    /** 현재 세션·질문·보조 기능별로 고정 식별자를 갖는 요청을 만든다. 이 요청에는 호출 시점의 대화 문맥을 담는다. */
    private fun SpeakingTransaction.assistanceRequest(
        session: SpeakingSessionRecord, target: SpeakingTurnRecord?,
        turns: List<SpeakingTurnRecord>, type: SpeakingAssistanceType,
        text: String, next: Int,
    ): JsonObject {
        val targetKey = target?.id?.toString() ?: "opening"
        val snapshot = session.snapshot
        // 첫 질문과 후속 질문을 구분해 같은 보조 요청을 재생성하지 않도록 키를 먼저 정한다.
        return buildJsonObject {
            put("requestId", "speaking-assistance-${session.id}-$targetKey-${type.name}")
            put("idempotencyKey", "speaking-assistance:${session.id}:$targetKey:${type.name}")
            put("sessionId", session.id.toString()); put("turnIndex", next); put("assistanceType", type.name)
            put("originLanguage", snapshot.originLanguage); put("learningLanguage", snapshot.learningLanguage)
            put("topic", snapshot.topicTitle)
            put(
                "targetLevel",
                snapshot.topicId?.let(records::topic)?.recommendedLevel?.let(::JsonPrimitive) ?: JsonNull,
            )
            put("assistantText", text)
            put(
                "conversationHistory",
                JsonArray(
                    turns.flatMap { turn ->
                        buildList {
                            turn.content.transcript?.takeIf(String::isNotBlank)
                                ?.let { add(message("USER", it, turn.id)) }
                            turn.content.assistantText?.takeIf(String::isNotBlank)
                                ?.let { add(message("ASSISTANT", it, turn.id)) }
                        }
                    },
                ),
            )
            put("selectedKeywords", JsonArray(snapshot.selectedKeywords))
            put("sessionSummary", session.sessionSummary?.let(::JsonPrimitive) ?: JsonNull)
        }
    }

    private fun message(role: String, text: String, id: Long) = buildJsonObject {
        put("role", role); put("text", text); put("turnId", id.toString())
    }

    private fun response(
        context: AssistanceContext, type: SpeakingAssistanceType, text: String?, audio: String?, speed: Double,
    ) = buildJsonObject {
        put("type", type.name)
        put("targetTurnId", context.turn?.id?.let { JsonPrimitive(LearningPublicId.encode(it)) } ?: JsonNull)
        put("appliesToTurnIndex", context.next)
        put("content", text?.let(::JsonPrimitive) ?: JsonNull)
        put("audioUrl", audio?.let(::JsonPrimitive) ?: JsonNull)
        put("playbackRate", speed)
    }

    private data class AssistanceContext(
        val session: SpeakingSessionRecord, val turn: SpeakingTurnRecord?, val next: Int,
        val text: String, val audioUrl: String?, val request: JsonObject,
    )
}
