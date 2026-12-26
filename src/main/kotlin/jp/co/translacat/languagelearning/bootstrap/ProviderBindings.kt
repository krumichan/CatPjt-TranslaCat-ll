package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.config.ApplicationConfig
import jp.co.translacat.languagelearning.features.leveltest.application.LevelAudioUpload
import jp.co.translacat.languagelearning.features.leveltest.application.LevelGenerationContext
import jp.co.translacat.languagelearning.features.leveltest.application.LevelTestAi
import jp.co.translacat.languagelearning.features.leveltest.application.LevelTestContext
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelItem
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelSession
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelSubmission
import jp.co.translacat.languagelearning.shared.ai.*
import java.net.URI

/** 외부 실행 어댑터를 만들 수 있는 구성만 읽는다. 주소와 인증 값은 로그에 남기지 않는다. */
internal fun ApplicationConfig.aiConnection(): AiConnection? {
    val url = propertyOrNull("aiServer.url")?.getString()?.takeIf(String::isNotBlank) ?: return null
    val key = propertyOrNull("aiServer.apiKey")?.getString()?.takeIf(String::isNotBlank) ?: return null
    val base = try {
        URI.create(url)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (base.scheme !in setOf("http", "https") || base.host == null ||
        base.rawUserInfo != null || base.rawQuery != null || base.rawFragment != null || '\r' in key || '\n' in key
    ) return null
    return AiConnection(url, key)
}

internal class AiConnection(val url: String, val key: String)

/** 접속 설정이 빠진 경우에만 503을 반환한다. 실제 전송 실패는 기존 HTTP 어댑터가 처리한다. */
internal val unconfiguredModel = ModelExecutionPort { throw ProviderNotConfigured("MODEL_EXECUTION_NOT_CONFIGURED") }

/** 필요한 합성이 요청될 때 명시적인 미설정 오류를 반환한다. */
internal fun unconfiguredSpeech(code: String = "SPEECH_EXECUTION_NOT_CONFIGURED") =
    SpeechExecutionPort { throw ProviderNotConfigured(code) }

/** 전사와 음성 정규화는 같은 AI 수신 경로가 필요하다. */
internal object UnconfiguredTranscription : SpeechTranscriptionPort {
    override suspend fun normalize(command: AudioDecodeCommand): Nothing =
        throw ProviderNotConfigured("SPEECH_EXECUTION_NOT_CONFIGURED")

    override suspend fun transcribe(command: SpeechTranscriptionCommand): Nothing =
        throw ProviderNotConfigured("SPEECH_EXECUTION_NOT_CONFIGURED")
}

/** AI가 필요한 레벨 테스트 단계에만 기존 레벨 테스트 오류 계약을 적용한다. */
internal object UnconfiguredLevelAi : LevelTestAi {
    override suspend fun generate(context: LevelGenerationContext, upload: LevelAudioUpload?): Nothing = unavailable()

    override suspend fun evaluate(session: LevelSession, item: LevelItem, response: LevelSubmission, audio: ByteArray?): Nothing =
        unavailable()

    override suspend fun synthesize(session: LevelSession, item: LevelItem, text: String, policy: LevelTestContext): Nothing =
        unavailable()

    /** 기존 오류 응답의 상태와 코드로 AI를 요구하는 단계의 실패를 전달한다. */
    private fun unavailable(): Nothing =
        throw LevelTestException("AI_SERVER_UNAVAILABLE", 503, "AI 실행 설정을 확인해 주세요.")
}
