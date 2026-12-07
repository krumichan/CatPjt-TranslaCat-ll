package jp.co.translacat.languagelearning.features.listening.domain.policy

import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

internal data class ListeningDurationDemand(val minimum: Double, val maximum: Double) {
    fun payload() = buildJsonObject {
        put("minSeconds", minimum)
        put("maxSeconds", maximum)
        put("policyVersion", "listening-audio-duration-v1")
        put("playbackSpeed", "NORMAL")
    }
}

internal object ListeningDuration {
    /** 듣기 난이도의 하한·상한에 선택 제약을 적용한다. 지원하지 않는 난이도나 교집합이 없는 범위는 INVALID_REQUEST다. */
    fun demand(request: JsonObject): ListeningDurationDemand {
        val range = when (request.getValue("setContext").jsonObject.getValue("difficulty").jsonPrimitive.content) {
            "EASY" -> 5.0 to 12.0
            "MY_LEVEL" -> 8.0 to 20.0
            "CHALLENGE" -> 15.0 to 30.0
            else -> throw ListeningProtocolFailure("INVALID_REQUEST")
        }

        // 난이도 허용 범위를 먼저 정해 요청의 세부 제약이 더 넓은 시간을 허용하지 않도록 한다.
        val constraints = request["constraints"] as? JsonObject
        val minimum =
            maxOf(range.first, (constraints?.get("audioSecondsMin") as? JsonPrimitive)?.doubleOrNull ?: range.first)
        val maximum =
            minOf(range.second, (constraints?.get("audioSecondsMax") as? JsonPrimitive)?.doubleOrNull ?: range.second)
        if (minimum > maximum) throw ListeningProtocolFailure("INVALID_REQUEST")
        return ListeningDurationDemand(minimum, maximum)
    }

    /** 실패 코드와 실측만 전달한다. 예전에 실측을 저장하지 않은 문항은 실패 코드만 사용한다. */
    fun correctionPayload(source: JsonElement, measuredMillis: Int?, failureCode: String) = buildJsonObject {
        put("previousSourceText", source)
        measuredMillis?.takeIf { it > 0 }?.let { put("previousMeasuredSeconds", it / 1000.0) }
        put("previousDurationFailure", failureCode)
        put("qualityCorrectionCount", 1)
    }

    /** 너무 짧았던 음성의 교체 원문에 필요한 최소 코드포인트 수를 계산한다. 이전 실측 또는 실패 코드가 해당하지 않으면 null이다. */
    fun correctionFloor(request: JsonObject): Int? {
        val correction = request["durationCorrection"] as? JsonObject ?: return null
        val previous = (correction["previousMeasuredSeconds"] as? JsonPrimitive)?.doubleOrNull
        val minimum = demand(request).minimum
        if (previous == null && correction["previousDurationFailure"]?.jsonPrimitive?.content != "AUDIO_TOO_SHORT") return null
        if (previous != null && (previous <= 0 || previous >= minimum)) return null

        // 실측이 있으면 기존 음성 속도에서 하한까지의 배율을 사용하고, 옛 데이터는 실패 코드로 확인한 뒤 기본 배율을 쓴다.
        val source = correction.getValue("previousSourceText").jsonPrimitive.content.trim()
        val length = source.codePointCount(0, source.length)
        val ratio = previous?.let { minimum / it } ?: 1.2
        return maxOf(length + 1, ceil(length * ratio).toInt())
    }

    /** 너무 길었던 음성의 교체 원문에 적용할 글자 수 상한을 계산한다. 실측이나 실패 코드가 긴 음성을 가리키지 않으면 null이다. */
    fun correctionCeiling(request: JsonObject): Int? {
        val correction = request["durationCorrection"] as? JsonObject ?: return null
        val previous = (correction["previousMeasuredSeconds"] as? JsonPrimitive)?.doubleOrNull
        val demand = demand(request)
        if (previous == null && correction["previousDurationFailure"]?.jsonPrimitive?.content != "AUDIO_TOO_LONG") return null
        if (previous != null && previous <= demand.maximum) return null
        val source = correction.getValue("previousSourceText").jsonPrimitive.content.trim()
        val length = source.codePointCount(0, source.length)
        // 범위 중앙을 목표로 글자 수를 줄인다. 최종 통과 여부는 새로 생성된 WAV를 디코딩한 길이로 정한다.
        val target = (demand.minimum + demand.maximum) / 2
        val ratio = previous?.let { target / it } ?: 0.8
        return floor(length * ratio).toInt().coerceAtLeast(1)
    }

    /** 모델에게 전달할 목표 시간과 교정 안내를 만든다. 경험적 글자 수는 관찰이 있는 언어·음성 선택에서만 참고값으로 추가한다. */
    fun guidance(request: JsonObject): JsonObject {
        val demand = demand(request)
        val target = (demand.minimum + demand.maximum) / 2
        val result = buildJsonObject {
            put("durationDemand", demand.payload())
            put("interiorTargetSeconds", target)
            put("estimatedAudioSecondsIsDiagnosticOnly", true)
            put("acceptanceAuthority", "decoded NORMAL audio frames, not text length or estimated seconds")
            correctionFloor(request)?.let { minimum ->
                put(
                    "durationCorrectionPlanning",
                    buildJsonObject {
                        put("direction", "EXPAND_MEANINGFUL_CONTENT")
                        put("minimumSourceCharacters", minimum)
                        put("basis", "previous measured NORMAL audio rate and unchanged minimum duration")
                        put("notAudioAcceptance", true)
                    },
                )
            }
            correctionCeiling(request)?.let { maximum ->
                put(
                    "durationCorrectionPlanning",
                    buildJsonObject {
                        put("direction", "SHORTEN_WITHOUT_LOSING_REQUIRED_CONTENT")
                        put("maximumSourceCharacters", maximum)
                        put("basis", "shorter source target; final NORMAL audio remains the authority")
                        put("notAudioAcceptance", true)
                    },
                )
            }
        }.toMutableMap()

        // 필수 시간 계약과 교정 지시를 구성한 뒤 일치하는 음성 설정에서만 샘플 측정치를 부가 정보로 제공한다.
        val language = request.getValue("userContext").jsonObject.getValue("learningLanguage").jsonPrimitive.content
        val voice = (request["referenceVoice"] as? JsonObject)?.get("voiceKey")?.jsonPrimitive?.content
        if (language.lowercase().substringBefore('-') == "ja" && voice in setOf("marin", "Kore")) {
            val observed = listOf(28 / 5.5, 29 / 6.35, 36 / 5.3)
            val mean = if (voice == "marin") observed.average() else 5.894
            result["empiricalPlanningReference"] = buildJsonObject {
                put("language", "ja")
                put("provider", if (voice == "marin") "openai" else "gemini")
                put("voice", voice)
                if (voice == "marin") put("model", "gpt-4o-mini-tts-2025-12-15")
                put("playbackSpeed", "NORMAL")
                put("sampleCount", if (voice == "marin") 3 else 30)
                put(
                    "observedCharactersPerSecond",
                    buildJsonObject {
                        put("min", if (voice == "marin") round(observed.min() * 1000) / 1000 else 4.813)
                        put("max", if (voice == "marin") round(observed.max() * 1000) / 1000 else 6.665)
                        put("mean", round(mean * 1000) / 1000)
                    },
                )
                put("approximateTargetCharacters", round(target * mean).toInt())
                put(
                    "scope",
                    if (voice == "marin") "small planning sample only; decoded NORMAL WAV remains the duration authority"
                    else "planning reference only; other languages/providers/voices are not calibrated",
                )
            }
        }
        return JsonObject(result)
    }

    /** PCM WAV의 채널·샘플률·프레임을 읽어 초를 계산한다. MIME이나 WAV 구조가 맞지 않으면 AUDIO_DECODE_FAILED를 던진다. */
    fun measuredSeconds(bytes: ByteArray, contentType: String): Double {
        if (contentType.substringBefore(';').lowercase() !in setOf(
                "audio/wav", "audio/x-wav", "audio/vnd.wave", "wav", "wave",
            )
        )
            throw ListeningProtocolFailure("AUDIO_DECODE_FAILED")
        try {
            require(
                bytes.size >= 44 && bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
                    bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WAVE",
            )

            // RIFF 헤더를 확인한 뒤 little-endian 청크를 순회한다. 다음 청크로 이동하기 전에 현재 청크의 범위와 패딩을 적용한다.
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 12
            var channels = 0
            var rate = 0
            var width = 0
            var audioSize: Int? = null
            while (offset + 8 <= bytes.size) {
                val chunk = bytes.copyOfRange(offset, offset + 4).toString(Charsets.US_ASCII)
                val size = buffer.getInt(offset + 4)
                require(size >= 0 && offset.toLong() + 8 + size <= bytes.size)
                if (chunk == "fmt ") {
                    require(size >= 16 && buffer.getShort(offset + 8).toInt() == 1)
                    channels = buffer.getShort(offset + 10).toInt()
                    rate = buffer.getInt(offset + 12)
                    width = buffer.getShort(offset + 22).toInt() / 8
                } else if (chunk == "data") audioSize = size
                offset += 8 + size + size % 2
            }

            // 형식 파라미터와 데이터 길이가 모두 있을 때만 완전한 프레임 수를 초 단위로 변환한다.
            require(channels in 1..2 && rate in 8000..96000 && width in 1..4)
            val size = checkNotNull(audioSize)
            require(size > 0 && size % (channels * width) == 0)
            return size.toDouble() / (channels * width * rate)
        } catch (_: Exception) {
            throw ListeningProtocolFailure("AUDIO_DECODE_FAILED")
        }
    }

    fun validate(seconds: Double, demand: ListeningDurationDemand) {
        if (seconds < demand.minimum) throw ListeningProtocolFailure("AUDIO_TOO_SHORT")
        if (seconds > demand.maximum) throw ListeningProtocolFailure("AUDIO_TOO_LONG")
    }
}
