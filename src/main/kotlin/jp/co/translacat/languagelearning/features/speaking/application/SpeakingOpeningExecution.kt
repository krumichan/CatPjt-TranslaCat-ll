package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.growth.application.GrowthProjector
import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthChange
import jp.co.translacat.languagelearning.features.speaking.domain.ConversationStartMode
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingAudioRecord
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingFailure
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingSessionRecord
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingSessionStatus
import jp.co.translacat.languagelearning.features.speaking.execution.SpeakingConversationExecution
import jp.co.translacat.languagelearning.features.speaking.execution.SpeakingSpeechExecution
import jp.co.translacat.languagelearning.features.speaking.execution.SpeakingStageFailure
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionFailure
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountAudioWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.time.Clock
import java.util.*

internal data class SpeakingOpeningClaim(val session: SpeakingSessionRecord, val token: String, val request: JsonObject)

internal class SpeakingOpeningState(private val work: SpeakingUnitOfWork) {
    /** 말하기 세션의 시작 작업을 선점한다. 준비 완료 또는 유효한 선점이 있으면 null이며 세션이 없거나 다른 활성 세션과 충돌하면 오류를 전달한다. */
    suspend fun claim(userId: Long, sessionId: Long): SpeakingOpeningClaim? = work.write(userId) {
        val session = records.sessionForOpening(userId, sessionId) ?: throw SpeakingFailure("SESSION_NOT_FOUND")
        if (session.openingReady) return@write null
        if (session.openingState == "RUNNING" && session.openingLeaseAlive(nowUtc)) return@write null
        if (session.status != SpeakingSessionStatus.PREPARED) {
            val other = records.active(userId, session.snapshot.originLanguage, session.snapshot.learningLanguage)
            if (other != null && other.id != sessionId && (other.active || other.openingLeaseAlive(nowUtc))) {
                throw SpeakingFailure("SESSION_NOT_ACTIVE")
            }
        }

        // 기존 opening 최대 실행 예산 안에 소유권을 잡고 늦은 프로세스의 결과를 fence한다.
        val token = UUID.randomUUID().toString()
        val value = records.saveSession(
            session.copy(
                opening = buildJsonObject {
                    put("_executionState", "RUNNING"); put("_token", token)
                    put("_leaseUntil", nowUtc.plusSeconds(180).toString())
                },
            ),
        )
        SpeakingOpeningClaim(value, token, speakingConversationRequest(value))
    }

    /** 아직 해당 토큰을 가진 작업만 시작 문장과 음성·사용량을 같은 트랜잭션에서 공개한다. 선점이 바뀌었다면 false를 반환한다. */
    suspend fun publish(claim: SpeakingOpeningClaim, response: JsonObject, audio: SpeakingAudioRecord?): Boolean =
        work.write(claim.session.userId) {
            val session = records.sessionForOpening(claim.session.userId, claim.session.id) ?: return@write false
            if (!owns(session, claim)) return@write false

            // 유효한 작업의 대화 응답을 얻은 뒤에만 키워드 주제의 표시명을 갱신한다.
            val conversation = response["conversation"] as? JsonObject
            val resolved = (conversation?.get("resolvedTopic") as? JsonPrimitive)?.contentOrNull
            val snapshot = if (session.snapshot.topicCategory == "KEYWORDS" && !resolved.isNullOrBlank())
                session.snapshot.copy(topicTitle = resolved.trim().take(500)) else session.snapshot

            // 공개 세션·사용량·키워드 선택 기록을 함께 확정해 시작 실패가 일일 집계에 남지 않게 한다.
            if (audio != null) {
                check(audio.sessionId == session.id && audio.turnId == null && audio.role == "OPENING")
                records.saveAudio(audio)
            }
            val usage = (response["usage"] as? JsonObject) ?: JsonObject(emptyMap())
            val keywords = snapshot.selectedKeywords.map { it.getValue("canonicalKey").jsonPrimitive.content }
            if (session.status != SpeakingSessionStatus.PREPARED && keywords.isNotEmpty()) GrowthProjector(
                growth.scoped(snapshot.originLanguage, snapshot.learningLanguage),
            ).apply(
                session.userId,
                GrowthChange.KeywordsSelected(session.learningDate, keywords), nowUtc,
            )
            records.addUsage(session.id, null, usage, 0, nowUtc)
            records.saveSession(
                session.copy(
                    snapshot = snapshot, opening = JsonObject(response + ("_executionState" to JsonPrimitive("READY"))),
                    sessionSummary = (conversation?.get("sessionSummary") as? JsonPrimitive)?.contentOrNull,
                    usageSummary = usage, lastActivityAt = nowUtc,
                ),
            )
            true
        }

    /** 현재 선점 소유자의 작업만 실패 코드와 함께 닫는다. 늦은 실패나 이미 사라진 세션은 false다. */
    suspend fun fail(claim: SpeakingOpeningClaim, code: String): Boolean = work.write(claim.session.userId) {
        val session = records.sessionForOpening(claim.session.userId, claim.session.id) ?: return@write false
        if (!owns(session, claim)) return@write false
        records.saveSession(
            session.copy(
                opening = buildJsonObject {
                    put("_executionState", "FAILED"); put("_failureCode", code)
                },
            ),
        )
        true
    }

    private fun owns(session: SpeakingSessionRecord, claim: SpeakingOpeningClaim) = session.openingState == "RUNNING" &&
        (session.opening["_token"] as? JsonPrimitive)?.contentOrNull == claim.token
}

internal class SpeakingOpeningExecution(
    private val work: SpeakingUnitOfWork,
    private val state: SpeakingOpeningState,
    private val conversation: SpeakingConversationExecution,
    private val speech: SpeakingSpeechExecution,
    private val audioStore: SpeakingAudioStore,
    private val clock: Clock = Clock.systemUTC(),
    private val accountWrites: AccountAudioWrites? = null,
) {
    /** 저장 세션의 시작 문장을 준비하거나 다른 작업자의 준비 결과를 기다린다.
     * 예약 세션은 합성 음성까지 필요하다. 외부 요청 실패는 상태에 기록하고 취소는 상위 호출자에게 전달한다.
     */
    suspend fun start(session: SpeakingSessionRecord): SpeakingSessionRecord {
        // 선점 대기와 생성에 같은 마감 시간을 전달해 동시 시작을 새 실행으로 바꾸지 않는다.
        val deadline = clock.instant().plusSeconds(180)
        var claim: SpeakingOpeningClaim
        while (true) {
            val current =
                work.read { records.sessionForOpening(session.userId, session.id) }
                    ?: throw SpeakingFailure("SESSION_NOT_FOUND")
            if (current.openingReady) return current
            val claimed = state.claim(session.userId, session.id)
            if (claimed != null) {
                claim = claimed;
                break
            }

            // 동시 동일 키는 새 모델 호출 대신 진행 중인 소유자의 확정 결과를 기다린다.
            if (!clock.instant().isBefore(deadline)) throw SpeakingFailure("PROVIDER_TIMEOUT")
            delay(25)
        }
        try {
            val snapshot = claim.session.snapshot

            // 사용자 선발화 모드에서는 시작 문장이 필요 없으므로 문장과 음성 요청 없이 시작 상태를 구성한다.
            val response = if (snapshot.resolvedStartMode == ConversationStartMode.USER_FIRST) buildJsonObject {
                put("assistantText", JsonNull); put("conversation", JsonNull); put("usage", JsonObject(emptyMap()))
            } else conversation.generate(claim.request, deadline)
            var audio: SpeakingAudioRecord? = null
            var usage = response["usage"] as? JsonObject ?: JsonObject(emptyMap())
            val text = (response["assistantText"] as? JsonPrimitive)?.contentOrNull

            // 생성된 문장이 있을 때만 음성을 만들고, 공개 메타데이터를 저장하기 전에 소유 저장소에 기록한다.
            if (text != null) {
                try {
                    val synthesized = speech.synthesize(
                        text, claim.request.getValue("requestId").jsonPrimitive.content,
                        snapshot.learningLanguage, snapshot.voiceId, snapshot.playbackSpeed, snapshot.policy,
                    )
                    usage = mergeSpeakingUsage(usage, synthesized.usage)
                    audio = work.read {
                        speakingAudioRecord(
                            claim.session, null, 0, "OPENING", synthesized.bytes, "audio/wav", null,
                        )
                    }
                    audioStore.putOwned(claim.session.userId, audio.objectKey, synthesized.bytes, audio.contentType, accountWrites)
                } catch (failure: SpeakingStageFailure) {
                    if (claim.session.status == SpeakingSessionStatus.PREPARED) throw failure
                    // 원본은 opening TTS 실패에서도 검증된 시작 문장을 제공한다.
                }
            }

            // 자동 준비는 음성까지 있어야 완료된다. 조건을 만족한 경우에만 임대 토큰으로 결과를 게시한다.
            if (claim.session.status == SpeakingSessionStatus.PREPARED && audio == null) {
                throw SpeakingFailure("SPEAKING_PREPARATION_AUDIO_REQUIRED")
            }
            if (!state.publish(claim, JsonObject(response + ("usage" to usage)), audio)) {
                throw SpeakingFailure("SESSION_NOT_ACTIVE")
            }
            return checkNotNull(work.read { records.sessionForOpening(session.userId, session.id) })
        } catch (cancelled: CancellationException) {
            // 호출자가 취소해도 선점 상태를 닫을 기회를 주고 나서 취소를 전달한다.
            withContext(NonCancellable) { state.fail(claim, "EXECUTION_CANCELLED") }
            throw cancelled
        } catch (failure: SpeakingStageFailure) {
            state.fail(claim, failure.code)
            throw SpeakingFailure(failure.code)
        } catch (failure: ModelExecutionFailure) {
            state.fail(claim, failure.code)
            throw failure
        } catch (failure: Exception) {
            state.fail(claim, "OPENING_EXECUTION_FAILED")
            throw failure
        }
    }
}
