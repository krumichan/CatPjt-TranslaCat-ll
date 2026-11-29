package jp.co.translacat.languagelearning

import io.ktor.server.application.*
import jp.co.translacat.languagelearning.bootstrap.*

suspend fun Application.module() {
    configureHttp()
    configureMonitoring()
    configureSerialization()

    configureStatusPages()
    configureRequestValidation()

    configureDependencyInjection()
    configurePersistence()
    configureModelExecution()

    configureRouting()
    configureSettingsHttp()
    configureKeywordHttp()
    configureGrowth()
    configureLevelTest()
    val automaticSpeaking = configureSpeaking()
    configureAutoPractice(automaticSpeaking)
    configureWriting()
    configurePractice()
    configureListening()
    configureWebAi()
    configureOverview()
    configureAccountDeletion()
}
