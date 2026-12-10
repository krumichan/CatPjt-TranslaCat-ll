package jp.co.translacat.languagelearning.support

import jp.co.translacat.languagelearning.features.learner.domain.model.Learner
import jp.co.translacat.languagelearning.features.learner.domain.repository.LearnerRepository
import jp.co.translacat.languagelearning.features.settings.application.SettingsTransaction
import jp.co.translacat.languagelearning.features.settings.application.SettingsUnitOfWork
import jp.co.translacat.languagelearning.features.settings.domain.model.NewUserSettings
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettings
import jp.co.translacat.languagelearning.features.settings.domain.repository.SettingsPolicyRepository
import jp.co.translacat.languagelearning.features.settings.domain.repository.UserSettingsRepository
import java.time.LocalDateTime

/** 단위 테스트용이다. 실제 DB의 잠금/롤백은 별도 MySQL 테스트로 검증한다. */
internal class MemorySettingsUnitOfWork : SettingsUnitOfWork {
    var now = SettingsFixtures.now
    var policy = SettingsFixtures.policy()
    var learnerStatus = "ACTIVE"
    val learners = mutableSetOf<Long>()
    val rows = mutableMapOf<Long, UserSettings>()
    var saves = 0
    var failSave = false

    /** 메모리에 설정 변경을 기록하며 콜백 실패 시 기존 행과 learner 집합을 복원하는 테스트 대역이다. */
    override suspend fun <T> execute(block: SettingsTransaction.() -> T): T {
        // 최초 생성과 후속 설정 저장이 서로 다른 시점에 실패할 수 있어 두 컬렉션을 미리 복사한다.
        val oldRows = rows.toMap();
        val oldLearners = learners.toSet()

        // 동일한 메모리 범위를 넘겨 애플리케이션의 조회·생성·변경 순서를 관측한다.
        try {
            return block(
                object : SettingsTransaction {
                    override val nowUtc: LocalDateTime get() = now
                    override val learners = object : LearnerRepository {
                        override fun ensureAndLock(userId: Long, nowUtc: LocalDateTime): Learner {
                            this@MemorySettingsUnitOfWork.learners += userId
                            return Learner(userId, learnerStatus, 0, nowUtc, nowUtc)
                        }
                    }
                    override val policies = object : SettingsPolicyRepository {
                        override fun loadInitialPolicy() = policy
                    }
                    override val userSettings = object : UserSettingsRepository {
                        override fun findForUser(userId: Long) = rows[userId]
                        override fun create(settings: NewUserSettings): UserSettings =
                            SettingsFixtures.user(settings.userId).copy(
                                dailySentenceCount = settings.dailySentenceCount,
                                dailySpeakingGoalMinutes = settings.dailySpeakingGoalMinutes,
                                dailyListeningGoalCount = settings.dailyListeningGoalCount,
                                createdAt = now,
                                updatedAt = now,
                            ).also { rows[it.userId] = it }

                        override fun save(settings: UserSettings): UserSettings {
                            if (failSave) error("테스트 저장 실패")
                            saves++; rows[settings.userId] = settings; return settings
                        }
                    }
                },
            )
        } catch (failure: Throwable) {
            // 테스트가 오류를 관측하기 전에 두 저장 상태를 복원하여 부분 변경이 남지 않게 한다.
            rows.clear();
            rows.putAll(oldRows);
            learners.clear();
            learners.addAll(oldLearners);
            throw failure
        }
    }
}
