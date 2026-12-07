package jp.co.translacat.languagelearning.features.practice.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.autopractice.application.autoPracticeReference
import jp.co.translacat.languagelearning.features.growth.application.GrowthProjector
import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthActivity
import jp.co.translacat.languagelearning.features.growth.domain.model.GrowthChange
import jp.co.translacat.languagelearning.features.practice.domain.*
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.ZoneOffset

internal data class PracticeAnswerResult(
    val questionId: Long,
    val attemptNo: Int,
    val correct: Boolean,
    val official: Boolean,
    val setCompleted: Boolean,
    val officialScore: Double?,
    val content: PracticeQuestionContent,
)

internal class PracticeAnswerService(
    private val work: PracticeUnitOfWork,
    private val publication: AutoPracticePublication? = null,
) {
    suspend fun submit(userId: Long, questionId: Long, answer: List<String>): PracticeAnswerResult =
        work.write(userId) {
            // 문항 소유권과 답변 횟수를 잠금 안에서 확인해 중복 제출이 공식 시도를 두 번 만들지 않게 한다.
            val question = records.question(userId, questionId) ?: throw PracticeFailure(
                "LANGUAGE_LEARNING_DAILY_ITEM_NOT_FOUND", 400,
            )
            val set = records.find(userId, question.setId) ?: throw PracticeFailure(
                "LANGUAGE_LEARNING_DAILY_SET_NOT_FOUND", 400,
            )
            val learningDate = set.requestJson.autoPracticeReference()?.let {
                publication?.openedDate(userId, it, nowUtc.toInstant(ZoneOffset.UTC))
            } ?: set.learningDate
            val attempts = records.attempts(set.id)
            val previous = attempts.filter { it.questionId == questionId }
            val normalized = PracticePolicy.validateAnswer(question.content, answer, previous)
            val attempt = records.addAttempt(
                PracticeAttempt(
                    0, questionId, previous.size + 1,
                    normalized, normalized == question.content.correctAnswer, nowUtc,
                ),
            )

            // 답안의 출처는 현재 설정이 아니라 저장된 과제다. 언어가 없는 옛 자료는 legacy 집계만 갱신한다.
            val snapshot = runCatching { Json.parseToJsonElement(set.requestJson) as? JsonObject }.getOrNull()
            fun language(name: String) = (snapshot?.get(name) as? JsonPrimitive)?.takeIf { it.isString }
                ?.contentOrNull?.takeIf { it.trim().length in 2..20 }
            val origin = language("originLanguage")
            val learning = language("learningLanguage")
            val source = if (origin != null && learning != null) ConfiguredLanguagePair(origin, learning) else null
            val sourceRecords = records.scoped(source?.originLanguage, source?.learningLanguage)
            val projector = GrowthProjector(growth.scoped(source?.originLanguage, source?.learningLanguage))

            // 전용 Vocabulary mastery와 Reading 표현 후보는 첫 시도만 반영한다.
            if (attempt.official && set.domain == PracticeDomain.VOCABULARY) {
                val canonicalKey = question.content.canonicalKey
                if (!canonicalKey.isNullOrBlank()) {
                    val old = sourceRecords.masteries(userId).firstOrNull { it.canonicalKey == canonicalKey }
                        ?: VocabularyMastery(userId, canonicalKey, question.content.targetExpression.orEmpty())
                    sourceRecords.saveMastery(old.evaluated(attempt.correct))
                }
            } else if (attempt.official && !attempt.correct) {
                projector.apply(
                    userId,
                    GrowthChange.SignalsTouched("VOCABULARY_CANDIDATE", PracticePolicy.candidates(question.content)),
                    nowUtc,
                )
            }

            // 모든 실제 문항과 공식 첫 답변이 있어야 완료 점수·metric·Growth를 같은 커밋에 기록한다.
            var finalized = set
            val questions = records.questions(set.id)
            val allAttempts = attempts + attempt
            if (set.status != PracticeStatus.COMPLETED && PracticePolicy.firstMissing(
                    questions, set.questionCount,
                ) > set.questionCount &&
                allAttempts.count { it.official } >= set.questionCount
            ) {
                // 正解した初回回答にだけ補助の減点を適用する。正誤や復習の記録は保持する。
                val furigana = if (set.domain == PracticeDomain.READING) {
                    (runCatching { Json.parseToJsonElement(set.requestJson) }.getOrNull() as? JsonObject)
                        ?.get("furiganaQuestionIds")?.let { it as? JsonArray }
                        ?.mapNotNull { (it as? JsonPrimitive)?.longOrNull }?.toSet().orEmpty()
                } else emptySet()
                val earned = allAttempts.filter { it.official && it.correct }.sumOf {
                    if (it.questionId in furigana) 95.0 else 100.0
                }
                val score = PracticePolicy.round(earned / set.questionCount)
                finalized = records.save(
                    set.copy(status = PracticeStatus.COMPLETED, officialScore = score, completedAt = nowUtc),
                )
                val metrics = PracticePolicy.metrics(questions, allAttempts)
                records.saveMetrics(set.id, metrics)
                val metadata = buildJsonObject {
                    put("mode", set.mode)
                    put("questionCount", set.questionCount)
                    put("complexityBand", set.complexityBand)
                    put("originLanguage", source?.originLanguage)
                    put("learningLanguage", source?.learningLanguage)
                }
                GrowthProjector(growth).apply(
                    userId,
                    GrowthChange.ActivityRecorded(
                        GrowthActivity(
                            userId = userId, source = set.domain.name, referenceId = "ll-practice-${set.id}",
                            learningDate = learningDate,
                            title = (if (set.domain == PracticeDomain.READING) "Reading · " else "Vocabulary · ") + set.mode,
                            durationSeconds = Duration.between(set.startedAt, nowUtc).seconds.coerceAtLeast(0),
                            status = "EVALUATED", overallScore = score, evaluationConfidence = 1.0,
                            startedAt = set.startedAt, completedAt = nowUtc, metadataJson = metadata.toString(),
                            createdAt = nowUtc, updatedAt = nowUtc,
                        ),
                        null,
                    ),
                    nowUtc,
                )
                val weaknesses = metrics.filter { it.score < 60 }.map { "${set.domain}:${it.skillTag}" }
                projector.apply(userId, GrowthChange.SignalsTouched("WEAKNESS", weaknesses), nowUtc)
                projector.apply(
                    userId,
                    GrowthChange.SignalsTouched(
                        "STRENGTH",
                        metrics.filter { it.score >= 85 }.map { "${set.domain}:${it.skillTag}" },
                    ),
                    nowUtc,
                )
                if (weaknesses.isNotEmpty()) {
                    projector.apply(
                        userId, GrowthChange.SignalsTouched("RECOMMENDED_FOCUS", listOf("${set.domain}:${set.mode}")),
                        nowUtc,
                    )
                }
            }
            PracticeAnswerResult(
                questionId, attempt.attemptNo, attempt.correct, attempt.official,
                finalized.status == PracticeStatus.COMPLETED, finalized.officialScore, question.content,
            )
        }
}
