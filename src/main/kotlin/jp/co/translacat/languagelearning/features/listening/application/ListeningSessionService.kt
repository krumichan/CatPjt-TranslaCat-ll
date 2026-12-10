package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningAudioUploadPolicy
import jp.co.translacat.languagelearning.features.listening.domain.policy.ListeningTaskSelectionPolicy
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.*

/** 세션 선택·점진적 문항 연결과 답변 저장의 상태/사용자 경계를 소유한다. */
internal class ListeningSessionService(
    private val work: ListeningUnitOfWork, private val settings: SettingsServiceOperations,
    private val publication: AutoPracticePublication? = null,
) {
    /**
     * 공개된 사용자 세트의 듣기 세션을 시작하거나 같은 멱등 요청의 기존 세션을 반환한다.
     * 다른 요청 내용에 키를 재사용하거나 같은 유형의 세션이 진행 중이면 업무 오류가 발생한다.
     */
    suspend fun create(
        userId: Long, setId: Long, selected: List<ListeningTaskType>?, idempotencyKey: String?,
    ): ListeningSessionState {
        val policy = settings.listeningPolicy()
        val revision = settings.userSnapshot(userId).result.settings.updatedAt
        val key = key(idempotencyKey)
        return work.write(userId) {
            // 요청 모드·payload를 먼저 고정하고 동일 key의 다른 payload를 거절한다.
            val set = set(userId, setId) ?: missing("LANGUAGE_LEARNING_DAILY_SET_NOT_FOUND")
            set.request.autoPracticeReference()?.let { publication?.openedDate(userId, it, nowUtc.toInstant(ZoneOffset.UTC)) }
            val pair = ConfiguredLanguagePair(set.originLanguage, set.learningLanguage)
            val tasks = ListeningTaskSelectionPolicy.validateForMode(
                set.learningMode,
                selected?.takeIf { it.isNotEmpty() } ?: ListeningTaskSelectionPolicy.tasksForMode(set.learningMode),
            )
            val previous = sessions(userId)
            previous.firstOrNull { it.idempotencyKey == key }?.let { existing ->
                if (existing.setId != setId || existing.selectedTaskTypes != tasks) invalid(
                    "LISTENING_IDEMPOTENCY_CONFLICT",
                )
                rememberSelection(userId, revision, tasks)
                return@write synchronize(existing, set, policy)
            }

            // 같은 언어·유형의 공식 세션만 충돌한다. 다른 유형의 진행과 답안은 보존한다.
            previous.filter { it.status == "IN_PROGRESS" }.forEach { active ->
                val source = set(userId, active.setId) ?: return@forEach
                if (source.learningMode != set.learningMode || !pair.matches(source.originLanguage, source.learningLanguage)) {
                    return@forEach
                }
                if (expired(active, policy)) updateSession(
                    active.copy(status = "ABANDONED", lastActivityAt = nowUtc.toString()),
                )
                else invalid("LISTENING_ACTIVE_SESSION_EXISTS")
            }
            if (set.status !in setOf("READY", "PARTIAL", "COMPLETED") ||
                previous.any { it.setId == setId && it.attempts.any { attempt -> attempt.purpose == "OFFICIAL" } }
            ) invalid()
            val items = playable(set)
            if (items.isEmpty()) invalid()
            val session = ListeningSessionState(
                allocateId(), userId, setId, key, tasks,
                nowUtc.toString(), nowUtc.toString(), nowUtc.plusHours(policy.resumeHours.toLong()).toString(),
                attempts = items.map { attempt(it, tasks, "OFFICIAL", 1, "session:$key:item:${it.id}:official") },
            )
            insertSession(session)
            rememberSelection(userId, revision, tasks)
            session
        }
    }

    suspend fun get(userId: Long, id: Long): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, id) ?: missing()
            synchronize(session, checkNotNull(set(userId, session.setId)), policy)
        }
    }

    /** 현재 설정과 같은 언어쌍의 최신 진행 세션을 반환한다. 만료 상태를 정리하고 이어갈 세션이 없으면 null이다. */
    suspend fun active(userId: Long): ListeningSessionState? {
        val policy = settings.listeningPolicy()
        val current = settings.userSnapshot(userId).result.settings
        val origin = current.originLanguage ?: return null
        val learning = current.learningLanguage ?: return null
        val pair = ConfiguredLanguagePair(origin, learning)
        return work.write(userId) {
            // 자동 재개만 현재 설정에 제한한다. 명시 session ID의 조회·재개는 원래 언어로 계속 허용한다.
            val candidates = sessions(userId).filter { it.status == "IN_PROGRESS" }.sortedByDescending { it.lastActivityAt }
            for (active in candidates) {
                val source = set(userId, active.setId) ?: continue
                if (!pair.matches(source.originLanguage, source.learningLanguage)) continue
                val available = synchronize(active, source, policy)
                if (available.status == "IN_PROGRESS") return@write available
            }
            null
        }
    }

    suspend fun resume(userId: Long, id: Long): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val value = session(userId, id) ?: missing()
            if (value.status != "IN_PROGRESS") invalid()
            val synchronized = synchronize(value, checkNotNull(set(userId, value.setId)), policy)
            if (synchronized.status == "ABANDONED") synchronized else updateSession(touch(synchronized, policy))
        }
    }

    /**
     * 제출 전의 선택된 문항에 텍스트 답안과 도움을 보관한다. 해당 사용자의 시도만 수정하며,
     * 완료된 Task나 음성 전용 Task를 텍스트로 수정하면 업무 오류를 반환한다.
     */
    suspend fun answer(
        userId: Long, sessionId: Long, attemptId: Long, task: ListeningTaskType,
        answer: String, assistance: List<ListeningAssistanceUsage>,
    ): ListeningSessionState {
        if (answer.isBlank() ||
            answer.length > 4000 ||
            task == ListeningTaskType.REPEAT_AFTER_AUDIO
        ) invalid()
        validateAssistance(assistance)
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt = mutable(session, attemptId, policy)
            val response = selected(attempt, task)
            if (response.status !in setOf("PENDING", "IN_PROGRESS")) invalid("LISTENING_ITEM_ALREADY_SUBMITTED")

            // 답변과 도움 사용 snapshot을 함께 저장하고 제출한 원문은 더 이상 수정하지 못하게 한다.
            val updated = response.copy(
                answerText = answer.trim(), status = "IN_PROGRESS", revision = response.revision + 1,
                assistanceUsage = assistance,
            )
            val changed =
                replace(session, attempt.copy(tasks = attempt.tasks.map { if (it.id == updated.id) updated else it }))

            // 같은 저장에서 정답 공개와 활동 시간을 반영해, 답안에 기록된 도움과 공개 상태가 어긋나지 않게 한다.
            updateSession(
                touch(if (assistance.any { it.type == "SHOW_ANSWER" }) reveal(changed, attemptId) else changed, policy),
            )
        }
    }

    suspend fun reveal(userId: Long, sessionId: Long, attemptId: Long): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            mutable(session, attemptId, policy)
            updateSession(touch(reveal(session, attemptId), policy))
        }
    }

    /** 아직 수정할 수 있는 문항을 건너뛰고, 선택된 Task와 세션의 진행 상태를 한 번에 갱신한다. */
    suspend fun skip(userId: Long, sessionId: Long, attemptId: Long): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt = mutable(session, attemptId, policy)

            // 선택하지 않은 Task를 보존하고, 포함된 Task와 시도만 건너뜀으로 종료한 뒤 전체 단계를 확인한다.
            val skipped = attempt.copy(
                status = "SKIPPED", submittedAt = nowUtc.toString(),
                tasks = attempt.tasks.map { if (it.status == "NOT_SELECTED") it else it.copy(status = "SKIPPED") },
            )
            updateSession(phase(touch(replace(session, skipped), policy), checkNotNull(set(userId, session.setId))))
        }
    }

    /** 현재 시도의 선택된 Task에 도움 사용을 누적한다. 정답 공개는 별도 경로로 처리한다. */
    suspend fun assistance(userId: Long, sessionId: Long, attemptId: Long, type: String): ListeningSessionState {
        if (type == "SHOW_ANSWER") invalid()
        validateAssistance(listOf(ListeningAssistanceUsage(type)))
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt = mutable(session, attemptId, policy)

            // 선택된 응답만 이력을 변경한다. 같은 도움은 기존 위치에서 제한 횟수까지만 늘린다.
            val tasks = attempt.tasks.map { response ->
                if (response.status == "NOT_SELECTED") response else {
                    val first = response.assistanceUsage.indexOfFirst { it.type == type }
                    val usages = if (first < 0) response.assistanceUsage + ListeningAssistanceUsage(type)
                    else response.assistanceUsage.mapIndexed { index, usage ->
                        if (index == first) usage.copy(count = minOf(usage.count + 1, 100)) else usage
                    }
                    response.copy(assistanceUsage = usages, revision = response.revision + 1)
                }
            }
            updateSession(touch(replace(session, attempt.copy(tasks = tasks)), policy))
        }
    }

    /** 같은 사용자·문항의 제출 전 재생 이벤트를 기록한다. 정규화한 ID가 이미 처리됐으면 저장을 반복하지 않는다. */
    suspend fun playback(userId: Long, sessionId: Long, itemId: Long, attemptId: Long, type: String, eventId: String) {
        val key = eventId.trim()
        if (type !in setOf("NORMAL", "SLOW") || key.isBlank() || key.length > 200) invalid(
            "LISTENING_PLAYBACK_EVENT_INVALID",
        )
        work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt = session.attempts.firstOrNull { it.id == attemptId && it.itemId == itemId } ?: invalid(
                "LISTENING_PLAYBACK_EVENT_INVALID",
            )
            if (attempt.submittedAt != null) invalid("LISTENING_PLAYBACK_EVENT_INVALID")

            // 시도와 재생 가능 상태를 확인한 뒤 중복 키를 검사해, 이미 제출한 시도를 다시 변경하지 않는다.
            if (attempt.playbackEvents.containsKey(key)) return@write
            updateSession(replace(session, attempt.copy(playbackEvents = attempt.playbackEvents + (key to type))))
        }
    }

    /** 선택된 Task의 도움 정보를 갱신한다. 정답 공개가 요청되면 그 Task만 보관하지 않고 문항 전체를 공개한다. */
    suspend fun taskAssistance(
        userId: Long, sessionId: Long, attemptId: Long, task: ListeningTaskType,
        usage: List<ListeningAssistanceUsage>,
    ): ListeningSessionState {
        validateAssistance(usage)
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt = mutable(session, attemptId, policy)
            val response = selected(attempt, task)

            // 정답 공개 도움은 문항 전체를 공개하며 그 외 도움은 해당 Task의 snapshot만 바꾼다.
            val updated = if (usage.any { it.type == "SHOW_ANSWER" }) reveal(session, attemptId)
            else replace(
                session,
                attempt.copy(
                    tasks = attempt.tasks.map {
                        if (it.id == response.id) it.copy(assistanceUsage = usage, revision = it.revision + 1) else it
                    },
                ),
            )
            updateSession(touch(updated, policy))
        }
    }

    /** 공식 문항이 모두 존재하고 종료 상태일 때만 세션을 완료한다. 이미 만료된 세션은 만료 상태를 반환한다. */
    suspend fun complete(userId: Long, sessionId: Long): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val set = checkNotNull(set(userId, session.setId))
            val synchronized = synchronize(session, set, policy)
            if (synchronized.status == "ABANDONED") return@write synchronized
            val official = synchronized.attempts.filter { it.purpose == "OFFICIAL" }
            if ((1..set.targetItemCount).any { index -> official.none { it.itemIndex == index } } ||
                official.any { it.status !in terminal }
            ) invalid()

            // 호출자가 전달한 경과 시간은 사용하지 않고 공식 시도에서 누적한 기존 합계를 유지한다.
            if (synchronized.status in setOf("IN_PROGRESS", "EVALUATING"))
                updateSession(
                    synchronized.copy(status = "COMPLETED", lastActivityAt = nowUtc.toString()),
                ) else synchronized
        }
    }

    /** 본인 세션의 실패한 공식 평가를 다시 예약한다. 반환 순서는 발견한 실패, 다시 예약한 수, 응답별 한도 소진 수다. */
    suspend fun retryFailed(userId: Long, sessionId: Long): Triple<Int, Int, Int> {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            var session = session(userId, sessionId) ?: missing()
            if (session.status !in setOf("COMPLETED", "EVALUATING")) invalid()
            var failed = 0
            var retried = 0
            var exhausted = 0

            // 공식 시도의 실패 Task만 한 transaction에서 예약한다. 성공한 답변·결과는 그대로 보존한다.
            for (original in session.attempts.filter { it.purpose == "OFFICIAL" }) {
                var attempt = original
                for (response in original.tasks.filter { it.status == "EVALUATION_FAILED" }) {
                    failed++
                    if (response.manualRetries >= policy.manualRetryLimit) {
                        exhausted++
                        continue
                    }
                    if (attempt.progressApplied || attempt.manualEvaluationRetries >= policy.manualRetryLimit * 3) invalid()
                    val task = response.copy(
                        status = "EVALUATING", manualRetries = response.manualRetries + 1, evaluationErrorCode = null,
                    )
                    attempt = attempt.copy(
                        status = "EVALUATING", manualEvaluationRetries = attempt.manualEvaluationRetries + 1,
                        tasks = attempt.tasks.map { if (it.id == task.id) task else it },
                    )
                    enqueue(
                        userId, sessionId, "EVALUATE", "listening:response:${task.id}:evaluate:${task.manualRetries}",
                        buildJsonObject {
                            put("attemptId", attempt.id)
                            put("responseId", task.id)
                            put("revision", task.revision)
                        },
                    )
                    retried++
                }
                session = replace(session, attempt)
            }

            // 실제 작업을 예약한 경우에만 세션을 평가 중으로 전환해 다시 할 일이 없는 세션을 유지한다.
            if (retried > 0) updateSession(session.copy(status = "EVALUATING", lastActivityAt = nowUtc.toString()))
            Triple(failed, retried, exhausted)
        }
    }

    /** 제출 전 따라 말하기 녹음을 저장한다. 형식·밀리초 길이와 다시 녹음 한도를 확인한 뒤 응답의 녹음 버전을 갱신한다. */
    suspend fun upload(
        userId: Long, sessionId: Long, attemptId: Long, bytes: ByteArray, contentType: String, durationMs: Int,
    ): ListeningSessionState {
        val policy = settings.listeningPolicy()
        // 파일과 기록 길이는 거래를 열기 전에 확인하고 사용자 소유 시도와 재녹음 횟수는 쓰기 경계에서 대조한다.
        ListeningAudioUploadPolicy.validate(
            bytes, contentType, policy.maxAudioFileBytes, durationMs, policy.repeatAudioMaxSeconds,
        )
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt = mutable(session, attemptId, policy)
            val response = selected(attempt, ListeningTaskType.REPEAT_AFTER_AUDIO)
            val previous = response.audioId?.let { audio(userId, it) }
            val rerecord = previous != null && previous.deletedAt == null
            if (rerecord && response.rerecordCount >= policy.maxRerecordCount) invalid(
                "LISTENING_RERECORD_LIMIT_EXCEEDED",
            )

            // 새 blob의 소유권과 답변 revision을 같은 commit에 저장하고 이전 녹음만 제거한다.
            val id = allocateId()
            val revision = response.revision + 1
            insertAudio(
                ListeningAudioState(
                    id, userId, response.id, revision, contentType,
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(bytes)
                        .joinToString("") { "%02x".format(it) },
                    bytes, nowUtc.plusDays(policy.userAudioRetentionDays.toLong()), null,
                ),
            )
            val changed = response.copy(
                audioId = id, audioDurationMs = durationMs, revision = revision,
                rerecordCount = response.rerecordCount + if (rerecord) 1 else 0, status = "IN_PROGRESS",
            )
            val saved = updateSession(
                touch(
                    replace(
                        session, attempt.copy(tasks = attempt.tasks.map { if (it.id == response.id) changed else it }),
                    ),
                    policy,
                ),
            )

            // 새 응답이 가리키는 녹음을 먼저 저장하고 같은 쓰기에서 기존 녹음만 제거한다.
            if (rerecord) deleteAudio(userId, checkNotNull(previous).id)
            saved
        }
    }

    /** 실패한 한 평가 응답을 원래 입력 버전으로 다시 예약한다. 만료, 재시도 한도 또는 공식 진행도 반영 상태가 허용되지 않으면 실패한다. */
    suspend fun retryEvaluation(
        userId: Long, sessionId: Long, attemptId: Long, task: ListeningTaskType,
    ): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt =
                session.attempts.firstOrNull { it.id == attemptId } ?: missing("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND")
            if (session.status !in setOf("COMPLETED", "EVALUATING") &&
                (session.status != "IN_PROGRESS" || expired(session, policy))
            ) invalid()
            val response = selected(attempt, task)
            if (response.status != "EVALUATION_FAILED" || response.manualRetries >= policy.manualRetryLimit ||
                attempt.progressApplied || attempt.manualEvaluationRetries >= policy.manualRetryLimit * 3
            ) invalid()

            // 원래 답변을 그대로 재평가하고 수동 상한·기존 공식 진행도 중복 방지를 유지한다.
            val retried = response.copy(
                status = "EVALUATING", manualRetries = response.manualRetries + 1, evaluationErrorCode = null,
            )
            val changed = attempt.copy(
                status = "EVALUATING", manualEvaluationRetries = attempt.manualEvaluationRetries + 1,
                tasks = attempt.tasks.map { if (it.id == retried.id) retried else it },
            )
            enqueue(
                userId, sessionId, "EVALUATE", "listening:response:${response.id}:evaluate:${retried.manualRetries}",
                buildJsonObject {
                    put("attemptId", attemptId)
                    put("responseId", response.id)
                    put("revision", response.revision)
                },
            )
            updateSession(
                replace(session, changed).copy(
                    status = if (session.status == "COMPLETED") "EVALUATING" else session.status,
                    lastActivityAt = nowUtc.toString(),
                ),
            )
        }
    }

    /** 선택 응답의 평가 문제를 신고한다. 같은 요청 키로 보낸 신고는 기존 결과를 반환하고 동의받은 유효 녹음의 보존을 연장한다. */
    suspend fun report(
        userId: Long, sessionId: Long, taskId: Long, reason: String, comment: String?, consent: Boolean, key: String,
    ): ListeningReportState {
        if (reason.isBlank() || reason.length > 100 || (comment?.length
                ?: 0) > 2000 || key.isBlank() || key.length > 200
        ) invalid()
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt = session.attempts.firstOrNull { it.tasks.any { task -> task.id == taskId } } ?: missing(
                "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
            )
            val response = attempt.tasks.single { it.id == taskId }
            response.reports.firstOrNull { it.idempotencyKey == key }?.let { return@write it }
            if (response.reports.isNotEmpty()) invalid("LISTENING_REPORT_ALREADY_SUBMITTED")
            if (attempt.answerRevealed || response.status !in setOf("EVALUATED", "NOT_EVALUABLE")) invalid()

            // 동의받은 아직 유효한 녹음만 생성 시점 기준 절대 보존 상한 안에서 연장한다.
            if (consent) {
                val audio = response.audioId?.let { audio(userId, it) }
                if (audio == null || audio.bytes == null || audio.deletedAt != null || audio.retentionUntil < nowUtc)
                    invalid("LISTENING_REPORT_AUDIO_EXPIRED")
                extendAudio(
                    userId, audio.id,
                    minOf(
                        nowUtc.plusDays(policy.reportedAudioRetentionDays.toLong()),
                        LocalDateTime.parse(attempt.startedAt).plusDays(policy.reportedAudioRetentionDays.toLong()),
                    ),
                )
            }

            // 보존 대상이 유효하다고 확인한 뒤에 신고와 녹음 연장을 같은 사용자 상태에 반영한다.
            val report = ListeningReportState(allocateId(), reason, comment, consent, key, nowUtc.toString())
            updateSession(
                replace(
                    session,
                    attempt.copy(
                        tasks = attempt.tasks.map {
                            if (it.id == taskId) it.copy(
                                reports = it.reports + report,
                            ) else it
                        },
                    ),
                ),
            )
            report
        }
    }

    /** 선택한 문항을 밀리초 소요 시간과 함께 제출한다. 제출 가능한 상태와 필수 답변을 확인해 평가 작업을 같은 쓰기에 예약한다. */
    suspend fun submit(userId: Long, sessionId: Long, attemptId: Long, durationMs: Long): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val attempt =
                session.attempts.firstOrNull { it.id == attemptId } ?: missing("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND")
            if (attempt.status != "IN_PROGRESS") return@write session
            mutable(session, attemptId, policy)
            val tasks = attempt.tasks.filter { it.status != "NOT_SELECTED" }
            if (tasks.any {
                    if (it.taskType == ListeningTaskType.REPEAT_AFTER_AUDIO) it.audioId == null
                    else it.answerText.isNullOrBlank()
                }) invalid()

            // 수정 가능한 답변 revision을 고정한 뒤 같은 commit에서 평가 작업을 예약한다.
            val changed = attempt.copy(
                status = "EVALUATING", submittedAt = nowUtc.toString(), actualDurationMs = maxOf(0, durationMs),
                tasks = attempt.tasks.map { if (it.status == "NOT_SELECTED") it else it.copy(status = "EVALUATING") },
            )
            tasks.forEach { response ->
                enqueue(
                    userId, sessionId, "EVALUATE",
                    "listening:response:${response.id}:evaluate:${response.manualRetries}",
                    buildJsonObject {
                        put("attemptId", attempt.id)
                        put("responseId", response.id)
                        put("revision", response.revision)
                    },
                )
            }

            // 평가 작업을 예약한 상태로 세션을 갱신해 최초 단계와 전체 진행 상태가 어긋나지 않게 한다.
            val updated = touch(replace(session, changed), policy)
            val set = checkNotNull(set(userId, session.setId))
            updateSession(phase(updated, set))
        }
    }

    /** 공식 시도가 종료된 문항을 다시 연습한다. 요청 키의 문항·선택 Task를 대조하고 문항별 연습 한도를 적용한다. */
    suspend fun practice(
        userId: Long, sessionId: Long, itemId: Long, tasks: List<ListeningTaskType>?, idempotencyKey: String?,
    ): ListeningSessionState {
        val policy = settings.listeningPolicy()
        return work.write(userId) {
            val session = session(userId, sessionId) ?: missing()
            val official = session.attempts.firstOrNull { it.itemId == itemId && it.purpose == "OFFICIAL" }
                ?: missing("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND")
            if (official.status !in terminal || session.status != "COMPLETED" &&
                (session.status != "IN_PROGRESS" || expired(session, policy))
            ) invalid()

            // 공식 시도와 세션 상태가 확인된 뒤 요청 내용을 고정해 기존 연습 키와 비교한다.
            val selected = ListeningTaskSelectionPolicy.validate(tasks ?: session.selectedTaskTypes)
            val key = idempotencyKey?.trim()?.takeUnless(String::isBlank) ?: "session:$sessionId:item:$itemId:practice"
            if (key.length > 200) invalid()
            session.attempts.firstOrNull { it.idempotencyKey == key }?.let { existing ->
                if (existing.itemId != itemId || existing.tasks.filter { it.status != "NOT_SELECTED" }
                        .map { it.taskType } != selected)
                    invalid("LISTENING_IDEMPOTENCY_CONFLICT")
                return@write session
            }
            if (session.attempts.count { it.itemId == itemId && it.purpose == "PRACTICE" } >= policy.practiceAttemptLimit)
                invalid("LISTENING_PRACTICE_LIMIT_EXCEEDED")
            val item = checkNotNull(set(userId, session.setId)).items.single { it.id == itemId }
            updateSession(session.copy(attempts = session.attempts + attempt(item, selected, "PRACTICE", 2, key)))
        }
    }

    /** 아직 진행 중인 세션에 새 재생 가능 슬롯을 붙인다. 이미 만료된 세션은 종료 상태를 저장하고 문항을 추가하지 않는다. */
    private fun ListeningTransaction.synchronize(
        session: ListeningSessionState, set: ListeningSetState, policy: ListeningPolicy,
    ): ListeningSessionState {
        if (session.status != "IN_PROGRESS") return session
        if (expired(session, policy)) return updateSession(
            session.copy(status = "ABANDONED", lastActivityAt = nowUtc.toString()),
        )

        // 기존 공식 슬롯을 먼저 수집해 교체 문항이나 늦은 준비가 같은 논리 슬롯을 중복 등록하지 않게 한다.
        val indices = session.attempts.filter { it.purpose == "OFFICIAL" }.map { it.itemIndex }.toSet()
        val missing = playable(set).filter { it.index !in indices }
        if (missing.isEmpty()) return session
        return updateSession(
            session.copy(
                attempts = session.attempts + missing.map {
                    attempt(
                        it, session.selectedTaskTypes, "OFFICIAL", 1, "session:${session.id}:item:${it.id}:official",
                    )
                },
            ),
        )
    }

    /** 현재 문항의 정답 공개를 기록하고 선택 Task를 평가 불가 처리한 상태로 시도를 마감한다. 선택하지 않은 Task는 유지한다. */
    private fun ListeningTransaction.reveal(session: ListeningSessionState, attemptId: Long): ListeningSessionState {
        val attempt = session.attempts.single { it.id == attemptId }
        val revealed = attempt.copy(
            answerRevealed = true,
            tasks = attempt.tasks.map {
                if (it.status == "NOT_SELECTED") it else it.copy(
                    status = "NOT_EVALUABLE",
                    assistanceUsage = listOf(ListeningAssistanceUsage("SHOW_ANSWER")),
                )
            },
        )

        // 정답 공개 표시와 평가 제외를 먼저 반영해야 마감 때 공식 평가로 집계되지 않는다.
        return ListeningAttemptFinalizer.finalize(this, replace(session, revealed), attemptId)
    }

    private fun ListeningTransaction.playable(set: ListeningSetState) = set.items.filter { it.status == "READY" }
        .groupBy { it.index }.values.mapNotNull { items -> items.maxByOrNull { it.replacementSequence } }
        .filter { item ->
            item.audioId?.let { audio(set.userId, it) }
                ?.let { it.bytes != null && it.retentionUntil > nowUtc } == true
        }
        .sortedBy { it.index }

    private fun ListeningTransaction.attempt(
        item: ListeningItemState, selected: List<ListeningTaskType>, purpose: String, number: Int, key: String,
    ) =
        ListeningAttemptState(
            allocateId(), item.id, item.index, number, purpose, nowUtc.toString(),
            ListeningTaskType.entries.map {
                ListeningResponseState(
                    allocateId(), it, if (it in selected) "PENDING" else "NOT_SELECTED",
                )
            },
            idempotencyKey = key,
        )

    private fun ListeningTransaction.mutable(
        session: ListeningSessionState, id: Long, policy: ListeningPolicy,
    ): ListeningAttemptState {
        val attempt = session.attempts.firstOrNull { it.id == id } ?: missing("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND")
        if (!(attempt.purpose == "PRACTICE" && session.status == "COMPLETED")) {
            if (session.status != "IN_PROGRESS") invalid()
            if (expired(session, policy)) invalid("LISTENING_SESSION_EXPIRED")
        }
        if (attempt.status != "IN_PROGRESS") invalid("LISTENING_ITEM_ALREADY_SUBMITTED")
        return attempt
    }

    private fun selected(attempt: ListeningAttemptState, task: ListeningTaskType) =
        attempt.tasks.firstOrNull { it.taskType == task && it.status != "NOT_SELECTED" } ?: invalid()

    private fun replace(session: ListeningSessionState, attempt: ListeningAttemptState) =
        session.copy(attempts = session.attempts.map { if (it.id == attempt.id) attempt else it })

    private fun ListeningTransaction.touch(session: ListeningSessionState, policy: ListeningPolicy) =
        if (session.status == "IN_PROGRESS") session.copy(
            lastActivityAt = nowUtc.toString(),
            resumableUntil = nowUtc.plusHours(policy.resumeHours.toLong()).toString(),
        ) else session

    private fun ListeningTransaction.expired(session: ListeningSessionState, policy: ListeningPolicy) =
        session.status == "IN_PROGRESS" && LocalDateTime.parse(session.lastActivityAt)
            .plusHours(policy.resumeHours.toLong()) < nowUtc

    /** 모든 목표 슬롯이 붙은 경우 공식 시도의 상태를 집계해 완료 또는 평가 중을 반환한다. 슬롯이 비면 현재 단계를 유지한다. */
    private fun phase(session: ListeningSessionState, set: ListeningSetState): ListeningSessionState {
        val official = session.attempts.filter { it.purpose == "OFFICIAL" }
        if (!(1..set.targetItemCount).all { index -> official.any { it.itemIndex == index } }) return session

        // 모든 슬롯이 존재한다는 조건을 충족한 뒤에만 종료나 평가 중으로 전환한다.
        return when {
            official.all { it.status in terminal } -> session.copy(status = "COMPLETED")
            official.all { it.status in terminal || it.status in setOf("EVALUATING", "SUBMITTED") } -> session.copy(
                status = "EVALUATING",
            )

            else -> session
        }
    }

    private fun validateAssistance(values: List<ListeningAssistanceUsage>) {
        if (values.size > 20 || values.any {
                it.type !in setOf(
                    "REPLAY", "SLOW_PLAYBACK", "TOPIC_HINT", "KEYWORD_HINT", "SHOW_ANSWER",
                ) || it.count !in 1..100
            }) invalid()
    }

    private fun key(value: String?) = (value?.trim()?.takeUnless(String::isBlank) ?: UUID.randomUUID()
        .toString()).also { if (it.length > 200) invalid() }

    private fun invalid(code: String = "LISTENING_INVALID_STATE"): Nothing =
        throw LearningBusinessException(code, "Listening 요청 상태가 올바르지 않습니다.")

    private fun missing(code: String = "SESSION_NOT_FOUND"): Nothing =
        throw LearningBusinessException(code, "Listening 학습 기록을 찾을 수 없습니다.")

    private val terminal = setOf("EVALUATED", "NOT_EVALUABLE", "SKIPPED")
}
