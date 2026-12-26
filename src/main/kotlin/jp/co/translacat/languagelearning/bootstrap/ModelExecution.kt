package jp.co.translacat.languagelearning.bootstrap

import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import jp.co.translacat.languagelearning.shared.ai.HttpModelExecution
import jp.co.translacat.languagelearning.shared.ai.ModelExecutionPort

/** AI 설정이 빠져도 활성 기능의 조회·저장 경로를 조립한다. 모델 요청은 전달 가능한 구성에서만 실행한다. */
internal fun Application.configureModelExecution() {
    fun value(key: String) = environment.config.propertyOrNull(key)?.getString()
    val features = listOf("writing", "practice", "listening", "speaking", "levelTest")
    if (features.none { value("$it.enabled")?.toBooleanStrictOrNull() == true }) return

    // 설정 유무와 관계없이 포트를 등록해, 모델이 필요한 단계에만 실패를 전달한다.
    val connection = environment.config.aiConnection()
    dependencies {
        provide<ModelExecutionPort> {
            connection?.let { HttpModelExecution(it.url, it.key) } ?: unconfiguredModel
        }
    }
}
