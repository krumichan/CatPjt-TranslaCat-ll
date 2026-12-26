package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.config.MapApplicationConfig
import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningVoice
import jp.co.translacat.languagelearning.shared.ai.*
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.*

class ProviderBindingsTest {
    /** 일부 설정 또는 유효하지 않은 주소는 원격 연결로 조립되지 않는다. */
    @Test
    fun incompleteAiCannotConstructOrRedirectAClient() {
        assertNull(MapApplicationConfig("aiServer.url" to "https://ai.example.invalid").aiConnection())
        assertNull(MapApplicationConfig("aiServer.url" to "http://user@ai.example.invalid",
            "aiServer.apiKey" to "synthetic-key").aiConnection())
        val configured = MapApplicationConfig("aiServer.url" to "https://ai.example.invalid/",
            "aiServer.apiKey" to "synthetic-key").aiConnection()
        assertEquals("https://ai.example.invalid/", assertNotNull(configured).url)
    }

    /** 전용 주소가 없는 경우의 호환 경로와, 불완전한 전용 요청의 명시적 실패를 함께 검증한다. */
    @Test
    fun partialDedicatedTtsFailsOnlyItsOwnRequest() = runBlocking {
        val command = SpeechSynthesisCommand("synthetic", ListeningVoice.VOICE_1.id, "ja", "NORMAL",
            Instant.now().plusSeconds(15), "synthetic-voice", useListeningPreset = true)
        var legacyCalls = 0
        val legacy = SpeechExecutionPort {
            legacyCalls++
            throw ProviderNotConfigured("SYNTHETIC_LEGACY")
        }

        val absent = loadListeningTts(MapApplicationConfig())
        assertNull(absent)
        assertEquals("SYNTHETIC_LEGACY", assertFailsWith<ProviderNotConfigured> {
            listeningSpeechExecution(legacy, absent).synthesize(command)
        }.code)

        val partial = loadListeningTts(MapApplicationConfig("listening.tts.url" to "https://tts.example.invalid"))
        val routed = listeningSpeechExecution(legacy, assertNotNull(partial))
        val failure = assertFailsWith<ProviderNotConfigured> { routed.synthesize(command) }
        assertEquals("LISTENING_TTS_NOT_CONFIGURED", failure.code)
        assertEquals(503, failure.status)
        assertFalse(failure.retryable)
        assertEquals("SYNTHETIC_LEGACY", assertFailsWith<ProviderNotConfigured> {
            routed.synthesize(command.copy(useListeningPreset = false))
        }.code)
        assertEquals(2, legacyCalls)
    }

    /** 등록된 음성만 보존하며, 미등록 음성은 합성 호출 전에 보고한다. */
    @Test
    fun anotherMissingVoiceDoesNotPreventDedicatedClientConstruction() = runBlocking {
        val port = loadListeningTts(MapApplicationConfig(
            "listening.tts.url" to "https://tts.example.invalid",
            "listening.tts.token" to "synthetic-token-with-enough-characters",
            "listening.tts.voice1" to "synthetic_voice_1",
        ))
        assertIs<HttpListeningTts>(port).use { configured ->
            val failure = assertFailsWith<ModelExecutionFailure> {
                configured.synthesize(SpeechSynthesisCommand("synthetic", ListeningVoice.VOICE_2.id, "ja", "NORMAL",
                    Instant.now().plusSeconds(15), "unmapped-voice", useListeningPreset = true))
            }
            assertEquals("SPEECH_VOICE_UNMAPPED", failure.code)
        }
    }
}
