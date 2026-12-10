package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.speaking.domain.*
import kotlinx.serialization.Serializable
import java.util.*

@Serializable
internal data class SpeakingUploadRequest(
    val turnIndex: Int,
    val idempotencyKey: String? = null,
    val problemIndex: Int? = null,
    val attemptIndex: Int? = null,
)

internal data class SpeakingTurnClaim(
    val userId: Long,
    val session: SpeakingSessionRecord,
    val turn: SpeakingTurnRecord,
    val token: String,
    val rerecord: Boolean,
)

// 발화 턴의 업로드 권한·처리 리스·공개 결과를 학습자 단위 쓰기 경계에서 업데이트한다.
internal class SpeakingTurnState(private val work: SpeakingUnitOfWork) {
    /**
     * 활성 세션의 다음 턴에 10분 업로드 권한을 발급한다.
     * 세션·순서·낭독 슬롯과 사용량 검사를 통과한 동일 요청은 기존 턴을 반환한다. 잘못된 순서나 이미 점유된 턴은 [SpeakingFailure]로 알린다.
     */
    suspend fun grant(userId: Long, sessionId: Long, request: SpeakingUploadRequest): SpeakingTurnRecord =
        work.write(userId) {
            // 이전에 발급한 권한을 재사용하더라도 현재 세션과 다음 턴의 낭독 슬롯 정책부터 확인한다.
            val session = activeSession(userId, sessionId)
            val turns = records.turns(sessionId)
            val readAloud = session.snapshot.practiceMode == SpeakingPracticeMode.READ_ALOUD
            val expected = if (readAloud) (turns.maxOfOrNull { it.turnIndex } ?: 0) + 1 else session.completedTurns + 1
            if (
                request.idempotencyKey.isNullOrBlank()
                || request.turnIndex != expected
                || request.turnIndex > session.snapshot.maxTurns
            ) {
                throw SpeakingFailure("INVALID_TURN_ORDER")
            }
            if (readAloud) validateSlot(session, request, turns)
            else if (request.problemIndex != null || request.attemptIndex != null) throw SpeakingFailure(
                "INVALID_TURN_ORDER",
            )
            if (session.totalDurationSeconds >= session.snapshot.policy.maxSessionSeconds) throw SpeakingFailure(
                "SESSION_NOT_ACTIVE",
            )

            // 동일 키를 먼저 찾아야 이미 허가된 요청을 다음 중복 턴 검사에서 거절하지 않는다.
            turns.firstOrNull { it.idempotencyKey == request.idempotencyKey }?.let { return@write it }
            if (turns.any { it.turnIndex == request.turnIndex }) throw SpeakingFailure("TURN_ALREADY_EXISTS")

            // 새 턴에만 임시 업로드 권한을 붙인다. 음성 및 평가 결과는 후속 단계에서 저장한다.
            records.saveTurn(
                SpeakingTurnRecord(
                    sessionId = sessionId, turnIndex = request.turnIndex,
                    idempotencyKey = request.idempotencyKey, problemIndex = request.problemIndex,
                    attemptIndex = request.attemptIndex,
                    uploadToken = UUID.randomUUID().toString(), uploadExpiresAt = nowUtc.plusMinutes(10),
                ),
            )
        }

    /**
     * 제출 전 낭독 턴의 녹음 리비전을 올리고 새 업로드 토큰을 발급한다.
     * 활성 세션이나 대상 턴을 찾을 수 없거나 이미 제출했다면 [SpeakingFailure]를 던진다. 발급만으로 종전 평가 결과를 교체하지 않는다.
     */
    suspend fun rerecordGrant(userId: Long, sessionId: Long, turnId: Long): SpeakingTurnRecord = work.write(userId) {
        // 세션의 낭독 모드와 제출 여부를 먼저 확인해 확정된 증거의 토큰을 바꿀 수 없게 한다.
        val session = activeSession(userId, sessionId)
        if (session.snapshot.practiceMode != SpeakingPracticeMode.READ_ALOUD) throw SpeakingFailure(
            "INVALID_TURN_ORDER",
        )
        val turn = ownedTurn(sessionId, turnId)
        requireUnsubmitted(session, turn, "TURN_PROCESSING")

        // 새 토큰을 발급한 뒤에도 성공 결과가 도착하기 전까지 기존 음성과 평가 근거를 보존한다.
        records.saveTurn(
            turn.copy(
                recordingRevision = turn.recordingRevision + 1,
                uploadToken = UUID.randomUUID().toString(), uploadExpiresAt = nowUtc.plusMinutes(10),
            ),
        )
    }

    /**
     * 활성 세션의 제출 전 턴을 평가 근거에서 제외하고 변경된 턴을 반환한다.
     * 이미 공개 가능한 READY 턴은 EXCLUDED로 바뀐다. 종료된 세션 또는 제출이 확정된 낭독 문제는 거부한다.
     */
    suspend fun exclude(userId: Long, sessionId: Long, turnId: Long): SpeakingTurnRecord = work.write(userId) {
        // 제출된 문제나 완료 세션의 증거 집합은 사후 변경하지 않는다.
        val session = records.session(userId, sessionId) ?: throw SpeakingFailure("SESSION_NOT_FOUND")
        if (!session.active) throw SpeakingFailure("SESSION_NOT_ACTIVE")
        val turn = ownedTurn(sessionId, turnId)
        requireUnsubmitted(session, turn, "SESSION_NOT_ACTIVE")

        // 준비가 끝난 턴만 공개 상태를 바꾼다. 처리 중인 턴에는 평가 제외 표시를 남긴다.
        records.saveTurn(
            turn.copy(
                excludedFromEvaluation = true,
                status = if (turn.status == SpeakingTurnStatus.READY) SpeakingTurnStatus.EXCLUDED else turn.status,
            ),
        )
    }

    /**
     * 최초 업로드·재녹음·수동 재시도의 실행 권리를 획득한다.
     * 현재 상태에서 이미 끝났거나 중복된 시도는 null을 반환한다. 유효한 실행 권리나 허용량을 얻지 못한 요청은 [SpeakingFailure]로 거부한다.
     * 성공 시 받은 토큰과 녹음 리비전을 이후 음성 저장·결과 공개에 그대로 넘겨야 한다.
     */
    suspend fun claim(
        userId: Long,
        sessionId: Long,
        turnId: Long,
        uploadToken: String?,
        rerecord: Boolean,
        manualRetry: Boolean = false,
        incomingDurationSeconds: Double? = null,
    ): SpeakingTurnClaim? = work.write(userId) {
        // 사용자·세션·턴을 먼저 대조해야 다른 세션이나 제출 완료 턴에 모델 실행을 예약하지 않는다.
        val session = activeSession(userId, sessionId)
        val turn = ownedTurn(sessionId, turnId)
        requireUnsubmitted(session, turn, "TURN_PROCESSING")

        // 요청 방식별로 중복은 건너뛰고, 진행 상태나 재시도 한도에 어긋난 요청은 오류로 알린다.
        if (!rerecord && !manualRetry && turn.status != SpeakingTurnStatus.AWAITING_UPLOAD) return@write null
        if (manualRetry && turn.status in setOf(
                SpeakingTurnStatus.READY, SpeakingTurnStatus.EXCLUDED,
            )
        ) return@write null
        if (manualRetry && turn.status == SpeakingTurnStatus.PROCESSING) return@write null
        if (
            manualRetry
            && turn.status !in setOf(SpeakingTurnStatus.FAILED, SpeakingTurnStatus.PARTIAL_FAILURE)
        ) {
            throw SpeakingFailure("TURN_PROCESSING")
        }
        if (manualRetry && turn.manualRetryCount >= session.snapshot.policy.manualRetryLimitPerStage) {
            throw SpeakingFailure("TURN_PROCESSING")
        }

        // 재녹음은 낭독 문제의 기존 시도만 이어받는다. 아직 업로드·실행 중이면 새 실행을 열지 않는다.
        if (rerecord) {
            if (
                session.snapshot.practiceMode != SpeakingPracticeMode.READ_ALOUD
                || turn.problemIndex == null
                || turn.attemptIndex == null
            ) {
                throw SpeakingFailure("INVALID_AUDIO")
            }
            if (turn.status in setOf(
                    SpeakingTurnStatus.PROCESSING, SpeakingTurnStatus.AWAITING_UPLOAD,
                )
            ) throw SpeakingFailure("TURN_PROCESSING")
        }

        // 신규 업로드의 토큰과 기존 실행 리스를 확인한 뒤에만 같은 턴의 실행권을 다시 예약할 수 있다.
        if (!manualRetry && !turn.tokenValid(uploadToken, nowUtc)) throw SpeakingFailure("AUDIO_UPLOAD_EXPIRED")
        if (turn.executionToken != null && turn.executionLeaseUntil?.isAfter(nowUtc) == true) throw SpeakingFailure(
            "TURN_PROCESSING",
        )

        // 기존 사용자 음성이 없는 새 업로드에만 일일 음성 예산을 대조한다.
        if (incomingDurationSeconds != null && records.audio(session.id, turn.id, "USER") == null) {
            SpeakingSessionPolicy.requireTurnAllowed(
                records.sessions(userId, session.learningDate, session.learningDate)
                    .sumOf { it.totalDurationSeconds },
                Math.round(incomingDurationSeconds), session.snapshot.policy,
            )
        }

        // 재녹음 중에도 기존 READY 결과는 유지한다. 공개 상태 변경은 성공 결과 적용 시점에 한다.
        val token = UUID.randomUUID().toString()
        val policy = session.snapshot.policy
        // 소유권 lease는 원본 STT·대화·TTS의 세 단계별 최대 시도 예산을 모두 포함한다.
        val duration = (policy.sttTimeoutSeconds + policy.ttsTimeoutSeconds + 30) * (minOf(
            2, policy.automaticRetryLimitPerStage,
        ) + 1)
        val claimed = records.saveTurn(
            turn.copy(
                executionToken = token, executionLeaseUntil = nowUtc.plusSeconds(duration.toLong()),
                status = if (rerecord) turn.status else SpeakingTurnStatus.PROCESSING,
                manualRetryCount = turn.manualRetryCount + if (manualRetry) 1 else 0,
            ),
        )
        SpeakingTurnClaim(userId, session, claimed, token, rerecord)
    }

    /**
     * 초기 업로드의 사용자 음성과 발화 길이·보조 사용 정보를 같은 쓰기 경계에 보존한다.
     * 턴을 잃었거나 실행 토큰·리비전이 바뀌면 false를 반환한다. 재녹음 후보는 publish에서만 기존 음성과 교체할 수 있다.
     */
    suspend fun saveUpload(
        claim: SpeakingTurnClaim, audio: SpeakingAudioRecord, duration: Double,
        assistance: List<SpeakingAssistanceType>,
    ): Boolean = work.write(claim.userId) {
        val turn = records.turn(claim.session.id, claim.turn.id) ?: return@write false
        if (!owns(turn, claim)) return@write false

        // 최초 업로드는 후속 단계 재시도를 위해 보존하고, 재녹음 파일은 성공 시에만 공개한다.
        check(
            !claim.rerecord && audio.sessionId == turn.sessionId && audio.turnId == turn.id &&
                audio.recordingRevision == turn.recordingRevision && audio.role == "USER",
        )
        records.saveAudio(audio)
        records.saveTurn(
            turn.copy(content = turn.content.copy(durationSeconds = duration, assistanceUsage = assistance)),
        )
        true
    }

    /**
     * 성공 결과와 같은 리비전의 음성을 공개하고 세션 집계와 사용량을 기록한다.
     * 작업 권한이 사라졌거나 세션이 종료되면 false를 반환한다. 제출된 낭독 문제의 확정 근거는 바꿀 수 없다.
     */
    suspend fun publish(
        claim: SpeakingTurnClaim, content: SpeakingTurnContent, summary: String?,
        audio: List<SpeakingAudioRecord> = emptyList(),
    ): Boolean = work.write(claim.userId) {
        // 늦은 실행·재녹음 응답은 token과 revision이 모두 일치할 때만 반영한다.
        val session = records.session(claim.userId, claim.session.id) ?: return@write false
        val turn = records.turn(session.id, claim.turn.id) ?: return@write false
        if (!owns(turn, claim) || !session.active) return@write false
        requireUnsubmitted(session, turn, "TURN_PROCESSING")

        // 재녹음 성공 때는 집계에 이미 반영된 시간을 먼저 가져와 새 시간을 중복 집계하지 않게 한다.
        val previous =
            if (claim.rerecord && turn.status in setOf(SpeakingTurnStatus.READY, SpeakingTurnStatus.EXCLUDED))
                turn.content.durationSeconds else null

        // 모든 음성의 소유 턴과 리비전을 확인한 뒤에만 그 결과를 READY로 공개한다.
        audio.forEach {
            check(it.sessionId == session.id && it.turnId == turn.id && it.recordingRevision == turn.recordingRevision)
            records.saveAudio(it)
        }
        records.saveTurn(
            turn.copy(
                status = SpeakingTurnStatus.READY, content = content, completedAt = nowUtc,
                excludedFromEvaluation = if (claim.rerecord) false else turn.excludedFromEvaluation,
                failedStage = null, errorCode = null, errorMessage = null, executionToken = null,
                executionLeaseUntil = null,
                manualRetryCount = if (claim.rerecord) 0 else turn.manualRetryCount,
            ),
        )

        // 확정한 턴을 기준으로 세션 시간·요약과 사용량을 같은 쓰기 경계에서 갱신한다.
        records.saveSession(session.registerTurn(content.durationSeconds, previous, summary, content.usage, nowUtc))
        records.addUsage(session.id, turn.id, content.usage, turn.manualRetryCount, nowUtc)
        true
    }

    /**
     * STT를 얻은 뒤 후속 단계가 실패한 시도의 결과와 사용량을 기록한다.
     * 턴이 없거나 실행권이 바뀌면 false를 반환한다. 재녹음 실패는 기존 결과를 보존하며, 최초 시도의 부분 결과는 다시 시도할 때 쓸 수 있다.
     */
    suspend fun partial(
        claim: SpeakingTurnClaim, content: SpeakingTurnContent, stage: String, code: String,
        audio: List<SpeakingAudioRecord> = emptyList(),
    ): Boolean = work.write(claim.userId) {
        val turn = records.turn(claim.session.id, claim.turn.id) ?: return@write false
        if (!owns(turn, claim)) return@write false

        // 후속 대화/TTS 실패에서도 성공한 STT를 재사용한다. 재녹음 실패는 사용량 외의 기존 결과를 바꾸지 않는다.
        records.addUsage(claim.session.id, turn.id, content.usage, turn.manualRetryCount, nowUtc)
        if (claim.rerecord) {
            records.saveTurn(turn.copy(executionToken = null, executionLeaseUntil = null))
        } else {
            audio.forEach {
                check(
                    it.sessionId == turn.sessionId
                        && it.turnId == turn.id
                        && it.recordingRevision == turn.recordingRevision,
                )
                records.saveAudio(it)
            }
            records.saveTurn(
                turn.copy(
                    status = SpeakingTurnStatus.PARTIAL_FAILURE, content = content,
                    failedStage = stage, errorCode = code, errorMessage = "Speaking Turn 처리 중 일부 단계가 실패했습니다.",
                    executionToken = null, executionLeaseUntil = null,
                ),
            )
        }
        true
    }

    /**
     * 현재 리스의 실패 단계와 공개용 오류 코드를 남기고 실행권을 풀어 준다.
     * 이미 다른 실행이 소유한 턴은 false를 반환한다. 재녹음 실패에서는 종전 결과를 유지한다.
     */
    suspend fun fail(claim: SpeakingTurnClaim, stage: String, code: String): Boolean = work.write(claim.userId) {
        val turn = records.turn(claim.session.id, claim.turn.id) ?: return@write false
        if (!owns(turn, claim)) return@write false

        // 재녹음 실패는 결과를 덮어쓰지 않으며 외부 응답 본문이나 학습자 원문을 오류 열에 저장하지 않는다.
        records.saveTurn(
            if (claim.rerecord) turn.copy(executionToken = null, executionLeaseUntil = null)
            else turn.copy(
                status = SpeakingTurnStatus.FAILED, failedStage = stage, errorCode = code,
                errorMessage = "Speaking Turn 처리에 실패했습니다.", executionToken = null, executionLeaseUntil = null,
            ),
        )
        true
    }

    /**
     * 만료 후보를 최대 100개 읽고 여전히 만료 상태인 턴만 확정해 변경 건수를 반환한다.
     * 기존 실행의 잠금을 풀고 필요하면 실패로 마감한다. 모델 실행을 만들지 않는다.
     */
    suspend fun recoverExpired(): Int {
        val due = work.read { records.expiredTurns(nowUtc, 100) }

        // 조회 뒤 다른 작업이 갱신할 수 있어 각 사용자의 쓰기 트랜잭션에서 만료를 다시 확인한다.
        var count = 0
        for ((userId, sessionId, turnId) in due) if (work.write(userId) {
                val turn = records.turn(sessionId, turnId) ?: return@write false
                if (turn.executionToken == null || turn.executionLeaseUntil?.isAfter(
                        nowUtc,
                    ) != false
                ) return@write false

                // 프로세스 유실은 새 유료 재시도를 만들지 않는다. 기존 수동 재시도로 복구할 수 있게 실패만 확정한다.
                records.saveTurn(
                    if (turn.status == SpeakingTurnStatus.PROCESSING)
                        turn.copy(
                            status = SpeakingTurnStatus.FAILED, failedStage = "STT",
                            errorCode = "EXECUTION_LEASE_EXPIRED",
                            errorMessage = "Speaking 처리 연결이 종료되었습니다. 다시 시도해 주세요.", executionToken = null,
                            executionLeaseUntil = null,
                        )
                    else turn.copy(executionToken = null, executionLeaseUntil = null),
                )
                true
            }) count++
        return count
    }

    // 소유 세션을 찾은 뒤 현재 시각의 만료 상태를 기록하고 활성 상태만 작업에 넘긴다.
    private fun SpeakingTransaction.activeSession(userId: Long, sessionId: Long): SpeakingSessionRecord {
        val stored = records.session(userId, sessionId) ?: throw SpeakingFailure("SESSION_NOT_FOUND")

        // 계정별 쓰기 경계에서 재계산해 이미 만료된 세션에 새 턴을 만들 수 없게 한다.
        val session = stored.expireIfNeeded(nowUtc)
        if (session != stored) records.saveSession(session)
        if (!session.active) throw SpeakingFailure("SESSION_NOT_ACTIVE")
        return session
    }

    // 이미 소유자가 확인된 세션 안에서만 턴을 찾고, 없으면 TURN_NOT_FOUND를 발생시킨다.
    private fun SpeakingTransaction.ownedTurn(sessionId: Long, turnId: Long) =
        records.turn(sessionId, turnId) ?: throw SpeakingFailure("TURN_NOT_FOUND")

    // 이미 제출된 낭독 문제의 근거가 바뀌지 않도록 호출 단계의 오류 코드로 변경을 거부한다.
    private fun SpeakingTransaction.requireUnsubmitted(
        session: SpeakingSessionRecord, turn: SpeakingTurnRecord, code: String,
    ) {
        if (
            session.snapshot.practiceMode == SpeakingPracticeMode.READ_ALOUD
            && turn.problemIndex != null
            && records.result(session.id, turn.problemIndex) != null
        ) throw SpeakingFailure(code)
    }

    // 낭독 문제와 시도 번호가 현재 미제출 문제의 다음 슬롯인지 확인한다.
    private fun SpeakingTransaction.validateSlot(
        session: SpeakingSessionRecord, request: SpeakingUploadRequest, turns: List<SpeakingTurnRecord>,
    ) {
        val problem = request.problemIndex ?: throw SpeakingFailure("INVALID_TURN_ORDER")
        val attempt = request.attemptIndex ?: throw SpeakingFailure("INVALID_TURN_ORDER")
        val problemCount = session.snapshot.readAloudProblemCount
        if (problem !in 1..problemCount || attempt !in 1..SpeakingSessionPolicy.READ_ALOUD_MAX_ATTEMPTS_PER_ITEM) {
            throw SpeakingFailure("INVALID_TURN_ORDER")
        }

        // 번호 범위가 유효해도 확정된 문제는 건너뛴다. 미제출 문제에 한해 시도 순서를 검사한다.
        val submitted = records.results(session.id).filter { it.problemIndex > 0 }.map { it.problemIndex }.toSet()
        if (problem != (submitted.size + 1).coerceAtMost(problemCount) || problem in submitted) throw SpeakingFailure(
            "INVALID_TURN_ORDER",
        )

        // 이미 예약된 슬롯의 오류와 새 시도 번호의 순서 오류를 구분한다.
        if (turns.any { it.problemIndex == problem && it.attemptIndex == attempt }) throw SpeakingFailure(
            "TURN_ALREADY_EXISTS",
        )
        if (attempt != turns.count { it.problemIndex == problem } + 1) throw SpeakingFailure("INVALID_TURN_ORDER")
    }

    // 실행 토큰과 녹음 리비전을 함께 대조해 늦게 돌아온 결과를 새 녹음에 섞지 않는다.
    private fun owns(turn: SpeakingTurnRecord, claim: SpeakingTurnClaim) =
        turn.executionToken == claim.token && turn.recordingRevision == claim.turn.recordingRevision
}
