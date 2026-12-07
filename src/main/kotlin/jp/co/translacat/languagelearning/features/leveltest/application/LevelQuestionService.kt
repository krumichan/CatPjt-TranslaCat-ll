package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.levelInvalid
import jp.co.translacat.languagelearning.features.leveltest.domain.model.*
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelQuestionPolicy
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelTestRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.util.*

/** AI 호출 중에는 JDBC 트랜잭션을 유지하지 않는다. 후보 lease의 token이 현재 소유자인 경우에만 저장한다. */
internal class LevelQuestionService(
    private val work: LevelTestUnitOfWork,
    private val context: LevelTestContextProvider,
    private val ai: LevelTestAi,
    private val audio: LevelAudioService,
    private val leaseSeconds: Long = 210,
    private val prefetchEnabled: Boolean = true,
) {
    private data class Claim(val context: LevelGenerationContext, val candidate: LevelCandidate)

    /** 진행 중인 본인 세션의 현재 문항을 반환한다. 필요한 경우 유효한 후보를 붙이거나 생성하며, 답변한 문항은 자동 교체하지 않는다. */
    suspend fun current(userId: Long, sessionId: Long): LevelItem {
        repeat(2) {
            // 먼저 세션 소유권과 평가 복구 상태를 확인해 이미 제출한 문항의 자동 교체를 막는다.
            val state = work.write(userId) {
                val session =
                    LevelSessionService.recover(records, LevelSessionService.owned(records, userId, sessionId), nowUtc)
                if (session.status !in LevelSessionService.activeStatuses) levelInvalid("진행 중인 레벨 테스트가 아닙니다.")
                session to records.itemAt(session.id, session.currentQuestionNumber)
            }
            val session = state.first
            state.second?.let { item ->
                if (healthy(item.data, session, item.questionNumber, item.data.complexityBand, emptyList())) {
                    schedulePrefetch(session, item)
                    return item
                }
                work.write(userId) {
                    val current = records.item(item.id) ?: return@write
                    if (current.status != LevelTestItemStatus.READY || records.submission(current.id) != null) {
                        levelInvalid("이미 답변한 문항은 자동 교체할 수 없습니다.")
                    }
                    current.poolQuestionId?.let { id ->
                        records.pool(id)
                            ?.let { records.savePool(it.copy(active = false, quarantineReason = "CONTENT_INVALID")) }
                    }
                    records.deleteUnansweredItem(current.id)
                }
            }

            // 저장된 문항을 사용하지 못할 때만 현재 설정과 신규 생성 가능 여부를 확인한다.
            if (session.status == LevelTestSessionStatus.EVALUATING) levelInvalid("평가가 진행 중입니다.")
            val settings = context.current(userId)
            if (!settings.aiEvaluationEnabled) throw LevelTestException(
                "LANGUAGE_LEARNING_SETTING_INVALID", 400, "AI 평가가 비활성화되어 있습니다.",
            )
            cached(session, settings.poolTarget)?.let { return attach(session, it) }
            var claim = claim(session, session.currentQuestionNumber, session.currentComplexityBand)
            // 다른 작업자가 생성 중이면 DB 연결 없이 최대 90초 대기한다. 중복 AI 호출은 시작하지 않는다.
            if (claim == null) {
                repeat(minOf(180, (leaseSeconds * 2).toInt()).coerceAtLeast(1)) {
                    delay(500)
                    cached(session, settings.poolTarget)?.let { return attach(session, it) }
                }
                claim = claim(session, session.currentQuestionNumber, session.currentComplexityBand)
            }
            if (claim == null) levelInvalid("문항을 생성 중입니다. 잠시 후 다시 조회해 주세요.")
            val generated = generate(claim)
            return attach(session, generated)
        }
        levelInvalid("현재 문항을 다시 확인해 주세요.")
    }

    /** 현재 슬롯에 맞는 사전 준비 후보 또는 재사용 쿼리 결과를 확인한다. 콘텐츠·음성 검증을 통과한 후보가 없으면 null이다. */
    private suspend fun cached(session: LevelSession, target: Int): LevelPoolQuestion? {
        val candidates = work.write(session.userId) {
            val items = records.items(session.id)
            val recent = records.recentItems(session.userId, session.learningLanguage, nowUtc.minusDays(90))
            val diversity = history.context(session.userId, session.learningLanguage, items, recent, nowUtc)
            val excluded = (items + recent).map { it.data.diversityMetadata.contentHash }.toSet() +
                diversity.getValue("exactContentHashes90d").jsonArray.map { it.jsonPrimitive.content }
            val number = session.currentQuestionNumber;
            val band = session.currentComplexityBand
            // 현재 세션과 최근 이력을 제외한 뒤 현재 슬롯에 맞는 시나리오와 재사용 범위를 결정한다.
            val preferred =
                LevelTestRules.scenarios(
                    session.id, number, items.map { it.data.diversityMetadata.scenarioCategory },
                    recent.map { it.data.diversityMetadata.scenarioCategory },
                )
            val prepared = records.candidate(session.id, number, band)?.takeIf { it.status == "READY" }
            val ready = prepared?.poolQuestionId?.let(records::pool)
            if (prepared != null && (ready == null || !ready.active || ready.data.diversityMetadata.contentHash in excluded)) {
                records.saveCandidate(
                    prepared.copy(
                        status = "FAILED", leaseUntil = null, poolQuestionId = null, reason = "CANDIDATE_INVALID",
                    ),
                )
            }
            val pool = records.poolQuestions(session.originLanguage, session.learningLanguage).filter { it.active }
            val type = LevelTestRules.slot(number).itemType
            val bucket = pool.filter { it.data.itemType == type && it.data.complexityBand == band }
            val minimum = LevelTestRules.poolTargets(target.coerceAtLeast(1))[type to band] ?: 0
            val reusable = if (pool.size >= target && bucket.size >= minimum) bucket else emptyList()
            (listOfNotNull(ready) + reusable).distinctBy { it.id }
                .filter { it.active && it.data.diversityMetadata.contentHash !in excluded }
                .sortedByDescending { it.data.diversityMetadata.scenarioCategory in preferred }
                .take(20) to preferred
        }

        // 후보 목록을 만든 쓰기 경계 밖에서 음성을 검사한다. 실패한 후보만 다시 격리해 같은 검사를 되풀이하지 않게 한다.
        for (value in candidates.first) {
            val data = rebound(value.data, session, session.currentQuestionNumber)
            if (healthy(
                    data, session, session.currentQuestionNumber, session.currentComplexityBand, emptyList(),
                )
            ) return value
            work.write(session.userId) {
                records.savePool(value.copy(active = false, quarantineReason = "CONTENT_OR_AUDIO_INVALID"))
                records.candidate(session.id, session.currentQuestionNumber, session.currentComplexityBand)
                    ?.takeIf { it.poolQuestionId == value.id }
                    ?.let {
                        records.saveCandidate(
                            it.copy(
                                status = "FAILED", leaseUntil = null, poolQuestionId = null,
                                reason = "CANDIDATE_INVALID",
                            ),
                        )
                    }
            }
        }
        return null
    }

    /** 현재 또는 다음 문항에 새 생성 임대를 확보한다. 이미 준비됐거나 만료되지 않은 임대가 있으면 null을 반환한다. */
    private suspend fun claim(session: LevelSession, number: Int, band: Int): Claim? = work.write(session.userId) {
        val latest = records.session(session.id) ?: return@write null
        if (
            latest.status !in LevelSessionService.activeStatuses ||
            latest.currentQuestionNumber > number ||
            number > latest.currentQuestionNumber + 1
        ) return@write null
        val old = records.candidate(session.id, number, band)
        if (old?.status == "READY") return@write null
        if (old?.status == "GENERATING" && old.leaseUntil != null && old.leaseUntil > nowUtc) return@write null
        if (old?.status == "FAILED" && old.leaseUntil != null && old.leaseUntil > nowUtc) return@write null
        val candidate = records.saveCandidate(
            (old ?: LevelCandidate(sessionId = session.id, questionNumber = number, band = band, createdAt = nowUtc))
                .copy(
                    status = "GENERATING", token = UUID.randomUUID().toString(),
                    leaseUntil = nowUtc.plusSeconds(leaseSeconds), attempt = (old?.attempt ?: 0) + 1, reason = null,
                ),
        )

        // 임대 토큰을 확보한 뒤 요청을 구성해 평가 이력과 문항 맥락이 같은 세대를 가리키게 한다.
        val current = records.items(session.id)
        val recent = records.recentItems(session.userId, session.learningLanguage, nowUtc.minusDays(90))
        val previous = current.mapNotNull { item ->
            records.submission(item.id)
                ?.let { records.evaluation(it.id) }?.data?.let { item to it }
        }
        Claim(
            LevelGenerationContext(
                latest, number, band, "lt:${session.uid}:q$number:b$band:${candidate.token}", previous,
                current, recent,
                LevelTestRules.scenarios(
                    session.id, number, current.map { it.data.diversityMetadata.scenarioCategory },
                    recent.map { it.data.diversityMetadata.scenarioCategory },
                ),
                nowUtc, history.context(session.userId, session.learningLanguage, current, recent, nowUtc),
            ),
            candidate,
        )
    }

    /** 확보한 후보의 문항과 필요 음성을 생성한다. 현재 임대에서만 풀에 저장하며 실패·취소 시 같은 임대와 사용하지 않은 음성을 정리한다. */
    private suspend fun generate(claim: Claim): LevelPoolQuestion {
        val ctx = claim.context
        var upload: LevelAudioUpload? = null
        try {
            if (LevelTestRules.requiresAudio(LevelTestRules.slot(ctx.number).itemType)) upload =
                audio.reserveReference(ctx.session.userId)
            val data = ai.generate(ctx, upload)
            LevelQuestionPolicy.validate(data, ctx.session, ctx.number, ctx.band, ctx.scenarios)
            upload?.let { audio.verify(checkNotNull(data.referenceAudio), it) }

            // 문항과 음성 검증이 끝난 뒤에만 후보를 다시 확인해 만료되거나 새 임대에 넘어간 응답을 버린다.
            val pool = work.write(ctx.session.userId) {
                val candidate = records.candidate(ctx.session.id, ctx.number, ctx.band)
                if (
                    candidate == null ||
                    candidate.token != claim.candidate.token ||
                    candidate.status != "GENERATING" ||
                    candidate.leaseUntil == null ||
                    candidate.leaseUntil <= nowUtc
                ) {
                    levelInvalid("만료된 문항 생성 결과입니다. 다시 조회해 주세요.")
                }
                val items = records.items(ctx.session.id)
                if (items.any { it.data.diversityMetadata.contentHash == data.diversityMetadata.contentHash }) {
                    throw LevelTestException("AI_GENERATION_FAILED", 502, "동일한 내용의 문항이 생성되었습니다.")
                }
                val saved = records.savePool(
                    LevelPoolQuestion(
                        originLanguage = ctx.session.originLanguage, learningLanguage = ctx.session.learningLanguage,
                        data = data, createdAt = nowUtc,
                    ),
                )
                if (!saved.active) throw LevelTestException("AI_GENERATION_FAILED", 502, "격리된 문항을 다시 생성했습니다.")
                records.saveCandidate(
                    candidate.copy(status = "READY", token = null, leaseUntil = null, poolQuestionId = saved.id),
                )
                saved
            }
            if (upload != null && pool.data.referenceAudio?.objectKey != upload.objectKey) audio.abandon(
                upload.objectKey,
            )
            return pool
        } catch (failure: Throwable) {
            // 호출자가 취소했어도 아직 소유한 후보와 임시 음성의 정리를 마친 뒤 원래 실패를 전파한다.
            withContext(NonCancellable) {
                runCatching {
                    work.write(ctx.session.userId) {
                        val candidate = records.candidate(ctx.session.id, ctx.number, ctx.band)
                        if (candidate != null && candidate.token == claim.candidate.token) records.saveCandidate(
                            candidate.copy(
                                status = "FAILED", token = null, leaseUntil = nowUtc.plusSeconds(5),
                                reason = "GENERATION_FAILED",
                            ),
                        )
                    }
                }
                upload?.let { runCatching { audio.abandon(it.objectKey) } }
            }
            throw failure
        }
    }

    /** 현재 슬롯의 풀 문항을 세션에 연결한다. 같은 슬롯이 이미 등록돼 있으면 기존 것을 반환하고 위치나 난이도가 바뀌면 거절한다. */
    private suspend fun attach(session: LevelSession, pool: LevelPoolQuestion): LevelItem {
        val result = work.write(session.userId) {
            val latest = LevelSessionService.owned(records, session.userId, session.id)
            if (
                latest.status != LevelTestSessionStatus.IN_PROGRESS ||
                latest.currentQuestionNumber != session.currentQuestionNumber ||
                latest.currentComplexityBand != session.currentComplexityBand
            ) {
                levelInvalid("세션의 현재 문항이 변경되었습니다.")
            }
            records.itemAt(session.id, session.currentQuestionNumber)?.let { return@write it }
            val data = rebound(pool.data, session, session.currentQuestionNumber)
            val item = records.saveItem(
                LevelItem(
                    sessionId = session.id, questionNumber = session.currentQuestionNumber, data = data,
                    poolQuestionId = pool.id, createdAt = nowUtc,
                ),
            )
            history.register(session, item, nowUtc)
            records.saveSession(latest.copy(lastActivityAt = nowUtc))
            item
        }

        // 현재 슬롯을 저장한 뒤 다음 문제 후보를 예약해 선행 문제와 이력의 기준을 보존한다.
        schedulePrefetch(session, result)
        return result
    }

    /** 선택된 문항을 기준으로 다음 난이도의 후보를 DB에 예약한다. 미리받기가 꺼져 있거나 마지막 문항이면 끝낸다. */
    private suspend fun schedulePrefetch(session: LevelSession, item: LevelItem) {
        if (!prefetchEnabled || item.questionNumber >= LevelTestRules.TOTAL) return
        work.write(session.userId) {
            val latest = records.session(session.id) ?: return@write
            if (latest.status !in LevelSessionService.activeStatuses) return@write
            val number = item.questionNumber + 1
            LevelTestRules.candidateBands(item.data.complexityBand, item.data.answerMode == LevelTestAnswerMode.CHOICE)
                .forEach { band ->
                    if (records.candidate(session.id, number, band) == null) records.saveCandidate(
                        LevelCandidate(
                            sessionId = session.id, questionNumber = number, band = band, createdAt = nowUtc,
                        ),
                    )
                }
        }
    }

    /** DB의 대기 후보를 회수해 적격한 한 건을 생성한다. 진행 상태가 바뀌었거나 재시도가 끝난 후보는 만료 처리한다. */
    suspend fun prefetchOnce() {
        if (!prefetchEnabled) return
        val queue = work.read { records.queuedCandidates(20) }
        for (candidate in queue) {
            val session = work.read { records.session(candidate.sessionId) } ?: continue
            if (session.status !in LevelSessionService.activeStatuses || candidate.questionNumber < session.currentQuestionNumber || (candidate.attempt >= 3 && (candidate.leaseUntil == null || candidate.leaseUntil <= work.read { nowUtc }))) {
                work.write(null) {
                    records.candidate(session.id, candidate.questionNumber, candidate.band)
                        ?.let { records.saveCandidate(it.copy(status = "EXPIRED", token = null, leaseUntil = null)) }
                }
                continue
            }

            // 더 이상 의미 없는 후보를 정리한 뒤 사용자 평가 설정을 확인하고 새 생성에 들어간다.
            val policy = context.current(session.userId)
            if (!policy.aiEvaluationEnabled) return
            val claimed = claim(session, candidate.questionNumber, candidate.band) ?: continue
            try {
                generate(claimed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { /* 실패는 후보에 기록하며 다음 요청에서 복구한다. */
            }
            return
        }
    }

    /** 후보 내용과 음성 파일이 현재 세션·슬롯에 맞는지 확인한다. 계약 위반은 false이며 취소와 그 밖의 오류는 전파한다. */
    private suspend fun healthy(
        data: LevelQuestionData, session: LevelSession, number: Int, band: Int, scenarios: List<String>,
    ): Boolean {
        return try {
            LevelQuestionPolicy.validate(data, session, number, band, scenarios)
            // 내용이 문제 유형에 맞는 경우에만 그 유형에 필요한 음성이 남아 있는지 검사한다.
            !LevelTestRules.requiresAudio(data.itemType) || (data.referenceAudio != null && audio.healthy(
                data.referenceAudio.objectKey,
            ))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LevelTestException) {
            if (failure.code == "AI_SCHEMA_INVALID") false else throw failure
        }
    }

    companion object {
        fun rebound(data: LevelQuestionData, session: LevelSession, number: Int) =
            data.copy(sessionId = session.id, questionNumber = number, totalQuestions = LevelTestRules.TOTAL)
    }
}
