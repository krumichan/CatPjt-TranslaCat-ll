package jp.co.translacat.languagelearning.shared.ai

/**
 * 저장된 일반 음성과 듣기 프리셋을 각각 담당 경로로 보낸다.
 * 전용 프리셋 호출에 실패하면 해당 오류를 전달해 다른 음성이나 공급자로 바뀌지 않게 한다.
 */
internal fun listeningSpeechExecution(
    legacy: SpeechExecutionPort,
    dedicated: SpeechExecutionPort?,
): SpeechExecutionPort = SpeechExecutionPort { command ->
    val adapter = if (command.useListeningPreset) dedicated ?: legacy else legacy
    adapter.synthesize(command)
}
