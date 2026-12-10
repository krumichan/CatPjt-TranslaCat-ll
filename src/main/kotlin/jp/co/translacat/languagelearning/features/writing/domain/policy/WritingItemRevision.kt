package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingItem
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.*

/** BE DailyWritingItemRevisionService의 필드 순서와 UTF-8 길이 prefix를 그대로 사용한다. */
internal object WritingItemRevision {
    /** 문항의 답안에 영향을 주는 필드에서 BE와 같은 리비전 값을 계산한다. 저장 ID와 최신 시각은 입력에 넣지 않는다. */
    fun of(item: WritingItem): String {
        val digest = MessageDigest.getInstance("SHA-256")

        // 이전 리비전과 호환되려면 문자열의 순서와 UTF-8 인코딩 길이를 그대로 적용해야 한다.
        listOf(
            item.order.toString(),
            item.difficulty.name,
            item.originText,
            item.keywordsJson,
            item.focusMetricsJson,
            item.focusReason,
            item.providedFactsJson,
            item.requiredIntentsJson,
            item.responseConstraintsJson,
        ).forEach { value ->
            // null은 빈 문자열과 다른 입력으로 구분한다. 길이 경계를 포함해 붙여 쓴 필드의 모호성을 피한다.
            if (value == null) digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(-1).array())
            else {
                val bytes = value.toByteArray(StandardCharsets.UTF_8)
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                digest.update(bytes)
            }
        }

        return HexFormat.of().formatHex(digest.digest())
    }
}
