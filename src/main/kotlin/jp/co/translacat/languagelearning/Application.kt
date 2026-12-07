package jp.co.translacat.languagelearning

import io.ktor.server.application.*
import jp.co.translacat.languagelearning.bootstrap.*

/** LL Ktor의 진입점이다. 공통 HTTP 계약을 설치한 다음 저장소와 외부 실행기를 준비하고, 등록된 의존성을 사용하는 기능별 API와 작업을 연결한다. */
suspend fun Application.module() {
    configureHttp()
    configureMonitoring()
    configureSerialization()

    configureStatusPages()
    configureRequestValidation()

    // 기능 경로를 열기 전에 공용 저장소·모델의 의존성을 등록한다. DB 초기화 실패는 기동 단계에서 드러난다.
    configureDependencyInjection()
    configurePersistence()
    configureModelExecution()

    // 위에서 등록한 인프라와 인증을 전제로 진입 경로와 상태 서비스를 순서대로 조립한다.
    configureRouting()
    configureSettingsHttp()
    configureKeywordHttp()
    configureGrowth()
    configureLevelTest()

    // 말하기 발행기가 제공될 수 있도록 자동 연습을 켜기 전에 말하기를 조립한다.
    val automaticSpeaking = configureSpeaking()
    configureAutoPractice(automaticSpeaking)
    configureWriting()
    configurePractice()
    configureListening()
    configureWebAi()
    configureOverview()

    // 삭제 시 필요한 음성 저장소와 쓰기 작업 캐시는 각 기능을 조립한 뒤에 참조할 수 있다.
    configureAccountDeletion()
}
