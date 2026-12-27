package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.ktor.server.routing.*
import jp.co.translacat.languagelearning.features.accountdeletion.api.accountDeletionRoutes
import jp.co.translacat.languagelearning.features.accountdeletion.application.*
import jp.co.translacat.languagelearning.features.accountdeletion.infrastructure.ExposedPrivateListeningTtsJournal
import jp.co.translacat.languagelearning.features.leveltest.application.LevelTestAudioStore
import jp.co.translacat.languagelearning.features.speaking.application.SpeakingAudioStore
import jp.co.translacat.languagelearning.features.speaking.execution.SpeakingExecutionCache
import jp.co.translacat.languagelearning.features.writing.infrastructure.persistence.CuratedWritingFeedbackWorker
import jp.co.translacat.languagelearning.shared.persistence.DatabaseSettings

/** 내부 인증과 DB가 활성화된 환경에 계정 삭제 경로를 등록한다. 이전 음성 객체를 삭제할 저장소와 실행 캐시를 연결하고 필요한 저장 조건이 갖춰진 경우에만 삭제 요청을 받는다. */
internal suspend fun Application.configureAccountDeletion() {
    if (!loadInternalApiSettings().enabled || !dependencies.resolve<DatabaseSettings>().enabled) return
    fun enabled(name: String) = environment.config.propertyOrNull(name)?.getString()?.toBooleanStrictOrNull() == true
    val level = if (enabled("levelTest.enabled")) dependencies.resolve<LevelTestAudioStore>() else null
    val speaking = if (enabled("speaking.enabled")) dependencies.resolve<SpeakingAudioStore>() else null
    val store = dependencies.resolve<AccountDeletionStore>()
    val privateJournal = dependencies.resolve<ExposedPrivateListeningTtsJournal>()
    val privateSpeech = loadPrivateListeningTtsDeletionClient(environment.config)
    if (privateSpeech != null) monitor.subscribe(ApplicationStopped) { privateSpeech.close() }
    val feedback = if (enabled("writing.curated.feedback.enabled")) dependencies.resolve<CuratedWritingFeedbackWorker>() else null

    // 설정된 저장소를 먼저 찾은 뒤 같은 삭제 작업에 객체 정리와 관련 사용자 메모리 해제를 연결한다.
    val service = AccountDeletionService(store, deleteObject = { target ->
        when (target.kind) {
            "LEVEL_TEST" -> checkNotNull(level).delete(target.key)
            "SPEAKING" -> checkNotNull(speaking).delete(target.key)
        }
    }, clearMemory = { user, sessions ->
        SpeakingExecutionCache.discardSessions(sessions.toSet())
        feedback?.discardUser(user)
    }, deletePrivateSpeech = { user, operation ->
        if (privateSpeech != null) privateJournal.clearPending(user, operation, privateSpeech::delete)
    })

    // 과거 파일이 남을 수 있는 두 저장소가 모두 구성되어야 삭제 접수를 허용한다.
    routing { accountDeletionRoutes(service) { level != null && speaking != null } }
}
