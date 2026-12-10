package jp.co.translacat.languagelearning.shared.ai

import kotlinx.serialization.json.*
import kotlin.test.*

class ProviderRetryAfterTest {
    /** 유효한 양의 정수와 미제공 응답은 그대로 읽는다. 문자열·범위 초과·소수·null 값은 재시도할 수 없는 프로토콜 오류로 분류해야 한다. */
    @Test
    fun `숫자 cooldown을 보존하고 잘못된 프로토콜을 거절한다`() {
        // 준비
        val valid = buildJsonObject { put("retryAfterSeconds", 2) }
        val invalid = listOf(JsonPrimitive("2"), JsonPrimitive(0), JsonPrimitive(86_401), JsonPrimitive(1.5), JsonNull)

        // 실행 및 검증
        assertEquals(2L, providerRetryAfter(valid))
        assertNull(providerRetryAfter(JsonObject(emptyMap())))

        // 정상과 생략을 확인한 뒤 명시적인 잘못된 값만 거부하는지 검사한다.
        invalid.forEach { value ->
            val failure = assertFailsWith<ModelExecutionFailure> {
                providerRetryAfter(
                    JsonObject(mapOf("retryAfterSeconds" to value)),
                )
            }
            assertEquals("MODEL_EXECUTION_PROTOCOL", failure.code)
            assertFalse(failure.retryable)
        }
    }
}
