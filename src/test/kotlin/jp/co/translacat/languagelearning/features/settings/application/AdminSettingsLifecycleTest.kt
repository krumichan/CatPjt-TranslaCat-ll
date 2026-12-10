package jp.co.translacat.languagelearning.features.settings.application

import jp.co.translacat.languagelearning.features.settings.domain.model.AdminSettings
import jp.co.translacat.languagelearning.features.settings.domain.model.AdminSettingsChange
import jp.co.translacat.languagelearning.features.settings.domain.repository.AdminSettingsRepository
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import kotlinx.coroutines.runBlocking
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import jp.co.translacat.languagelearning.support.SettingsFixtures as F

class AdminSettingsLifecycleTest {
    @Test
    fun `관리자 변경과 before after 감사는 동일 범위에서 처리된다`() = runBlocking {
        val work = FakeAdminWork();
        val result = UpdateAdminSettings(work).execute(987, AdminSettingsChange(dailyKeywordMaxCount = 8))
        assertEquals(8, result.dailyKeywordMaxCount); assertEquals(F.admin(), work.audit.single().second)
        assertEquals(result, work.audit.single().third); assertEquals(987L, work.audit.single().first)
    }

    @Test
    fun `검증 실패면 저장 및 감사가 모두 발생하지 않는다`() = runBlocking {
        val work = FakeAdminWork()
        assertFailsWith<LearningBusinessException> {
            UpdateAdminSettings(work).execute(
                987, AdminSettingsChange(dailyKeywordMaxCount = 21),
            )
        }
        assertEquals(F.admin(), work.current); assertTrue(work.audit.isEmpty())
    }

    @Test
    fun `감사 실패시 관리자 변경도 롤백된다`() = runBlocking {
        val work = FakeAdminWork().apply { failAudit = true }
        assertFailsWith<IllegalStateException> {
            UpdateAdminSettings(work).execute(
                987, AdminSettingsChange(dailyKeywordMaxCount = 8),
            )
        }
        assertEquals(F.admin(), work.current)
    }

    @Test
    fun `빈 변경도 감사는 기록하되 관리자 값은 그대로다`() = runBlocking {
        val work = FakeAdminWork(); UpdateAdminSettings(work).execute(987, AdminSettingsChange())
        assertEquals(F.admin(), work.current); assertEquals(1, work.audit.size)
    }

    @Test
    fun `관리자 식별자는 양수만 허용한다`() = runBlocking {
        val work = FakeAdminWork()
        assertFailsWith<IllegalArgumentException> { UpdateAdminSettings(work).execute(0, AdminSettingsChange()) }
        assertTrue(work.audit.isEmpty())
    }

    private class FakeAdminWork : AdminSettingsUnitOfWork {
        var current = F.admin();
        var failAudit = false
        val audit = mutableListOf<Triple<Long, AdminSettings, AdminSettings>>()
        /** 관리자 설정과 감사 목록을 수정하는 콜백을 실행한다. 실패하면 두 상태를 되돌리고 오류를 전파한다. */
        override suspend fun <T> execute(block: AdminSettingsTransaction.() -> T): T {
            // 기존 정책과 감사 목록 길이를 잡아 두어 새로 추가한 기록만 되돌릴 수 있게 한다.
            val before = current;
            val size = audit.size

            // 콜백에 같은 저장소를 노출해 저장 후 감사 실패도 모의 실행할 수 있게 한다.
            try {
                return block(
                    object : AdminSettingsTransaction {
                        override val nowUtc = F.now
                        override val settings = object : AdminSettingsRepository {
                            override fun loadForUpdate() = current
                            override fun save(settings: AdminSettings, adminUserId: Long, nowUtc: LocalDateTime) =
                                settings.also { current = it }

                            override fun appendAudit(
                                adminUserId: Long, before: AdminSettings, after: AdminSettings, nowUtc: LocalDateTime,
                            ) {
                                if (failAudit) error("감사 실패")
                                audit += Triple(adminUserId, before, after)
                            }
                        }
                    },
                )
            } catch (failure: Throwable) {
                // 정책과 감사 기록을 먼저 복원하고 호출자에게 원래 실패를 돌려준다.
                current = before;
                while (audit.size > size) audit.removeAt(audit.lastIndex);
                throw failure
            }
        }
    }
}
