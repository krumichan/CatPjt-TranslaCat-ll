package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.config.ApplicationConfig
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
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.HttpSpeechExecution
import jp.co.translacat.languagelearning.shared.ai.HttpSpeechTranscription
import jp.co.translacat.languagelearning.shared.ai.SpeechExecutionPort
import jp.co.translacat.languagelearning.shared.ai.listeningSpeechExecution
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import java.time.Duration
import java.time.ZonedDateTime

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
    val model = dependencies.resolve<ModelExecutionPort>()
    // 전용 TTS와 기존 AI 음성은 각자의 구성과 포트를 사용한다.
    val connection = environment.config.aiConnection()
    val aiSpeech = connection?.let { HttpSpeechExecution(it.url, it.key) }
    val transcription = connection?.let { HttpSpeechTranscription(it.url, it.key) }
    val dedicated = loadListeningTts(environment.config)
    val speech = listeningSpeechExecution(aiSpeech ?: unconfiguredSpeech(), dedicated)
    monitor.subscribe(ApplicationStopped) {
        (dedicated as? AutoCloseable)?.close()
        aiSpeech?.close()
        transcription?.close()
    }

    // 기존 읽기·세션·채점 정책은 LL의 포트와 저장소에 연결한다.
    val context = ListeningContextService(
        settings, dependencies.resolve<KeywordOperations>(), work,
        dependencies.resolve<KeywordLearningFacts>(),
        dependencies.resolve<AutoPracticeAccess>(),
        defaultVoice = dedicated?.let { ListeningVoice.DEFAULT },
    )
    val publication = dependencies.resolve<AutoPracticePublication>()
    val reads = ListeningReadService(work, settings, publication)
    val sessions = ListeningSessionService(work, settings, publication)
    val generation = ListeningGenerationWorker(work, settings, ListeningGenerationExecution(model), speech, publication = publication)
    val evaluation = ListeningEvaluationWorker(
        work, settings, ListeningEvaluationExecution(model), ListeningRepeatExecution(transcription ?: UnconfiguredTranscription),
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

/** 전용 주소가 없으면 기존 경로를 사용한다. 전용 주소가 설정된 요청은 구성 실패를 해당 포트에서 알린다. */
internal fun loadListeningTts(config: ApplicationConfig): SpeechExecutionPort? {
    fun configured(key: String) = config.propertyOrNull("listening.tts.$key")?.getString()?.takeIf(String::isNotBlank)
    val url = configured("url") ?: return null
    val token = configured("token") ?: return unconfiguredSpeech("LISTENING_TTS_NOT_CONFIGURED")
    val voices = listOfNotNull(
        configured("voice1")?.let { ListeningVoice.VOICE_1.id to it },
        configured("voice2")?.let { ListeningVoice.VOICE_2.id to it },
    ).toMap()
    return try {
        HttpListeningTts(url, token, voices)
    } catch (_: IllegalArgumentException) {
        unconfiguredSpeech("LISTENING_TTS_NOT_CONFIGURED")
    }
}
