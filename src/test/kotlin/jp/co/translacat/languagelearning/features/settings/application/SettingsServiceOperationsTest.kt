package jp.co.translacat.languagelearning.features.settings.application

import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.support.MemorySettingsUnitOfWork
import kotlinx.coroutines.runBlocking
import java.time.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import jp.co.translacat.languagelearning.support.SettingsFixtures as F

class SettingsServiceOperationsTest {

    private class Queries : SettingsReadQueries {
        var timezone: String? = null
        var fail = false

        override suspend fun findTimezone(userId: Long): String? {
            if (fail) {
                error("테스트 조회 실패")
            }

            return timezone
        }

        override suspend fun listeningPolicy() = error("범위 밖")

        override suspend fun configuredLanguagePairs() = listOf(
            ConfiguredLanguagePair(
                originLanguage = "ko",
                learningLanguage = "ja",
            ),
        )
    }

    /** 설정 저장소 대역, 읽기 포트, 고정 UTC 시각을 조합해 조회 전용 테스트에 전달한다. 관리자 쓰기는 허용하지 않는다. */
    private fun operations(
        work: MemorySettingsUnitOfWork,
        queries: Queries,
        instant: Instant,
    ) = DefaultSettingsServiceOperations(
        unitOfWork = work,
        queries = queries,
        getAdmin = GetAdminSettings(
            object : AdminSettingsUnitOfWork {
                override suspend fun <T> execute(
                    block: AdminSettingsTransaction.() -> T,
                ): T = error("범위 밖")
            },
        ),
        clock = Clock.fixed(
            instant,
            ZoneOffset.UTC,
        ),
    )

    /** 아직 설정을 만들지 않은 사용자의 학습일은 기본 시간대로 계산하며 저장 부작용이 없는지 확인한다. */
    @Test
    fun `설정 없는 날짜 조회는 learner와 개인 설정을 만들지 않는다`() {
        runBlocking {
            val work = MemorySettingsUnitOfWork()
            // 저장된 시간대가 없는 읽기 포트를 넘겨 기본 날짜 계산만 실행한다.
            val queries = Queries()

            val op = operations(
                work = work,
                queries = queries,
                instant = Instant.parse("2026-09-24T00:30:00Z"),
            )

            assertEquals(
                LocalDate.of(2026, 9, 24),
                op.learningDate(123),
            )


            // 조회 때문에 가짜 learner나 설정 행이 생성되지 않았는지 두 저장 상태를 확인한다.
            assertTrue(work.learners.isEmpty())
            assertTrue(work.rows.isEmpty())
        }
    }

    /** 날짜가 서로 다른 UTC와 사용자 시간대를 준비해 현재 저장된 시간대의 현지 날짜를 반환하는지 확인한다. */
    @Test
    fun `날짜 조회는 현재 저장된 timezone만 사용한다`() {
        runBlocking {
            val work = MemorySettingsUnitOfWork()
            // 뉴욕에서는 UTC 자정 이후에도 전날인 시각을 골라 기본 시간대 사용 여부를 드러낸다.
            val queries = Queries().apply {
                timezone = "America/New_York"
            }

            val op = operations(
                work = work,
                queries = queries,
                instant = Instant.parse("2026-09-24T00:30:00Z"),
            )

            assertEquals(
                LocalDate.of(2026, 9, 23),
                op.learningDate(123),
            )


            // 시간대 읽기만 수행하므로 같은 요청이 개인 설정을 만들면 안 된다.
            assertTrue(work.rows.isEmpty())
        }
    }

    /** 저장 시간대 누락과 조회 실패를 구분해 읽기 포트의 오류가 호출자에게 그대로 전파되는지 확인한다. */
    @Test
    fun `조회 장애를 기본 timezone으로 숨기지 않는다`() {
        runBlocking {
            // 조회는 수행하지만 예외를 내는 포트로 빈 결과와 다른 경로를 강제한다.
            val queries = Queries().apply {
                fail = true
            }

            val op = operations(
                work = MemorySettingsUnitOfWork(),
                queries = queries,
                instant = Instant.EPOCH,
            )

            assertFailsWith<IllegalStateException> {
                op.learningDate(123)
            }
        }
    }

    /** 적용일이 된 시간대 예약을 snapshot에서 승격한 뒤 새 활성값으로 학습일을 계산하는지 확인한다. */
    @Test
    fun `snapshot 날짜는 pending timezone 승격 뒤의 활성값으로 계산한다`() {
        runBlocking {
            // 기존 시간대와 예약 시간대의 현지 날짜가 다른 시각을 사용하여 두 단계의 순서를 검증한다.
            val work = MemorySettingsUnitOfWork().apply {
                now = LocalDateTime.parse("2026-09-24T00:30:00")

                rows[123] = F.configured().copy(
                    pendingTimezone = "America/New_York",
                    pendingEffectiveDate = LocalDate.of(2026, 9, 24),
                )
            }

            val result = operations(
                work = work,
                queries = Queries(),
                instant = Instant.parse("2026-09-24T00:30:00Z"),
            ).userSnapshot(123)

            assertEquals(
                "America/New_York",
                result.result.settings.timezone,
            )


            // 시간대만 갱신되고 날짜가 이전 시간대로 남는 경우도 이 비교에서 실패해야 한다.
            assertEquals(
                LocalDate.of(2026, 9, 23),
                result.learningDate,
            )
        }
    }

    /** 구성된 언어쌍 목록의 읽기는 조회 포트만 사용하고 개인 설정 초기화나 승격을 실행하지 않는지 확인한다. */
    @Test
    fun `언어쌍 조회는 설정 최초 생성이나 pending 승격을 호출하지 않는다`() {
        runBlocking {
            val work = MemorySettingsUnitOfWork()


            // 빈 쓰기 저장소와 언어쌍을 제공하는 읽기 포트를 분리하여 결과의 출처를 확인한다.
            assertEquals(
                listOf(
                    ConfiguredLanguagePair(
                        originLanguage = "ko",
                        learningLanguage = "ja",
                    ),
                ),
                operations(
                    work = work,
                    queries = Queries(),
                    instant = Instant.EPOCH,
                ).configuredLanguagePairs(),
            )

            assertTrue(work.rows.isEmpty())
        }
    }

    /** snapshot과 학습 날짜 조회는 각각 사용자 ID가 0 또는 음수일 때 오류를 반환하는지 확인한다. */
    @Test
    fun `사용자 식별자는 양수만 허용한다`() {
        runBlocking {
            val op = operations(
                work = MemorySettingsUnitOfWork(),
                queries = Queries(),
                instant = Instant.EPOCH,
            )

            // 두 조회 진입점에 경계값을 나눠 전달해 어느 경로에서도 잘못된 사용자 ID를 받아들이지 않게 한다.
            assertFailsWith<IllegalArgumentException> {
                op.userSnapshot(0)
            }

            assertFailsWith<IllegalArgumentException> {
                op.learningDate(-1)
            }
        }
    }
}
