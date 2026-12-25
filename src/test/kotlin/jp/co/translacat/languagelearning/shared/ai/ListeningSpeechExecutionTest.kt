package jp.co.translacat.languagelearning.shared.ai

import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ListeningSpeechExecutionTest {
    /** 전용 프리셋과 구형 세트가 각각 저장 당시의 공급자 경로를 사용한다. */
    @Test
    fun `dedicated listening presets leave legacy voices on their existing route`() = runBlocking {
        val preset = SpeechSynthesisCommand("text", "VOICE_1", "ja", "NORMAL", Instant.MAX, "listening", true)
        val legacy = SpeechSynthesisResult(byteArrayOf(1), "audio/wav", "legacy", "legacy-voice", null)
        val dedicated = SpeechSynthesisResult(byteArrayOf(2), "audio/wav", "tts", "listening-voice", null)
        val inputs = mutableListOf<SpeechSynthesisCommand>()
        val legacyPort = SpeechExecutionPort { command -> inputs.add(command); legacy }
        val speech = listeningSpeechExecution(legacyPort, SpeechExecutionPort { dedicated })

        // 전용 TTS가 있는 호출과 구형 음성, 전용 주소가 없는 기존 설치를 각각 실행한다.
        val newAudio = speech.synthesize(preset)
        val oldCommand = preset.copy(voice = "marin", useListeningPreset = false)
        val oldAudio = speech.synthesize(oldCommand)
        val compatible = listeningSpeechExecution(legacyPort, null).synthesize(preset)

        assertSame(dedicated, newAudio)
        assertSame(legacy, oldAudio)
        assertSame(legacy, compatible)
        assertEquals(listOf(oldCommand, preset), inputs)
    }

    /** 전용 TTS의 실패를 호출자에게 그대로 돌려주고 기존 프리셋 공급자를 호출하지 않는다. */
    @Test
    fun `dedicated listening failures never call the legacy provider`() = runBlocking {
        val failure = ModelExecutionFailure("SPEECH_PROVIDER_FAILED", 502, false)
        val speech = listeningSpeechExecution(
            legacy = SpeechExecutionPort { error("Unexpected legacy synthesis") },
            dedicated = SpeechExecutionPort { throw failure },
        )
        val command = SpeechSynthesisCommand("text", "VOICE_2", "ja", "NORMAL", Instant.MAX, "listening", true)

        val observed = assertFailsWith<ModelExecutionFailure> { speech.synthesize(command) }

        assertSame(failure, observed)
    }
}
