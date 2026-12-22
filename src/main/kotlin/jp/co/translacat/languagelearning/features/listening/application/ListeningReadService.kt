package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.features.settings.domain.policy.UserSettingsPolicy
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 외부 DTO의 상태·필드와 정답 공개 시점을 유지한다. 내부 저장 JSON을 그대로 노출하지 않는다. */
internal class ListeningReadService(
    private val work: ListeningUnitOfWork, private val settings: SettingsServiceOperations,
    private val publication: AutoPracticePublication? = null,
) {
    private val json = Json { encodeDefaults = true }
    private val terminal = setOf("EVALUATED", "NOT_EVALUABLE", "SKIPPED")

    /** 사용자와 세트 ID로 현재 음성 재시도 정책이 반영된 세트 화면을 읽는다. 조회할 수 없으면 세트 미발견 오류를 낸다. */
    suspend fun set(userId: Long, id: Long): JsonObject {
        val policy = settings.listeningPolicy()
        return work.read {
            setView(opened(set(userId, id) ?: missing("LANGUAGE_LEARNING_DAILY_SET_NOT_FOUND")), policy)
        }
    }

    /** 사용자의 세션을 연결된 세트와 함께 읽는다. 세션이 없으면 미발견 오류를 내고, 세트 참조가 깨졌으면 상태 오류를 낸다. */
    suspend fun session(userId: Long, id: Long): JsonObject = work.read {
        val session = session(userId, id) ?: missing()
        sessionView(session, checkNotNull(set(userId, session.setId)))
    }

    /** 사용자의 시도 ID를 소속 세션의 내부 ID로 바꾼다. 다른 소유자의 시도도 문항 미발견 오류로 처리한다. */
    suspend fun sessionForAttempt(userId: Long, id: Long): Long = work.read {
        sessions(userId).firstOrNull { it.attempts.any { value -> value.id == id } }?.id ?: missing(
            "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
        )
    }

    /** 사용자의 과제 응답 ID로 소속 세션의 내부 ID를 찾는다. 일치 응답이 없으면 문항 미발견 오류를 낸다. */
    suspend fun sessionForResponse(userId: Long, id: Long): Long = work.read {
        sessions(userId).firstOrNull { it.attempts.any { value -> value.tasks.any { task -> task.id == id } } }?.id
            ?: missing("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND")
    }

    /** 사용자가 소유한 시도의 결과와 하위 과제를 반환한다. 시도 ID가 사용자 세션에 없으면 문항 미발견 오류를 낸다. */
    suspend fun attempt(userId: Long, id: Long): JsonObject = work.read {
        val session = sessions(userId).firstOrNull { it.attempts.any { value -> value.id == id } } ?: missing(
            "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
        )
        attemptView(userId, session.attempts.single { it.id == id })
    }

    /** 소유한 시도에서 요청한 유형의 응답을 읽는다. 시도 누락은 문항 미발견이고, 유형마다 응답이 하나라는 저장 계약을 따른다. */
    suspend fun task(userId: Long, attemptId: Long, type: ListeningTaskType): JsonObject = work.read {
        val session = sessions(userId).firstOrNull { it.attempts.any { value -> value.id == attemptId } } ?: missing(
            "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
        )
        taskView(userId, session.attempts.single { it.id == attemptId }.tasks.single { it.taskType == type })
    }

    /** 소유한 세션의 문항과 최신 시도를 조회한다. 정답 공개 여부에 따라 본문과 평가 기준을 제한한다. */
    suspend fun item(userId: Long, sessionId: Long, itemId: Long): JsonObject = work.read {
        val session = session(userId, sessionId) ?: missing("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND")

        // 최신 시도를 먼저 정해, 다른 시도에서만 공개된 정답을 현재 화면에 섞지 않는다.
        val attempt = session.attempts.filter { it.itemId == itemId }.maxByOrNull { it.attemptNo } ?: missing(
            "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
        )
        val set = checkNotNull(set(userId, session.setId))
        val item = set.items.single { it.id == itemId }
        val reveal = attempt.answerRevealed || attempt.status in terminal
        val keywords = set.request.getValue("setContext").jsonObject.getValue("selectedKeywords").jsonArray

        // 최종 시도 또는 명시적 정답 공개 전에는 원문·의미·객관식 정답·요약 기준점을 숨긴다.
        buildJsonObject {
            putId("sessionId", sessionId)
            putId("itemId", itemId)
            put("itemIndex", item.index)
            put("status", item.status)
            put("playable", playable(userId, item))
            put(
                "referenceAudioPath",
                "/api/v1/language-learning/listening/items/${LearningPublicId.encode(itemId)}/audio",
            )
            put("audioDurationMs", item.audioDurationMs)
            put(
                "topicHint",
                keywords.map { it.jsonObject }.firstOrNull { it["type"]?.jsonPrimitive?.content == "TOPIC" }
                    ?.get("text")?.jsonPrimitive?.content ?: "Daily Listening",
            )
            put(
                "keywordHints",
                JsonArray(
                    item.content.array("targetKeywords")
                        .map { it.jsonPrimitive.content }
                        .filter(String::isNotBlank)
                        .distinct()
                        .take(5)
                        .map(::JsonPrimitive),
                ),
            )
            put("question", item.content["question"] ?: JsonNull)
            put("options", item.content["options"] ?: JsonArray(emptyList()))
            put("comprehensionFocus", item.content["comprehensionFocus"] ?: JsonNull)
            put("correctOptionKey", if (reveal) item.content["correctOptionKey"] ?: JsonNull else JsonNull)
            put(
                "summaryKeyPoints",
                if (reveal) item.content["summaryKeyPoints"] ?: JsonArray(emptyList()) else JsonArray(emptyList()),
            )
            put("sourceText", if (reveal) item.content.getValue("sourceText") else JsonNull)
            put("referenceMeanings", if (reveal) item.content.getValue("referenceMeanings") else JsonArray(emptyList()))
            put("attempt", attemptView(userId, attempt))
        }
    }

    /** 현재 언어와 학습일에 공개된 듣기 세트별 상태를 반환한다. 학습 언어를 정하지 않은 사용자는 조회할 수 없다. */
    suspend fun todayStatuses(userId: Long): JsonArray {
        val setting = settings.userSnapshot(userId)
        val language = setting.result.settings.learningLanguage ?: missing("LISTENING_SETTING_REQUIRED")
        return work.read {
            // 학습일과 언어가 일치해도 자동 연습의 공개일을 따로 확인해야 예약된 세트가 집계되지 않는다.
            val sets = sets(userId, setting.learningDate).filter { set ->
                val job = set.request.autoPracticeReference()
                set.learningLanguage == language && (
                    job == null ||
                        publication == null ||
                        publication.visibleDate(userId, job, nowUtc.toInstant(ZoneOffset.UTC)) == setting.learningDate
                    )
            }

            // 공개 대상 세트를 고른 뒤 공식 시도만 집계해 복습 중인 기록을 오늘 분량에 더하지 않는다.
            val sessions = sessions(userId)
            JsonArray(
                listOf("DICTATION", "COMPREHENSION", "SUMMARY").map { mode ->
                    val set = sets.firstOrNull { it.learningMode == mode }
                    val session = set?.let { source -> sessions.firstOrNull { it.setId == source.id } }
                    val official = session?.attempts.orEmpty().filter { it.purpose == "OFFICIAL" }
                    buildJsonObject {
                        put("learningMode", mode)
                        putId("dailySetId", set?.id)
                        putId("latestSessionId", session?.id)
                        put("status", set?.status)
                        put("latestSessionStatus", session?.status)
                        put("completedItemCount", set?.completedItemCount ?: 0)
                        put("evaluatedItemCount", session?.evaluatedItemCount ?: 0)
                        put("submittedItemCount", official.count { it.status !in setOf("READY", "IN_PROGRESS") })
                        put("terminalItemCount", official.count { it.status in terminal })
                        put("answerRevealedItemCount", official.count { it.answerRevealed })
                        put("physicalItemCount", set?.items?.size ?: 0)
                        put(
                            "readyItemCount",
                            set?.let { activeItems(it).count { value -> value.status == "READY" } } ?: 0,
                        )
                        put("targetItemCount", set?.targetItemCount ?: 0)
                        put("completed", set?.status == "COMPLETED" || session?.status == "COMPLETED")
                        put("failureReason", set?.generationFailure)
                        put("generationInProgress", set?.let { hasActiveJob(userId, it.id, "GENERATE") } ?: false)
                    }
                },
            )
        }
    }

    /** 사용자 세션의 결과를 반환한다. 공식 시도의 전체 커버리지를 표시하고 완전하게 평가한 점수만 평균에 반영한다. */
    suspend fun result(userId: Long, sessionId: Long): JsonObject = work.read {
        val session = session(userId, sessionId) ?: missing()
        val official = session.attempts.filter { it.purpose == "OFFICIAL" }
        // 평가가 불완전한 문항은 진행량에는 남기되 평균 점수를 낮추는 값으로 계산하지 않는다.
        val scores = official.filter { it.coverage >= 1 }.mapNotNull { it.overallScore }
        buildJsonObject {
            putId("sessionId", sessionId)
            put("status", session.status)
            put("learnedItemCount", session.completedItemCount)
            put("evaluatedItemCount", session.evaluatedItemCount)
            put("averageScore", scores.takeIf { it.isNotEmpty() }?.average())
            put("coverage", official.takeIf { it.isNotEmpty() }?.map { it.coverage }?.average() ?: 0.0)
            put("attempts", JsonArray(ordered(session).map { attemptView(userId, it) }))
        }
    }

    /** 소유한 문항의 참조 음성을 읽는다. 문항 누락은 미발견, 현재 재생할 수 없는 음성은 복습 기한 오류로 처리한다. */
    suspend fun referenceAudio(userId: Long, itemId: Long): ListeningAudioState = work.read {
        val set = sets(userId).firstOrNull { it.items.any { item -> item.id == itemId } } ?: missing(
            "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
        )
        opened(set)
        val item = set.items.single { it.id == itemId }

        // 실제 바이트를 반환하기 전에 문항 상태와 음성 보관 기한을 확인한다.
        if (!playable(userId, item)) expired()
        checkNotNull(audio(userId, checkNotNull(item.audioId)))
    }

    /** 자동 연습이 열린 날짜를 알 수 있으면 응답의 학습일에 반영한다. 날짜를 확인할 수 없으면 저장된 값을 반환한다. */
    private fun ListeningTransaction.opened(set: ListeningSetState): ListeningSetState {
        val job = set.request.autoPracticeReference() ?: return set
        val date = publication?.openedDate(set.userId, job, nowUtc.toInstant(ZoneOffset.UTC)) ?: return set
        return set.copy(learningDate = date.toString())
    }

    /** 사용자의 응답 음성 중 보관 중인 바이트를 반환한다. 누락, 삭제, 기한 만료 모두 같은 음성 오류를 낸다. */
    suspend fun responseAudio(userId: Long, responseId: Long): ListeningAudioState = work.read {
        val response = sessions(userId).flatMap { it.attempts }.flatMap { it.tasks }.firstOrNull { it.id == responseId }
            ?: invalidUserAudio()

        // 소유한 응답에서 얻은 음성 ID로만 저장소를 읽어 다른 사용자의 녹음을 노출하지 않는다.
        val value = response.audioId?.let { audio(userId, it) } ?: invalidUserAudio()
        if (
            value.deletedAt != null ||
            value.bytes == null ||
            value.retentionUntil < nowUtc
        ) invalidUserAudio()
        value
    }

    /** 따라 말하기 응답 ID와 연결된 음성의 길이·재녹음 횟수·보관 기한을 반환한다. */
    suspend fun uploadView(userId: Long, attemptId: Long): JsonObject = work.read {
        val response = sessions(userId).flatMap { it.attempts }.singleOrNull { it.id == attemptId }
            ?.tasks?.single { it.taskType == ListeningTaskType.REPEAT_AFTER_AUDIO } ?: missing(
            "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
        )
        val audio = response.audioId?.let { audio(userId, it) } ?: invalidUserAudio()
        buildJsonObject {
            putId("taskResponseId", response.id)
            put("durationMs", response.audioDurationMs)
            put("rerecordCount", response.rerecordCount)
            put("retentionUntil", audio.retentionUntil.toString())
        }
    }

    /** 소유한 응답에 대해 신고 확인 화면을 만든다. 응답이 없으면 문항 미발견이며, 음성 보관 기한은 동의한 신고에만 포함한다. */
    suspend fun reportView(userId: Long, responseId: Long, report: ListeningReportState): JsonObject = work.read {
        val response =
            sessions(userId).flatMap { it.attempts }.flatMap { it.tasks }.singleOrNull { it.id == responseId }
                ?: missing("LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND")

        buildJsonObject {
            putId("reportId", report.id)
            putId("taskResponseId", responseId)
            put("status", "OPEN")
            put("consentToRetainAudio", report.consentToRetainAudio)
            put(
                "audioRetentionUntil",
                if (report.consentToRetainAudio) response.audioId?.let {
                    audio(
                        userId, it,
                    )?.retentionUntil?.toString()
                } else null,
            )
        }
    }

    /** 이미 정답을 공개한 사용자 시도의 원문과 풀이를 반환한다. 시도가 없거나 공개 처리가 끝나지 않았으면 응답을 만들지 않는다. */
    suspend fun revealView(userId: Long, attemptId: Long): JsonObject = work.read {
        val session =
            sessions(userId).firstOrNull { it.attempts.any { attempt -> attempt.id == attemptId } } ?: missing(
                "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND",
            )
        val attempt = session.attempts.single { it.id == attemptId }

        // 상태 변경은 호출자가 끝냈어야 한다. 확인 후에만 문항의 원문과 풀이를 읽는다.
        check(attempt.answerRevealed)
        val item = checkNotNull(set(userId, session.setId)).items.single { it.id == attempt.itemId }
        buildJsonObject {
            putId("attemptId", attemptId)
            put("sourceText", item.content.getValue("sourceText"))
            put("referenceMeanings", item.content.getValue("referenceMeanings"))
            put("excludedFromProgress", true)
            put("excludedFromProfile", true)
        }
    }

    /** 사용자의 세션·시도 이력을 정답 공개와 음성 보관 상태를 반영해 반환한다. 세션이 없으면 미발견 오류를 낸다. */
    suspend fun history(userId: Long, sessionId: Long): JsonObject = work.read {
        val session = session(userId, sessionId) ?: missing()
        val set = checkNotNull(set(userId, session.setId))

        // 이력 화면도 학습 화면과 동일한 정답 공개 조건을 적용한다.
        buildJsonObject {
            put("session", sessionView(session, set))
            put(
                "attempts",
                JsonArray(
                    ordered(session).map { attempt ->
                        val item = set.items.single { it.id == attempt.itemId }
                        val reveal = attempt.answerRevealed || attempt.status in terminal
                        buildJsonObject {
                            putId("itemId", item.id)
                            put("itemIndex", item.index)
                            put("sourceText", if (reveal) item.content.getValue("sourceText") else JsonNull)
                            put(
                                "referenceMeanings",
                                if (reveal) item.content.getValue("referenceMeanings") else JsonArray(emptyList()),
                            )
                            put("referenceAudio", availability(item.audioId?.let { audio(userId, it) }))
                            put("attempt", attemptView(userId, attempt))
                        }
                    },
                ),
            )
        }
    }

    /**
     * 사용자의 지정 기간 세트, 현재 언어의 평가, 활동 이력을 반환한다. 과제 유형 필터는 활동 이력에 적용한다.
     * 통합 개요에서만 집계에 사용한 현지 날짜를 전달하고 기존 HTTP 응답의 UTC 평가 시각은 그대로 유지한다.
     */
    suspend fun report(
        userId: Long, from: LocalDate, to: LocalDate, task: ListeningTaskType?, includeEvaluationDate: Boolean = false,
    ): JsonObject {
        val active = settings.userSnapshot(userId).result.settings
        return work.read {
            val sets = sets(userId).associateBy { it.id }
            val sessions = sessions(userId)

            // 이력은 모든 언어의 학습일을, 추세는 현재 언어의 실제 평가일을 기준으로 조회한다.
            buildJsonObject {
                put(
                    "sets",
                    JsonArray(
                        sets.values.filter { LocalDate.parse(it.learningDate) in from..to }.map { set ->
                            buildJsonObject {
                                putId("setId", set.id)
                                put("learningLanguage", set.learningLanguage)
                                put("learningDate", set.learningDate)
                                put("completedItemCount", set.completedItemCount)
                                put("targetItemCount", set.targetItemCount)
                            }
                        },
                    ),
                )
                put(
                    "evaluations",
                    JsonArray(
                        evaluations(
                            sessions, sets, active.learningLanguage, from, to, null, active.timezone,
                        ).map { fact ->
                            buildJsonObject {
                                putId("attemptId", fact.attemptId)
                                put("taskType", fact.task.name)
                                put("confidence", fact.record.result.confidence)
                                put("score", fact.record.result.score)
                                put("evaluatedAt", fact.record.evaluatedAt)
                                if (includeEvaluationDate) put("evaluationDate", fact.date.toString())
                                put("metrics", json.encodeToJsonElement(fact.record.result.metrics))
                            }
                        },
                    ),
                )
                put(
                    "history",
                    JsonArray(
                        sessions.filter { session ->
                            LocalDate.parse(sets.getValue(session.setId).learningDate) in from..to &&
                                (task == null || session.attempts.any { attempt ->
                                    attempt.tasks.any { it.taskType == task && it.status != "NOT_SELECTED" }
                                })
                        }.sortedByDescending { it.startedAt }.map { session ->
                            val official = session.attempts.filter { it.purpose == "OFFICIAL" }
                            buildJsonObject {
                                put("activityId", "LISTENING:${LearningPublicId.encode(session.id)}")
                                put("source", "LISTENING")
                                put("learningDate", sets.getValue(session.setId).learningDate)
                                put("originLanguage", ConfiguredLanguagePair.knownLanguage(sets.getValue(session.setId).originLanguage))
                                put("learningLanguage", ConfiguredLanguagePair.knownLanguage(sets.getValue(session.setId).learningLanguage))
                                put("title", "Daily Listening")
                                put("topic", JsonNull)
                                put("durationSeconds", session.actualDurationMs / 1000)
                                put(
                                    "overallScore",
                                    official.mapNotNull { it.overallScore }.takeIf { it.isNotEmpty() }?.average(),
                                )
                                put("completionStatus", session.status)
                                put(
                                    "evaluationStatus",
                                    if (official.all { it.status in terminal }) "COMPLETED" else "PENDING",
                                )
                            }
                        },
                    ),
                )
            }
        }
    }

    /** 현재 언어의 지표, 기간별 점수 추세, 추천을 반환한다. 기간을 생략하면 학습일 기준 30일이며 언어 설정이 필요하다. */
    suspend fun dashboard(userId: Long, from: LocalDate?, to: LocalDate?, task: ListeningTaskType?): JsonObject {
        val snapshot = settings.userSnapshot(userId)
        val end = to ?: snapshot.learningDate
        val start = from ?: end.minusDays(29)
        val language = snapshot.result.settings.learningLanguage ?: missing("LISTENING_SETTING_REQUIRED")
        return work.read {
            val facts = evaluations(
                sessions(userId), sets(userId).associateBy { it.id }, language, start, end, task,
                snapshot.result.settings.timezone,
            )

            // 채점값이 있는 평가만 날짜와 과제별 표본으로 묶어 평균을 계산한다.
            val grouped = facts.filter { it.record.result.score != null }.groupBy { it.date to it.task }

            // 기존 지표 집계와 추천 순서를 그대로 사용하고 표현 DTO만 구성한다.
            buildJsonObject {
                put("learningLanguage", language)
                put("from", start.toString())
                put("to", end.toString())
                put(
                    "metrics",
                    JsonArray(
                        ListeningProfiles.profiles(metricHistory(userId, language), task).map { profile ->
                            buildJsonObject {
                                put("metric", profile.metric)
                                put("score", profile.score)
                                put("sampleCount", profile.sampleCount)
                                put("confidence", profile.confidence)
                                put("weaknessState", profile.weaknessState)
                                put("growthActive", profile.growthActive)
                                put("growthDelta", profile.recentDelta)
                            }
                        },
                    ),
                )
                put(
                    "taskTrends",
                    JsonArray(
                        grouped.entries.sortedWith(compareBy({ it.key.first }, { it.key.second.ordinal }))
                            .map { (key, values) ->
                                buildJsonObject {
                                    put("taskType", key.second.name)
                                    put("date", key.first.toString())
                                    put("averageScore", values.map { checkNotNull(it.record.result.score) }.average())
                                    put("sampleCount", values.size)
                                }
                            },
                    ),
                )
                put(
                    "recommendations",
                    JsonArray(
                        recommendations(userId, language).filter { it.status == "ACTIVE" }
                            .sortedWith(
                                compareBy<ListeningRecommendationState> { it.priority }.thenByDescending { it.createdAt },
                            )
                            .take(2)
                            .map { recommendation ->
                                buildJsonObject {
                                    putId("recommendationId", recommendation.id)
                                    put("targetMetric", recommendation.targetMetric)
                                    put("recommendedActivity", recommendation.recommendedActivity)
                                    put("recommendedTask", recommendation.recommendedTask)
                                    put("reason", recommendation.reason)
                                    put("ctaLabel", recommendation.ctaLabel)
                                    put("priority", recommendation.priority)
                                    put("status", recommendation.status)
                                    put("expiresAt", recommendation.expiresAt)
                                }
                            },
                    ),
                )
            }
        }
    }

    /** 지정 언어와 기간의 평가 지표를 일자·과제·지표별 평균과 표본 수로 반환한다. 점수가 없는 지표는 집계에서 빠진다. */
    suspend fun metricTrends(
        userId: Long, language: String, from: LocalDate, to: LocalDate, task: ListeningTaskType?,
    ): JsonArray {
        // 설정 승격은 조회 트랜잭션 밖에서 끝내고 요청에서 지정한 언어는 그대로 사용한다.
        val timezone = settings.userSnapshot(userId).result.settings.timezone
        val facts = work.read {
            evaluations(sessions(userId), sets(userId).associateBy { it.id }, language, from, to, task, timezone)
        }

        // 표기만 다른 지표가 여러 계열로 나뉘지 않게 그룹을 만들기 전에 이름을 통일한다.
        val grouped = facts.flatMap { fact ->
            fact.record.result.metrics.filter { it.type.isNotBlank() && it.score != null }.map { metric ->
                Triple(fact.date, fact.task, metric.type.trim().uppercase()) to checkNotNull(metric.score)
            }
        }.groupBy({ it.first }, { it.second })

        return JsonArray(
            grouped.entries.sortedWith(compareBy({ it.key.first }, { it.key.second.ordinal }, { it.key.third }))
                .map { (key, scores) ->
                    buildJsonObject {
                        put("taskType", key.second.name)
                        put("metric", key.third)
                        put("date", key.first.toString())
                        put("averageScore", scores.average())
                        put("sampleCount", scores.size)
                    }
                },
        )
    }

    /** 사용자의 추천을 숨기고 처리 시각을 저장한다. 사용자 범위에 추천이 없으면 NoSuchElementException을 낸다. */
    suspend fun dismiss(userId: Long, recommendationId: Long) {
        work.write(userId) {
            val recommendation = recommendation(userId, recommendationId) ?: throw NoSuchElementException()
            saveRecommendation(recommendation.copy(status = "DISMISSED", dismissedAt = nowUtc.toString()))
        }
    }

    /** 공식 미공개 시도의 UTC 평가 시각을 활성 시간대로 환산해 양 끝 날짜를 포함한 평가만 반환한다. */
    private fun evaluations(
        sessions: List<ListeningSessionState>, sets: Map<Long, ListeningSetState>, language: String?,
        from: LocalDate, to: LocalDate, task: ListeningTaskType?, timezone: String,
    ): List<EvaluationFact> = sessions.flatMap { session ->
        if (sets.getValue(session.setId).learningLanguage != language) return@flatMap emptyList()
        session.attempts.filter { it.purpose == "OFFICIAL" && !it.answerRevealed }.flatMap { attempt ->
            attempt.tasks.filter { task == null || it.taskType == task }.flatMap { response ->
                // 체크포인트 이전 JSON에는 마지막 평가 시각만 존재한다. 기록된 시각만 사용한다.
                val records = response.evaluationRecords.ifEmpty {
                    response.evaluation?.let { result ->
                        response.evaluatedAt?.let {
                            listOf(
                                ListeningEvaluationRecord(response.id, it, result),
                            )
                        }
                    }.orEmpty()
                }

                // 학습일과 같은 정책으로 한 번만 환산해 조회 경계와 차트의 날짜가 달라지지 않게 한다.
                records.mapNotNull { record ->
                    if (!record.result.evaluable) return@mapNotNull null
                    val date = UserSettingsPolicy.today(timezone, LocalDateTime.parse(record.evaluatedAt))
                    if (date in from..to) EvaluationFact(attempt.id, response.taskType, record, date) else null
                }
            }
        }
    }.sortedBy { it.record.evaluatedAt }

    private data class EvaluationFact(
        val attemptId: Long, val task: ListeningTaskType, val record: ListeningEvaluationRecord, val date: LocalDate,
    )

    /** 듣기 기능과 생성·재시도·음성 보관에 적용되는 현재 정책을 외부 응답으로 반환한다. */
    suspend fun policy(): JsonObject {
        val value = settings.listeningPolicy()
        return buildJsonObject {
            put("enabled", value.enabled)
            put("defaultItemCount", value.defaultItemCount)
            put("minItemCount", value.minItemCount)
            put("maxItemCount", value.maxItemCount)
            put("hardItemLimit", value.hardItemLimit)
            put("resumeHours", value.resumeHours)
            put("referenceAudioRetentionDays", value.referenceAudioRetentionDays)
            put("userAudioRetentionDays", value.userAudioRetentionDays)
            put("reportedAudioRetentionDays", value.reportedAudioRetentionDays)
            put("automaticRetryLimit", value.automaticRetryLimit)
            put("manualRetryLimit", value.manualRetryLimit)
            put("practiceAttemptLimit", value.practiceAttemptLimit)
            put("profilePolicyVersion", value.profilePolicyVersion)
            put("modelConfigVersion", value.modelConfigVersion)
            put("referenceTtsRegenerationEnabled", value.referenceTtsRegenerationEnabled)
        }
    }

    // 읽기 트랜잭션에서 대표 문항과 현재 정책을 세트 응답으로 조합해 재생·재시도 가능 상태를 전달한다.
    private fun ListeningTransaction.setView(set: ListeningSetState, policy: ListeningPolicy) = buildJsonObject {
        putId("dailySetId", set.id)
        put("learningDate", set.learningDate)
        put("originLanguage", set.originLanguage)
        put("learningLanguage", set.learningLanguage)
        put("learningMode", set.learningMode)
        put("difficulty", set.difficulty)
        put("status", set.status)
        put("targetItemCount", set.targetItemCount)
        put("physicalItemCount", set.items.size)
        put("readyItemCount", activeItems(set).count { it.status == "READY" })
        put("completedItemCount", set.completedItemCount)
        put("failureReason", set.generationFailure)
        put("generationInProgress", hasActiveJob(set.userId, set.id, "GENERATE"))
        put(
            "items",
            JsonArray(
                activeItems(set).map { item ->
                    buildJsonObject {
                        val duration = item.content["durationDemand"] as? JsonObject
                        putId("itemId", item.id)
                        put("itemIndex", item.index)
                        put("replacementSequence", item.replacementSequence)
                        put("status", item.status)
                        put("playable", playable(set.userId, item))
                        put("audioDurationMs", item.audioDurationMs)
                        put(
                            "ttsRetryAllowed",
                            item.status == "NOT_EVALUABLE" &&
                                item.ttsRetries < policy.manualRetryLimit &&
                                item.errorCode !in setOf(
                                    "AUDIO_TOO_SHORT",
                                    "AUDIO_TOO_LONG",
                                ),
                        )
                        put(
                            "durationValidationStatus",
                            when {
                                duration == null -> "LEGACY_UNVALIDATED"; item.status == "READY" -> "VALIDATED"; item.status == "NOT_EVALUABLE" -> "FAILED"; else -> "PENDING"
                            },
                        )
                        put("durationPolicyVersion", duration?.get("policyVersion") ?: JsonNull)
                    }
                },
            ),
        )
    }

    // 같은 트랜잭션에서 읽은 세트와 세션으로 진행·시도·생성 상태가 일관된 화면을 만든다.
    private fun ListeningTransaction.sessionView(session: ListeningSessionState, set: ListeningSetState) =
        buildJsonObject {
            putId("sessionId", session.id)
            putId("dailySetId", set.id)
            put("status", session.status)
            put("selectedTaskTypes", json.encodeToJsonElement(session.selectedTaskTypes))
            put("completedItemCount", session.completedItemCount)
            put("evaluatedItemCount", session.evaluatedItemCount)
            put("actualDurationMs", session.actualDurationMs)
            put("startedAt", session.startedAt)
            put("lastActivityAt", session.lastActivityAt)
            put("resumableUntil", session.resumableUntil)
            put("attempts", JsonArray(ordered(session).map { attemptView(session.userId, it) }))
            put("dailySetStatus", set.status)
            put("targetItemCount", set.targetItemCount)
            put(
                "attachedItemCount",
                session.attempts.filter { it.purpose == "OFFICIAL" }.map { it.itemIndex }.distinct().size,
            )
            put("generationFailureMessage", set.generationFailure)
            put("pendingItemCount", activeItems(set).count { it.status == "TTS_PENDING" })
            put("generationInProgress", hasActiveJob(session.userId, set.id, "GENERATE"))
        }

    // 시도 자체의 채점·재생 기록과 사용자 범위로 읽은 과제 음성 상태를 묶어 반환한다.
    private fun ListeningTransaction.attemptView(userId: Long, attempt: ListeningAttemptState) = buildJsonObject {
        putId("attemptId", attempt.id)
        putId("itemId", attempt.itemId)
        put("attemptNo", attempt.attemptNo)
        put("evaluationPurpose", attempt.purpose)
        put("status", attempt.status)
        put("answerRevealed", attempt.answerRevealed)
        put("contentOverallScore", attempt.contentOverallScore)
        put("listeningIndependenceScore", attempt.listeningIndependenceScore)
        put("overallScore", attempt.overallScore)
        put(
            "playbackSummary",
            buildJsonObject {
                put("normalPlaybackCount", attempt.playbackEvents.values.count { it == "NORMAL" })
                put("slowPlaybackCount", attempt.playbackEvents.values.count { it == "SLOW" })
                put("policyVersion", "listening-independence")
            },
        )
        put("evaluatedTaskCount", attempt.evaluatedTaskCount)
        put("coverage", attempt.coverage)
        put("errorCode", attempt.tasks.firstOrNull { it.evaluationErrorCode != null }?.evaluationErrorCode)
        put("tasks", JsonArray(attempt.tasks.sortedBy { it.taskType.name }.map { taskView(userId, it) }))
        put("itemIndex", attempt.itemIndex)
    }

    // 내부 대기 상태를 화면용 상태로 내보내고, 음성은 같은 조회 시각으로 보관 여부를 계산한다.
    private fun ListeningTransaction.taskView(userId: Long, task: ListeningResponseState) = buildJsonObject {
        val audio = task.audioId?.let { audio(userId, it) }
        putId("taskResponseId", task.id)
        put("taskType", task.taskType.name)
        put("status", if (task.status == "PENDING") "READY" else task.status)
        put("answerText", task.answerText)
        put(
            "audioUploaded",
            audio?.let { it.bytes != null && it.deletedAt == null && it.retentionUntil >= nowUtc } ?: false,
        )
        put("audioDurationMs", task.audioDurationMs)
        put("audioAvailability", availability(audio))
        put("rerecordCount", task.rerecordCount)
        put(
            "assistanceLevel",
            when {
                task.assistanceUsage.any { it.type == "SHOW_ANSWER" } -> "GUIDED"
                task.assistanceUsage.any { it.type in setOf("TOPIC_HINT", "KEYWORD_HINT") } -> "ASSISTED"
                else -> "INDEPENDENT"
            },
        )
        put("assistanceUsage", json.encodeToJsonElement(task.assistanceUsage))
        put("evaluationErrorCode", task.evaluationErrorCode)

        // 이전 평가에 별도 이력 ID가 없으면 기존 응답 ID로 연결해 구형 응답도 표시할 수 있게 한다.
        put(
            "evaluation",
            task.evaluation?.let { result ->
                buildJsonObject {
                    putId("evaluationId", task.evaluationRecords.lastOrNull()?.id ?: task.id)
                    put("taskType", task.taskType.name)
                    put("evaluable", result.evaluable)
                    put("score", result.score)
                    put("confidence", result.confidence)
                    put("reasonCode", result.reasonCode)
                    put("metrics", json.encodeToJsonElement(result.metrics))
                    put("strengths", json.encodeToJsonElement(result.strengths))
                    put("improvements", json.encodeToJsonElement(result.improvements))
                    put("recommendedAnswers", json.encodeToJsonElement(result.recommendedInterpretations))
                    put("evaluatedAt", task.evaluatedAt)
                }
            } ?: JsonNull,
        )
    }

    // 음성 행이 없는 경우와, 행은 있지만 삭제 또는 만료된 경우를 응답의 두 상태로 구분한다.
    private fun ListeningTransaction.availability(audio: ListeningAudioState?) = buildJsonObject {
        val expired = audio?.let { it.deletedAt != null || it.retentionUntil < nowUtc } ?: false
        put("available", audio?.bytes != null && !expired)
        put("expired", expired)
        put("retentionUntil", audio?.retentionUntil?.toString())
        put("deletedAt", audio?.deletedAt?.toString())
    }

    // 준비된 문항에서만 사용자 범위의 음성을 찾아 보관 중인 바이트가 있는지 판단한다.
    private fun ListeningTransaction.playable(userId: Long, item: ListeningItemState) = item.status == "READY" &&
        item.audioId?.let {
            audio(
                userId, it,
            )?.let { value -> value.bytes != null && value.deletedAt == null && value.retentionUntil >= nowUtc }
        } == true

    // 교체 순서대로 접어 문항 번호당 하나를 고른다. 새 교체본이 아직 준비 중이면 이미 재생 가능한 본을 유지한다.
    private fun activeItems(set: ListeningSetState) =
        set.items.sortedBy { it.replacementSequence }.groupBy { it.index }.values.map { items ->
            items.fold(
                items.first(),
            ) { previous, item -> if (item.status == "READY" || previous.status != "READY") item else previous }
        }.sortedBy { it.index }

    // 여러 시도가 있어도 화면에서 문항 순서와 같은 문항의 시도 순서가 유지되게 정렬한다.
    private fun ordered(session: ListeningSessionState) =
        session.attempts.sortedWith(compareBy({ it.itemIndex }, { it.attemptNo }))

    private fun JsonObject.array(key: String) = (this[key] as? JsonArray).orEmpty()
    private fun JsonObjectBuilder.putId(name: String, id: Long?) = put(name, id?.let(LearningPublicId::encode))
    private fun missing(code: String = "SESSION_NOT_FOUND"): Nothing =
        throw LearningBusinessException(code, "Listening 학습 기록을 찾을 수 없습니다.")

    private fun invalidUserAudio(): Nothing =
        throw LearningBusinessException("LISTENING_AUDIO_INVALID", "Listening 사용자 Audio를 찾을 수 없거나 보관 기간이 종료되었습니다.")

    private fun expired(): Nothing =
        throw LearningBusinessException("LANGUAGE_LEARNING_REVIEW_EXPIRED", "Listening Audio 보관 기간이 종료되었습니다.")
}
