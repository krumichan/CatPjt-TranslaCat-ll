package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.autopractice.domain.AutoPracticeArea
import jp.co.translacat.languagelearning.features.autopractice.domain.AutoPracticeJob
import jp.co.translacat.languagelearning.features.growth.application.GrowthProjector
import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthChange
import jp.co.translacat.languagelearning.features.growth.domain.repository.GrowthRepository
import jp.co.translacat.languagelearning.features.keyword.application.KeywordLearningFacts
import jp.co.translacat.languagelearning.features.keyword.application.KeywordOperations
import jp.co.translacat.languagelearning.features.keyword.domain.policy.KeywordSelectionPolicy
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.features.settings.domain.policy.UserSettingsPolicy
import jp.co.translacat.languagelearning.features.speaking.domain.*
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId
import kotlinx.serialization.json.*
import java.time.LocalDate

internal class SpeakingContextService(
    private val settings: SettingsServiceOperations,
    private val keywords: KeywordOperations,
    private val work: SpeakingUnitOfWork,
    private val learningFacts: KeywordLearningFacts,
    private val speakingRecommendedFocus: suspend (Long) -> List<String>,
) {
    /** 일반 시작은 서버의 자동 출제 식별자를 지정할 수 없다. */
    suspend fun create(userId: Long, request: SpeakingCreateRequest): SpeakingSessionRecord {
        if (request.idempotencyKey?.trim()?.startsWith(AUTOMATIC_SPEAKING_KEY_PREFIX, ignoreCase = true) == true) {
            throw SpeakingFailure("LANGUAGE_LEARNING_SETTING_INVALID")
        }
        return createSession(userId, request)
    }

    /** 예약의 말하기 유형과 일련번호로 준비 세션을 저장하거나 재사용한다.
     * 지원하지 않는 학습 유형은 거절한다. 실제 녹음과 일일 학습 시작 기록은 사용자 시작 단계에서 만든다.
     */
    suspend fun createPrepared(userId: Long, job: AutoPracticeJob, ordinal: Int, difficulty: String): SpeakingSessionRecord {
        val mode = when (job.area) {
            AutoPracticeArea.SPEAKING_READ_ALOUD -> SpeakingPracticeMode.READ_ALOUD
            AutoPracticeArea.SPEAKING_GUIDED -> SpeakingPracticeMode.GUIDED
            else -> throw SpeakingFailure("LANGUAGE_LEARNING_SETTING_INVALID")
        }

        // 예약의 유형을 먼저 확인한 뒤 계정과 관리자 정책에 맞는 길이로 준비 입력을 만든다.
        val user = settings.userSnapshot(userId).result.settings
        val admin = settings.adminPolicy()
        val request = SpeakingCreateRequest(
            keywordBasedTopic = true,
            practiceMode = mode,
            conversationStartMode = ConversationStartMode.AI_FIRST,
            correctionMode = CorrectionMode.COACHING,
            targetMinutes = user.dailySpeakingGoalMinutes.coerceIn(admin.minDailySpeakingGoalMinutes, admin.maxDailySpeakingGoalMinutes),
            idempotencyKey = automaticSpeakingKey(job.id) + ordinal,
        )
        return createSession(userId, request, job, difficulty)
    }

    /** 현재 사용자가 시작할 수 있는 예약 말하기 세션을 활성화하고 그날의 키워드 이력을 기록한다.
     * 언어가 바뀌거나 다른 세션과 충돌하거나 시작할 문항이 없으면 오류를 전달한다.
     */
    suspend fun startPrepared(userId: Long, job: AutoPracticeJob): SpeakingSessionRecord {
        val current = settings.userSnapshot(userId)
        val user = current.result.settings
        val admin = settings.adminPolicy()
        if (!admin.speakingEnabled) throw SpeakingFailure("SPEAKING_DISABLED")
        val pair = ConfiguredLanguagePair(job.originLanguage, job.learningLanguage)
        if (!pair.matches(user.originLanguage, user.learningLanguage)) throw SpeakingFailure("SPEAKING_LANGUAGE_CHANGED", 409)

        // 현재 언어와 권한이 맞는 경우에만 사용자 잠금 안에서 기존 활성 세션을 조회한다.
        val key = automaticSpeakingKey(job.id)
        val date = current.learningDate
        return work.write(userId) {
            records.active(userId, pair.originLanguage, pair.learningLanguage)?.let {
                val active = it.expireIfNeeded(nowUtc)
                if (active != it) records.saveSession(active)
                if (active.active && active.createIdempotencyKey.startsWith(key)) return@write active
                if (active.active || active.openingLeaseAlive(nowUtc)) throw SpeakingFailure("SESSION_NOT_ACTIVE")
            }

            // 활성 세션 재사용 여부를 먼저 결정한 다음 일일 한도와 실제 준비된 문항을 확인한다.
            SpeakingSessionPolicy.requireRemainingLimit(records.sessions(userId, date, date).map { it.totalDurationSeconds }, admin)
            val selected = records.plannedSessions(userId, key).firstOrNull {
                it.status == SpeakingSessionStatus.PREPARED && it.openingReady &&
                    pair.matches(it.snapshot.originLanguage, it.snapshot.learningLanguage)
            } ?: throw SpeakingFailure("SESSION_NOT_FOUND", 404)

            // 선택된 문항의 진행 상태와 학습 기준일을 키워드 선택 이력과 함께 확정한다.
            val keywords = selected.snapshot.selectedKeywords.map { it.getValue("canonicalKey").jsonPrimitive.content }
            if (keywords.isNotEmpty()) {
                GrowthProjector(growth.scoped(pair.originLanguage, pair.learningLanguage))
                    .apply(userId, GrowthChange.KeywordsSelected(date, keywords), nowUtc)
            }
            records.saveSession(selected.copy(
                status = SpeakingSessionStatus.IN_PROGRESS, learningDate = date, startedAt = nowUtc, lastActivityAt = nowUtc,
            ))
        }
    }

    /** 두 진입점은 동일한 언어·개인화·관리자 검증으로 일반 세션 또는 준비 원본을 저장한다. */
    private suspend fun createSession(
        userId: Long, request: SpeakingCreateRequest, scheduled: AutoPracticeJob? = null, difficulty: String? = null,
    ): SpeakingSessionRecord {
        // 익일 예약 언어를 먼저 적용하고 같은 멱등 키가 다른 언어 세션을 돌려주지 않게 한다.
        val current = settings.userSnapshot(userId)
        val user = current.result.settings
        UserSettingsPolicy.requireConfigured(user)
        val pair = ConfiguredLanguagePair(checkNotNull(user.originLanguage), checkNotNull(user.learningLanguage))
        if (scheduled != null && !pair.matches(scheduled.originLanguage, scheduled.learningLanguage)) {
            throw SpeakingFailure("SPEAKING_LANGUAGE_CHANGED", 409)
        }
        if (!request.idempotencyKey.isNullOrBlank()) {
            work.read { records.sessionByIdempotency(userId, request.idempotencyKey) }?.let {
                requireLanguage(it, pair)
                return it
            }
        }

        // 현재 설정과 추천 문맥을 준비한다. 실제 선택 결과는 아래 사용자 잠금 안에서 고정한다.
        val admin = settings.adminPolicy()
        SpeakingSessionPolicy.validateCreate(request, admin)
        val date = scheduled?.let { LocalDate.parse(it.learningDate) } ?: current.learningDate
        val candidates = if ((request.keywordBasedTopic || request.topicId != null) && admin.dailyKeywordMaxCount > 0)
            keywords.candidates(userId, learningFacts.hasStartedLearning(userId), date) else emptyList()
        val focus = speakingRecommendedFocus(userId)

        return work.write(userId) {
            // 설정 승격이 겹쳐도 생성할 세션과 같은 언어쌍의 개인화 문맥만 사용한다.
            val sourceGrowth = growth.scoped(user.originLanguage, user.learningLanguage)

            // 사용자 잠금 아래 활성 세션과 일일 한도를 재확인한 후 선택 기록과 세션을 함께 저장한다.
            records.sessionByIdempotency(userId, checkNotNull(request.idempotencyKey))?.let {
                requireLanguage(it, pair)
                return@write it
            }
            if (scheduled == null) {
                SpeakingSessionPolicy.requireRemainingLimit(records.sessions(userId, date, date).map { it.totalDurationSeconds }, admin)
                records.active(userId, pair.originLanguage, pair.learningLanguage)?.let {
                    val active = it.expireIfNeeded(nowUtc)
                    if (active != it) records.saveSession(active)
                    if (active.active || active.openingLeaseAlive(nowUtc)) throw SpeakingFailure("SESSION_NOT_ACTIVE")
                }
            }

            // 선택한 토픽의 사용 가능 언어와 시작 방식을 확인한 뒤 기존 가중치로 키워드를 선택한다.
            val topic = request.topicId?.let {
                records.topic(LearningPublicId.decode(it.toString()))?.takeIf { value -> value.active }
                    ?: throw SpeakingFailure("SPEAKING_TOPIC_NOT_FOUND")
            }
            if (topic?.learningLanguage != null && !topic.learningLanguage.equals(user.learningLanguage, true)) {
                throw SpeakingFailure("SPEAKING_TOPIC_NOT_FOUND")
            }
            val mode = checkNotNull(request.practiceMode)
            val resolved = SpeakingSessionPolicy.resolveStart(
                checkNotNull(request.conversationStartMode), topic?.recommendedStartMode,
            )
            SpeakingSessionPolicy.requireResolvedStart(mode, resolved)
            val selected = KeywordSelectionPolicy.select(userId, date, candidates, admin.dailyKeywordMaxCount) {
                sourceGrowth.mastery(userId, it)
            }
            if (request.keywordBasedTopic && selected.isEmpty()) throw SpeakingFailure(
                "LANGUAGE_LEARNING_SETTING_INVALID",
            )
            val selection = selected.map { value ->
                buildJsonObject {
                    put("key", value.candidate.key)
                    put("text", value.candidate.text)
                    put("source", value.candidate.source.name)
                    put("type", value.candidate.type.name)
                    put("canonicalKey", value.canonicalKey)
                    put("selectionWeight", value.weight)
                }
            }

            // 이후 설정 변경의 영향을 받지 않도록 정책과 문맥을 세션 snapshot에 저장한다.
            val free = mode == SpeakingPracticeMode.FREE
            val title = if (request.keywordBasedTopic) selected.map { it.candidate.text }.filter(String::isNotBlank)
                .take(5).joinToString(" · ").ifBlank { "Keyword-based Speaking" }.take(500)
            else topic?.title ?: checkNotNull(request.customTopic).trim()
            val requestedVoice = request.voiceId ?: user.speakingVoiceId
            val snapshot = SpeakingSessionSnapshot(
                topic?.id, title,
                if (request.keywordBasedTopic) "KEYWORDS" else topic?.category ?: "FREE_TALK", topic?.version,
                if (request.keywordBasedTopic) null else request.customTopic?.trim(),
                if (free) request.goal?.trim() else null, if (free) request.persona?.trim() else null,
                selection, checkNotNull(user.originLanguage), checkNotNull(user.learningLanguage), mode,
                request.conversationStartMode, resolved, checkNotNull(request.correctionMode), request.targetMinutes,
                if (scheduled != null && mode == SpeakingPracticeMode.READ_ALOUD) SpeakingSessionPolicy.READ_ALOUD_MAX_ATTEMPTS_PER_ITEM
                else SpeakingSessionPolicy.maxTurns(mode, admin.maxTurnsPerSession),
                if (requestedVoice.isNullOrBlank() || requestedVoice in listOf(
                        "Kore", "Aoede", "Puck",
                    )
                ) "marin" else requestedVoice,
                request.playbackSpeed ?: user.speakingPlaybackSpeed, SpeakingSessionPolicySnapshot.from(admin),
                profileSummary(sourceGrowth, userId, focus),
                if (free) SpeakingResultKind.SESSION_COACHING else SpeakingResultKind.SCORED_EVALUATION,
                if (free) "free-session-coaching-v1" else "speaking-evaluation-policy-v2",
                plannedDifficulty = difficulty,
            )

            // opening 준비 전에는 PENDING으로 보관하고 성공 공개는 opening 실행기가 담당한다.
            records.saveSession(
                SpeakingSessionRecord(
                    userId = userId, createIdempotencyKey = request.idempotencyKey,
                    learningDate = date, snapshot = snapshot, startedAt = nowUtc,
                    status = if (scheduled != null) SpeakingSessionStatus.PREPARED else SpeakingSessionStatus.IN_PROGRESS,
                    opening = buildJsonObject {
                        put("_executionState", "PENDING")
                        put("_leaseUntil", nowUtc.plusSeconds(180).toString())
                    },
                ),
            )
        }
    }

    private fun requireLanguage(session: SpeakingSessionRecord, pair: ConfiguredLanguagePair) {
        if (!pair.matches(session.snapshot.originLanguage, session.snapshot.learningLanguage)) {
            throw SpeakingFailure("SPEAKING_LANGUAGE_CHANGED", 409)
        }
    }

    /** 해당 언어 쌍의 저장 프로필과 연습 목표를 모델용 요약으로 만든다. 프로필이 없으면 null이다. */
    private fun profileSummary(sourceGrowth: GrowthRepository, userId: Long, speakingFocus: List<String>): JsonObject? {
        val profile = sourceGrowth.profile(userId) ?: return null
        fun keys(type: String) = sourceGrowth.signals(userId, type, 10).map { it.key }
        fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
        fun number(value: Double?) = value?.let(::JsonPrimitive) ?: JsonNull
        val scores = listOf(
            profile.meaningScore, profile.grammarScore, profile.vocabularyScore, profile.naturalnessScore,
            profile.expressionScore,
        )

        // 읽어온 실력값을 고정한 뒤 강점·약점·최근 숙달 근거를 같은 프로필에 묶는다.
        return buildJsonObject {
            put("profileVersion", profile.profileVersion)
            put("baseLevelScore", number(profile.baseLevelScore))
            put(
                "skillScores",
                if (scores.all { it == null }) JsonNull else buildJsonObject {
                    listOf("meaning", "grammar", "vocabulary", "naturalness", "expression").zip(scores)
                        .forEach { (key, value) -> put(key, value ?: 0.0) }
                },
            )
            put("grammarWeaknesses", strings(keys("GRAMMAR_WEAKNESS")))
            put(
                "keywordMasteries",
                JsonArray(
                    sourceGrowth.masteries(userId, null, 30).map { value ->
                        buildJsonObject {
                            put("canonicalKey", value.canonicalKey)
                            put("score", value.score)
                        }
                    },
                ),
            )
            put(
                "difficultyPerformance",
                buildJsonObject {
                    put("review", number(profile.reviewPerformance))
                    put("normal", number(profile.normalPerformance))
                    put("challenge", number(profile.challengePerformance))
                },
            )
            put("errorPatterns", strings(keys("ERROR_PATTERN")))
            put("trend", profile.trend)
            put("confidence", profile.confidence)
            put("strengths", strings(keys("STRENGTH")))
            put("weaknesses", strings(keys("WEAKNESS")))
            put("recommendedFocus", strings((speakingFocus + keys("RECOMMENDED_FOCUS")).distinct().take(10)))
            put("additionalSignals", Json.parseToJsonElement(profile.additionalSignalsJson))
        }
    }
}
