package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticeAccess
import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublication
import jp.co.translacat.languagelearning.features.keyword.application.KeywordLearningFacts
import jp.co.translacat.languagelearning.features.keyword.application.KeywordOperations
import jp.co.translacat.languagelearning.features.listening.api.listeningRoutes
import jp.co.translacat.languagelearning.features.listening.application.*
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningVoice
import jp.co.translacat.languagelearning.features.listening.infrastructure.persistence.ExposedListeningUnitOfWork
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.shared.ai.HttpListeningTts
import jp.co.translacat.languagelearning.shared.ai.HttpModelExecution
import jp.co.translacat.languagelearning.shared.ai.HttpSpeechExecution
import jp.co.translacat.languagelearning.shared.ai.HttpSpeechTranscription
import jp.co.translacat.languagelearning.shared.ai.SpeechExecutionPort
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import java.time.Duration
import java.time.ZonedDateTime

/** 자동 계획과 직접 시작은 같은 설정을 기준으로 공용 합성을 선택한다. */
internal fun Application.configuredListeningTtsUrl(): String? =
    environment.config.propertyOrNull("listening.tts.url")?.getString()?.takeIf(String::isNotBlank)

/** 리스닝의 작업·저장소·HTTP 경로를 준비하고 실제 선택한 음성 어댑터를 워커 수명과 함께 관리한다. */
/** 듣기 기능 활성화 시 트랜잭션, 모델, 선택적 음성 어댑터와 내부 경로를 조립한다. 완료되지 않은 작업과 만료 음성의 정리는 애플리케이션 수명에 따른다. */
internal suspend fun Application.configureListening() {
    // 내부 인증과 격리 DB 설정이 준비된 경우에만 리스닝 의존성을 연결한다.
    fun value(key: String) = environment.config.propertyOrNull(key)?.getString()
    if (value("listening.enabled")?.toBooleanStrictOrNull() != true) return
    check(loadInternalApiSettings().enabled && dependencies.resolve<DatabaseSettings>().enabled)
    val runner = dependencies.resolve<JdbcTransactionRunner>()
    val work = ExposedListeningUnitOfWork(runner)
    val settings = dependencies.resolve<SettingsServiceOperations>()
    val model = dependencies.resolve<HttpModelExecution>()
    // 기존 세트의 OpenAI 음성과 대체 어댑터 설정이 없는 실행은 현재 AI 경로를 사용한다.
    val aiUrl = checkNotNull(value("aiServer.url"))
    val aiKey = checkNotNull(value("aiServer.apiKey"))
    val aiSpeech = HttpSpeechExecution(aiUrl, aiKey)
    val commonTts = configuredListeningTtsUrl()?.let { url ->
        HttpListeningTts(
            url, checkNotNull(value("listening.tts.token")),
            mapOf(
                ListeningVoice.VOICE_1.id to checkNotNull(value("listening.tts.voice1")),
                ListeningVoice.VOICE_2.id to checkNotNull(value("listening.tts.voice2")),
            ),
        )
    }
    val speech = SpeechExecutionPort { command ->
        val adapter = if (command.useListeningPreset) commonTts ?: aiSpeech else aiSpeech
        adapter.synthesize(command)
    }
    val transcription = HttpSpeechTranscription(aiUrl, aiKey)
    monitor.subscribe(ApplicationStopped) {
        commonTts?.close()
        aiSpeech.close()
        transcription.close()
    }

    // 기존 읽기·세션·채점 정책은 LL의 포트와 저장소에 연결한다.
    val context = ListeningContextService(
        settings, dependencies.resolve<KeywordOperations>(), work,
        dependencies.resolve<KeywordLearningFacts>(),
        dependencies.resolve<AutoPracticeAccess>(),
        usePreparedVoice = commonTts != null,
    )
    val publication = dependencies.resolve<AutoPracticePublication>()
    val reads = ListeningReadService(work, settings, publication)
    val sessions = ListeningSessionService(work, settings, publication)
    val generation = ListeningGenerationWorker(work, settings, ListeningGenerationExecution(model), speech, publication = publication)
    val evaluation = ListeningEvaluationWorker(
        work, settings, ListeningEvaluationExecution(model), ListeningRepeatExecution(transcription),
    )
    val profile = ListeningProfileWorker(work)
    val explanation = ListeningExplanationWorker(work, settings, model)

    // 음성·채점·저장 서비스를 준비한 뒤 같은 서비스로 HTTP 라우트와 복구 루프를 연결한다.
    routing {
        listeningRoutes(context, reads, sessions, ListeningGenerationService(work, settings, publication))
    }

    // 기존 기능별 동시 작업 수(생성 2·오디오 3·평가 2)를 유지하며 DB가 대기열을 소유한다.
    val slots = mapOf("GENERATE" to Semaphore(2), "TTS" to Semaphore(3), "OTHER" to Semaphore(2))
    val active = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    launch(CoroutineName("listening-job-recovery")) {
        while (isActive) {
            try {
                for (pending in work.read { recoverable(100) }) {
                    val slot = slots.getValue(if (pending.type in slots) pending.type else "OTHER")
                    if (pending.id in active || !slot.tryAcquire()) continue
                    active += pending.id
                    launch {
                        try {
                            when (pending.type) {
                                "GENERATE", "TTS" -> generation.process(pending)
                                "EVALUATE" -> evaluation.process(pending)
                                "PROFILE" -> profile.process(pending)
                                "EXPLANATION" -> explanation.process(pending)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            environment.log.warn("Listening worker failed. type={}", failure.javaClass.simpleName)
                        } finally {
                            active -= pending.id
                            slot.release()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                environment.log.warn("Listening recovery failed. type={}", failure.javaClass.simpleName)
            }
            delay(1_000)
        }
    }

    // 기존 서버 현지 시간 04:35에 LL이 소유하는 만료 음성만 정리한다.
    launch(CoroutineName("listening-audio-retention")) {
        while (isActive) {
            val now = ZonedDateTime.now()
            val next =
                now.withHour(4).withMinute(35).withSecond(0).withNano(0).let { if (it > now) it else it.plusDays(1) }
            delay(Duration.between(now, next).toMillis())
            try {
                while (true) {
                    val users = work.read { audioUsersToExpire(100) }
                    if (users.isEmpty()) break
                    users.forEach { userId -> work.write(userId) { expireAudio(userId) } }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                environment.log.warn("Listening audio retention failed. type={}", failure.javaClass.simpleName)
            }
        }
    }
}
