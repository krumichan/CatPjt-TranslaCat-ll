package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.leveltest.api.levelTestRoutes
import jp.co.translacat.languagelearning.features.leveltest.application.*
import jp.co.translacat.languagelearning.features.leveltest.infrastructure.SettingsLevelTestContext
import jp.co.translacat.languagelearning.features.leveltest.infrastructure.ai.HttpLevelTestAi
import jp.co.translacat.languagelearning.features.leveltest.infrastructure.persistence.ExposedLevelTestUnitOfWork
import jp.co.translacat.languagelearning.features.leveltest.infrastructure.storage.LocalLevelTestAudioStore
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.features.accountdeletion.application.AccountAudioWrites
import kotlinx.coroutines.*
import java.net.URI
import java.nio.file.Path

/** 명시적으로 활성화한 레벨 테스트에 내부 인증, DB, 음성 저장, 모델 호출과 유지 작업을 연결한다. 설정이 유효하지 않으면 기동 중 오류를 알린다. */
internal suspend fun Application.configureLevelTest() {
    fun value(key: String): String? = environment.config.propertyOrNull(key)?.getString()
    fun flag(key: String, default: Boolean) = value(key)?.toBooleanStrict() ?: default
    if (!flag("levelTest.enabled", false)) return
    check(loadInternalApiSettings().enabled) { "레벨 테스트에는 내부 API 인증이 필요합니다." }
    val callback = value("levelTest.audioUploadBaseUrl") ?: error("levelTest.audioUploadBaseUrl을 설정해 주세요.")
    val uri = URI.create(callback)
    require(
        uri.scheme in setOf(
            "http", "https",
        ) && uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null,
    ) { "음성 업로드 서버 URL을 확인해 주세요." }
    val aiUrl = value("aiServer.url") ?: error("aiServer.url을 설정해 주세요.")
    val apiKey = value("aiServer.apiKey") ?: error("aiServer.apiKey를 설정해 주세요.")
    val timeout = value("levelTest.aiTimeoutSeconds")?.toLong() ?: 180L
    val concurrency = value("levelTest.aiConcurrency")?.toInt() ?: 2
    require(timeout in 10..300 && concurrency in 1..8) { "레벨 테스트 AI 제한 설정을 확인해 주세요." }

    // 호출 URL·시간·동시 실행 한도를 먼저 확인해 설정 오류가 외부 자원 생성 전에 드러나도록 한다.
    val transactions = dependencies.resolve<JdbcTransactionRunner>()
    val context = SettingsLevelTestContext(dependencies.resolve<SettingsServiceOperations>())
    val work = ExposedLevelTestUnitOfWork(transactions)
    val store = LocalLevelTestAudioStore(Path.of(value("levelTest.audioRoot") ?: "data/level-test-audio"))
    dependencies { provide<LevelTestAudioStore> { store } }
    val audio = LevelAudioService(work, store, callback, dependencies.resolve<AccountAudioWrites>())
    dependencies {
        provide<HttpLevelTestAi> {
            HttpLevelTestAi(
                aiUrl, apiKey, timeout, concurrency, audio::publishReference,
            )
        }
    }

    // 음성 게시 콜백을 연결한 다음 같은 모델과 저장소로 문항·답변·조회 서비스를 준비한다.
    val ai = dependencies.resolve<HttpLevelTestAi>()
    val sessions = LevelSessionService(work, context)
    val questions =
        LevelQuestionService(work, context, ai, audio, timeout + 30, flag("levelTest.prefetchEnabled", true))
    val answers = LevelAnswerService(work, context, ai, audio, timeout + 30)
    val reads = LevelReadService(work, audio, ai, context)
    dependencies {
        provide<LevelSessionService> { sessions }
        provide<LevelReadService> { reads }
    }
    val pool = LevelPoolMaintenance(work, context, ai, audio, timeout + 30)

    // 공용 조회 의존성을 등록한 상태에서 레벨 API를 연결한다. 백그라운드 유지 작업은 이 서비스들을 재사용한다.
    routing { levelTestRoutes(work, sessions, questions, answers, reads, audio) }
    val logger = environment.log
    /** 각 대기 후 유지 작업을 한 번 실행한다. 실패는 기록하고 다음 주기를 유지하며, 애플리케이션 취소는 호출자에게 전파한다. */
    suspend fun repeatSafely(intervalMs: Long, operation: suspend () -> Unit) {
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            // 바쁜 반복을 방지하고 실행 간격을 유지하도록, 작업을 요청하기 전에 대기한다.
            delay(intervalMs)
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn("Level test maintenance failed. type={}", failure.javaClass.simpleName)
            }
        }
    }
    // Application의 생명주기를 따른다. 종료 시 중단되고 미완료 lease는 DB에서 회수한다.
    launch(CoroutineName("level-test-prefetch")) { repeatSafely(2_000) { questions.prefetchOnce() } }
    launch(CoroutineName("level-test-pool")) { repeatSafely(60_000) { pool.refillOnce() } }
    launch(CoroutineName("level-test-audio-retention")) { repeatSafely(60_000) { audio.sweep() } }
    logger.info(
        "Level test internal API initialized. storage=local prefetch={}", flag("levelTest.prefetchEnabled", true),
    )
}
