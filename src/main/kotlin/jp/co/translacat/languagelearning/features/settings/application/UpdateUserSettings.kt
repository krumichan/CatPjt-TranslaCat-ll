package jp.co.translacat.languagelearning.features.settings.application

import jp.co.translacat.languagelearning.features.settings.application.model.UserSettingsResult
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettingsChange
import jp.co.translacat.languagelearning.features.settings.domain.policy.UserSettingsPolicy

internal class UpdateUserSettings(private val unitOfWork: SettingsUnitOfWork) {
    /** 인증된 사용자의 부분 변경을 반영하고 저장된 설정과 조회 시점의 정책 한도를 반환한다. 검증 오류는 전파한다. */
    suspend fun execute(userId: Long, change: UserSettingsChange): UserSettingsResult {
        require(userId > 0) { "userId는 양수여야 합니다." }
        return unitOfWork.execute {
            // 적용일이 지난 예약과 현재 범위를 먼저 동기화해야 PATCH가 활성 상태와 남은 예약을 기준으로 계산된다.
            val current = loadCurrentUserSettings(userId)
            val changed = UserSettingsPolicy.change(current.settings, change, current.policy, nowUtc)

            // 요청 검증에 실패하면 앞서 수행한 조회 승격/보정도 같은 트랜잭션에서 롤백한다.
            // 같은 Task 재선택도 오래된 세션 이벤트보다 새로운 사용자 의사다.
            val guarded = if (change.defaultListeningTaskTypes != null) changed.copy(
                updatedAt = maxOf(nowUtc, current.settings.updatedAt.plusNanos(1000)),
            ) else changed
            UserSettingsResult(saveIfChanged(current.settings, guarded), current.policy)
        }
    }
}
