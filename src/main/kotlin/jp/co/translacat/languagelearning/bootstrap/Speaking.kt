package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublisher
import jp.co.translacat.languagelearning.features.keyword.application.KeywordLearningFacts
import jp.co.translacat.languagelearning.features.keyword.application.KeywordOperations
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.speaking.api.speakingRoutes
import jp.co.translacat.languagelearning.features.speaking.application.*
import jp.co.translacat.languagelearning.features.speaking.execution.*
import jp.co.translacat.languagelearning.features.speaking.infrastructure.ExposedSpeakingUnitOfWork
import jp.co.translacat.languagelearning.features.speaking.infrastructure.LocalSpeakingAudioStore
import jp.co.translacat.languagelearning.features.speaking.infrastructure.S3SpeakingAudioStore
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.ExposedWritingReportQueries
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort
import jp.co.translacat.languagelearning.shared.ai.HttpSpeechExecution
import jp.co.translacat.languagelearning.shared.ai.HttpSpeechTranscription
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountAudioWrites
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountDeletionStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.JsonNull
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

/** 말하기의 기존 작업자와 공개 API를 초기화하고 자동 계획에서도 같은 개시 실행기를 사용한다. */
/** 말하기가 활성화되면 음성 저장, 실행 어댑터와 내부 라우트를 조립한다. 구성된 자동 연습 발행기를 반환하며 비활성 환경에서는 null이다. */
internal suspend fun Application.configureSpeaking(): AutoPracticePublisher? {
    fun value(key: String) = environment.config.propertyOrNull(key)?.getString()
    fun required(key: String) =
        checkNotNull(value(key)?.takeIf(String::isNotBlank)) { "Missing Speaking configuration: $key" }
    if (value("speaking.enabled")?.toBooleanStrictOrNull() != true) return null
    check(loadInternalApiSettings().enabled && dependencies.resolve<DatabaseSettings>().enabled)

    // 명시된 저장소와 공통 기술 HTTP만 연결한다. 기본 AWS credential chain이나 Python 업무 API는 사용하지 않는다.
    val audioStore: SpeakingAudioStore = when (required("speaking.audio.storage")) {
        "local" -> LocalSpeakingAudioStore(Path.of(required("speaking.audio.directory")))
        "s3" -> S3SpeakingAudioStore(
            URI(required("speaking.audio.endpoint")), required("speaking.audio.region"),
            required("speaking.audio.bucket"), required("speaking.audio.accessKey"),
            required("speaking.audio.secretKey"),
        )

        else -> error("Unsupported Speaking audio storage")
    }
    // 음성 파일 저장과 조회는 외부 합성·전사 연결 없이도 조립한다.
    val connection = environment.config.aiConnection()
    val synthesis = connection?.let { HttpSpeechExecution(it.url, it.key) }
    dependencies { provide<SpeakingAudioStore> { audioStore } }
    val accountWrites = dependencies.resolve<AccountAudioWrites>()
    val sessionOwnerCheck = dependencies.resolve<AccountDeletionStore>()::isSessionActive
    val transcription = connection?.let { HttpSpeechTranscription(it.url, it.key) }
    monitor.subscribe(ApplicationStopped) {
        synthesis?.close()
        transcription?.close()
        (audioStore as? AutoCloseable)?.close()
    }

    // 사용자별 상태와 원본 결과 조회를 같은 LL 저장소에 연결하고 기존 문맥 준비 순서를 유지한다.
    val model = dependencies.resolve<ModelExecutionPort>()
    val runner = dependencies.resolve<JdbcTransactionRunner>()
    val work = ExposedSpeakingUnitOfWork(runner)
    val settings = dependencies.resolve<SettingsServiceOperations>()
    val reads = SpeakingReadService(work, settings)
    val results = SpeakingResultApplication(work)
    val reports = SpeakingReportService(
        work, settings, reads, { user, session -> results.evaluation(user, session) ?: JsonNull },
        ExposedWritingReportQueries(runner),
    )
    val context = SpeakingContextService(
        settings, dependencies.resolve<KeywordOperations>(), work,
        dependencies.resolve<KeywordLearningFacts>(), { reports.recommendedFocus(it) },
    )
    val speech = SpeakingSpeechExecution(
        transcription ?: UnconfiguredTranscription,
        synthesis ?: unconfiguredSpeech(),
        value("speaking.ttsModel")?.takeIf(String::isNotBlank),
    )
    val conversation = SpeakingConversationExecution(model, sessionOwnerCheck = sessionOwnerCheck)
    val sessions = SpeakingSessionState(work)
    val turns = SpeakingTurnState(work)
    val evaluation = SpeakingEvaluationState(work)
    val topics = SpeakingTopicService(work)
    topics.seed()

    // 업무 실행과 API를 조립한다. 작업자의 로그에는 원문 대신 단계·실패 종류·코드만 남긴다.
    val worker = SpeakingEvaluationWorker(
        work, evaluation, results, SpeakingEvaluationExecution(model, sessionOwnerCheck = sessionOwnerCheck),
        SpeakingCoachingExecution(model, sessionOwnerCheck = sessionOwnerCheck),
    ) { diagnostic ->
        environment.log.warn(
            "Speaking worker failed. stage={} failureClass={} code={}",
            diagnostic.stage, diagnostic.failureClass, diagnostic.code,
        )
    }
    val retention = SpeakingAudioRetention(work, audioStore) { failureClass ->
        environment.log.warn("Speaking audio deletion failed. failureClass={}", failureClass)
    }
    val wake = Channel<Unit>(Channel.CONFLATED)
    val opening = SpeakingOpeningExecution(
        work, SpeakingOpeningState(work), conversation, speech, audioStore, accountWrites = accountWrites,
    )

    // 공용 모델·음성·상태 서비스를 먼저 조립한 뒤 실제 요청과 복구가 같은 상태 전이 규칙을 사용하도록 연결한다.
    routing {
        speakingRoutes(
            context, opening,
            reads, sessions, turns, SpeakingTurnExecution(work, turns, sessions, conversation, speech, audioStore,
                accountWrites = accountWrites),
            topics,
            SpeakingAssistanceService(work, SpeakingAssistanceExecution(model, sessionOwnerCheck = sessionOwnerCheck)), SpeakingSttReportService(work),
            SpeakingAudioService(work, audioStore), evaluation,
            { user, session -> results.evaluation(user, session) ?: JsonNull },
            reports,
        ) { wake.trySend(Unit) }
    }

    // 저장된 intent가 대기열이며 원본 4개 실행 슬롯과 10초 회수 주기를 유지한다. commit 후 알림은 조회만 앞당긴다.
    val slots = Semaphore(4)
    val active = ConcurrentHashMap.newKeySet<Triple<Long, Long, Int>>()
    launch(CoroutineName("speaking-evaluation-recovery")) {
        while (isActive) {
            try {
                turns.recoverExpired()
                for (pending in worker.pending()) {
                    if (pending in active || !slots.tryAcquire()) continue
                    active += pending
                    launch {
                        try {
                            worker.process(pending.first, pending.second, pending.third)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            environment.log.warn(
                                "Speaking claim/release failed. failureClass={}", failure.javaClass.simpleName,
                            )
                        } finally {
                            active -= pending
                            slots.release()
                        }
                    }
                }
                retention.runOnce(pendingOnly = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                environment.log.warn("Speaking recovery failed. failureClass={}", failure.javaClass.simpleName)
            }
            withTimeoutOrNull(10_000) { wake.receive() }
        }
    }

    // 프로세스 시작 시각과 무관하게 원본 현지 10분 경계에서 세션 만료를 처리한다.
    launch(CoroutineName("speaking-session-expiry")) {
        while (isActive) {
            val now = ZonedDateTime.now()
            val next = now.withSecond(0).withNano(0).plusMinutes((10 - now.minute % 10).toLong())
            delay(Duration.between(now, next).toMillis())
            try {
                while (sessions.expireDue() > 0) yield()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                environment.log.warn("Speaking expiry failed. failureClass={}", failure.javaClass.simpleName)
            }
        }
    }

    // 신규 만료 음성은 원본 현지 시간 04:20에 선택한다. 이미 선택한 삭제만 위 회수 루프에서 재시도한다.
    launch(CoroutineName("speaking-audio-retention")) {
        while (isActive) {
            val now = ZonedDateTime.now()
            val next =
                now.withHour(4).withMinute(20).withSecond(0).withNano(0).let { if (it > now) it else it.plusDays(1) }
            delay(Duration.between(now, next).toMillis())
            try {
                while (retention.runOnce() > 0) yield()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                environment.log.warn("Speaking retention failed. failureClass={}", failure.javaClass.simpleName)
            }
        }
    }
    return AutomaticSpeakingPublisher(context, opening, work)
}
