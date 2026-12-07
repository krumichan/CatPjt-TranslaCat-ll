package jp.co.translacat.languagelearning.features.listening.infrastructure.persistence

import jp.co.translacat.languagelearning.features.listening.application.ListeningGenerationService
import jp.co.translacat.languagelearning.features.listening.application.ListeningSessionService
import jp.co.translacat.languagelearning.features.listening.application.ListeningTransaction
import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.features.settings.application.DefaultSettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.application.GetAdminSettings
import jp.co.translacat.languagelearning.features.settings.domain.model.NewUserSettings
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.ExposedAdminSettingsUnitOfWork
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.ExposedSettingsReadQueries
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.ExposedSettingsUnitOfWork
import jp.co.translacat.languagelearning.features.settings.infrastructure.persistence.repository.ExposedUserSettingsRepository
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.persistence.DatabaseFactory
import jp.co.translacat.languagelearning.shared.persistence.transaction.JdbcTransactionRunner
import jp.co.translacat.languagelearning.support.LocalScratchMysql
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.*

class ListeningStateIntegrationTestLanguageScope {
    private val clock = Clock.fixed(Instant.parse("2026-10-16T01:00:00Z"), ZoneOffset.UTC)
    private val date = LocalDate.parse("2026-10-16")
    private val dictationTasks = listOf(ListeningTaskType.DICTATION, ListeningTaskType.INTERPRETATION)

    // 호출자 거래에 사용자 904의 지정 언어·날짜·모드로 준비된 한 문항과 오디오를 저장하고 그 세트를 반환한다.
    private fun ListeningTransaction.readySet(
        language: String, learningDate: LocalDate = date, mode: String = "DICTATION",
    ): ListeningSetState {
        val setId = allocateId()
        val itemId = allocateId()
        val audioId = allocateId()

        // 참조할 blob과 checksum을 먼저 저장한 뒤 준비된 문항에 그 ID를 연결한다.
        val bytes = byteArrayOf(1, 2, 3)
        val checksum = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        insertAudio(
            ListeningAudioState(
                audioId, 904, itemId, 0, "audio/wav", checksum, bytes,
                nowUtc.plusDays(1), null
            )
        )

        val value = ListeningSetState(
            setId, 904, learningDate.toString(), "ko", language, mode, "MY_LEVEL", 1,
            buildJsonObject { put("originLanguage", "ko"); put("learningLanguage", language) }, status = "READY",
            items = listOf(ListeningItemState(itemId, 1, buildJsonObject {
                put("sourceText", if (language == "en") "I will visit the park." else "公園に行きます。")
            }, status = "READY", audioId = audioId, audioDurationMs = 1000)),
        )
        insertSet(value)
        return value
    }

    /** 진행 중인 일본어 세션을 만든 뒤 영어로 전환해 현재 언어의 자동 재개와 명시적 과거 세션 조회를 함께 확인한다. */
    @Test
    fun `일본어 진행 세션은 영어 자동 재개와 새 공식 세션을 막지 않고 명시 조회로 보존된다`() = LocalScratchMysql.use { db ->
        // 준비: 실제 저장소에 재생 가능한 두 언어의 세트를 만들고 일본어 세션을 먼저 시작한다.
        DatabaseFactory(db.settings()).use { factory -> runBlocking {
            val runner = JdbcTransactionRunner(factory.database, 4)
            val work = ExposedListeningUnitOfWork(runner, clock)
            val settings = DefaultSettingsServiceOperations(
                ExposedSettingsUnitOfWork(runner, clock), ExposedSettingsReadQueries(runner),
                GetAdminSettings(ExposedAdminSettingsUnitOfWork(runner)), clock,
            )
            val sets = work.write(904) {
                val repository = ExposedUserSettingsRepository { }
                val created = repository.create(NewUserSettings(904, 5, 5, 1, nowUtc))
                repository.save(created.copy(originLanguage = "ko", learningLanguage = "ja"))
                listOf(readySet("ja"), readySet("en"), readySet("en", date.minusDays(1)), readySet("en", mode = "SUMMARY"))
            }
            val service = ListeningSessionService(work, settings)
            val japanese = service.create(904, sets[0].id, dictationTasks, "ja-session")
            work.write(904) {
                val repository = ExposedUserSettingsRepository { }
                repository.save(checkNotNull(repository.findForUser(904)).copy(learningLanguage = "en"))
            }

            // 실행: 영어로 전환하면 이전 일본어 active는 자동 선택되지 않는다.
            assertNull(service.active(904))
            val english = service.create(904, sets[1].id, dictationTasks, "en-session")
            val englishActive = service.active(904)
            val sameLanguageConflict = assertFailsWith<LearningBusinessException> {
                service.create(904, sets[2].id, dictationTasks, "en-second-session")
            }

            // 검증: 같은 영어쌍의 중복만 차단하고 이전 언어의 명시 조회·재개는 계속 가능하다.
            assertEquals(english.id, englishActive?.id)
            assertEquals("LISTENING_ACTIVE_SESSION_EXISTS", sameLanguageConflict.code)
            assertEquals(japanese.setId, service.get(904, japanese.id).setId)
            assertEquals(japanese.id, service.resume(904, japanese.id).id)
            assertEquals(english.id, service.active(904)?.id)

            // 준비된 핵심 정리는 같은 언어의 받아쓰기 진행을 바꾸지 않고 개별 시작·재개한다.
            val summary = service.create(904, sets[3].id, listOf(ListeningTaskType.SUMMARY), "en-summary-session")
            assertEquals(listOf(ListeningTaskType.SUMMARY), summary.selectedTaskTypes)
            assertEquals(summary.id, service.resume(904, summary.id).id)
            assertEquals("IN_PROGRESS", service.get(904, english.id).status)
            assertEquals(summary.id, service.active(904)?.id)
            work.write(904) {
                val repository = ExposedUserSettingsRepository { }
                repository.save(checkNotNull(repository.findForUser(904)).copy(learningLanguage = "ja"))
            }
            assertEquals(japanese.id, service.active(904)?.id)
            assertEquals(3, work.read { sessions(904).size })
        } }
    }

    /** 준비된 음성은 보존하고 길이 실패 문항만 한 번 예약한다. */
    @Test
    fun legacyDurationFailureRetriesOnlyItsLogicalItem() = LocalScratchMysql.use { db ->
        DatabaseFactory(db.settings()).use { factory -> runBlocking {
            val runner = JdbcTransactionRunner(factory.database, 4)
            val work = ExposedListeningUnitOfWork(runner, clock)
            val settings = DefaultSettingsServiceOperations(
                ExposedSettingsUnitOfWork(runner, clock), ExposedSettingsReadQueries(runner),
                GetAdminSettings(ExposedAdminSettingsUnitOfWork(runner)), clock,
            )
            val original = work.write(904) {
                val ready = readySet("ja")
                updateSet(ready.copy(
                    status = "PARTIAL", targetItemCount = 2, generationFailure = "AUDIO_TOO_LONG",
                    items = ready.items + ListeningItemState(
                        allocateId(), 2, buildJsonObject { put("sourceText", "古い長文です。") },
                        status = "NOT_EVALUABLE", replacementSequence = 1, errorCode = "AUDIO_TOO_LONG",
                    ),
                ))
            }
            val service = ListeningGenerationService(work, settings)

            // 실행·검증: 레거시에는 실측 시간이 없어도 재준비를 예약하며 같은 버튼을 두 번 눌러도 한 건이다.
            val first = service.retryGeneration(904, original.id)
            assertEquals(first.revision, service.retryGeneration(904, original.id).revision)
            val queued = work.read { recoverable(10).single() }
            assertEquals(original.items.first(), first.items.first())
            assertNull(first.generationFailure)
            assertEquals("2", queued.payload.getValue("logicalItemIndex").jsonPrimitive.content)
            assertEquals("2", queued.payload.getValue("replacementSequence").jsonPrimitive.content)
            val correction = queued.payload.getValue("durationCorrection").jsonObject
            assertEquals("AUDIO_TOO_LONG", correction.getValue("previousDurationFailure").jsonPrimitive.content)
            assertFalse("previousMeasuredSeconds" in correction)
        } }
    }
}
