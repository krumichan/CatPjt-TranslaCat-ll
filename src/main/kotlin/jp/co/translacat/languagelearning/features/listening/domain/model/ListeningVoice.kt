package jp.co.translacat.languagelearning.features.listening.domain.model

/** 기존 듣기 preset ID를 합성 공급자의 보이스에 연결한다. */
internal enum class ListeningVoice(val id: String) {
    VOICE_1("fish-audio-01"),
    VOICE_2("fish-audio-02"),
    ;

    companion object {
        val DEFAULT = VOICE_1
        const val VERSION = "fish-novel-speech-v1"

        /** 저장 ID를 현재 선택 가능한 preset에 대응시킨다. */
        fun fromId(id: String): ListeningVoice? = entries.firstOrNull { it.id == id }
    }
}
