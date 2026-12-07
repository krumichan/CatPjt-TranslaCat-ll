package jp.co.translacat.languagelearning.features.leveltest.application

import jp.co.translacat.languagelearning.features.leveltest.api.LevelResponseMapper
import jp.co.translacat.languagelearning.features.leveltest.domain.exception.LevelTestException
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelEvaluationData
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelReferenceAudio
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelSubmission
import jp.co.translacat.languagelearning.features.leveltest.domain.model.LevelTestSessionStatus
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelQuestionPolicy
import jp.co.translacat.languagelearning.features.leveltest.domain.policy.LevelTestRules
import jp.co.translacat.languagelearning.features.leveltest.infrastructure.storage.LocalLevelTestAudioStore
import jp.co.translacat.languagelearning.features.leveltest.support.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.util.*
import kotlin.test.*

class LevelQuestionAudioTest {
    /** 빈 재고에서 첫 문항을 요청하면 AI 후보가 검증·저장되고, 같은 요청의 재조회 결과와 다음 슬롯의 준비 상태가 보존되는지 확인한다. */
    @Test
    fun `빈 문제풀은 AI 생성과 검증 후 현재 문항으로 저장한다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val ctx = TestLevelContext();
            val ai = TestLevelAi();
            val audio = LevelAudioService(w, MemoryAudioStore(), "http://localhost")
            val s = LevelSessionService(w, ctx).start(123, null, "start")
            val service = LevelQuestionService(w, ctx, ai, audio)

            // 첫 호출에 빈 재고를 주어 생성·저장이 실제로 일어나게 한다.
            val item = service.current(123, s.id)

            // 현재 문항이 한 번만 저장되고 다시 요청해도 기존 문항을 받는지 확인한다.
            assertEquals(1, item.questionNumber);
            assertEquals(1, w.repo.pool.size);
            assertEquals(1, w.repo.items.size)
            assertEquals(item, service.current(123, s.id))
            assertTrue(w.repo.candidates.values.any { it.questionNumber == 2 && it.status == "PENDING" })
        }
    }

    /** AI가 학습 언어와 다른 지시문을 반환하면 활성 문항이 추가되지 않고 생성 후보만 실패로 기록되는지 확인한다. */
    @Test
    fun `잘못된 AI 언어 문항은 저장하지 않고 후보 실패를 남긴다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val ctx = TestLevelContext();
            val ai = TestLevelAi();
            val audio = LevelAudioService(w, MemoryAudioStore(), "http://localhost")
            ai.generateCall =
                { c, _ -> LevelFixtures.question(c.session, c.number, c.band).copy(instructionLanguage = "ko") }
            val s = LevelSessionService(w, ctx).start(123, null, "start")

            // 잘못된 언어에서 생성 호출은 끝나게 하되, 검증 실패가 세션에 문항을 남기는지 따로 본다.
            assertFailsWith<LevelTestException> { LevelQuestionService(w, ctx, ai, audio).current(123, s.id) }
            assertTrue(w.repo.items.isEmpty());
            assertEquals("FAILED", w.repo.candidates.values.single().status)
        }
    }

    /** 생성기가 결과를 반환하기 직전에 lease가 만료되면 늦게 끝난 문항이 세션과 공용 재고에 저장되지 않는지 확인한다. */
    @Test
    fun `생성 중 lease 만료는 늦은 문항을 붙이지 않는다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val ctx = TestLevelContext();
            val ai = TestLevelAi();
            val audio = LevelAudioService(w, MemoryAudioStore(), "http://localhost")
            ai.generateCall = { c, _ ->
                // 정상 후보를 반환하기 전에 시각만 진행시켜 실패 원인을 lease 경계로 고정한다.
                w.now = w.now.plusSeconds(31);
                LevelFixtures.question(c.session, c.number, c.band)
                    .copy(
                        diversityMetadata = LevelFixtures.question(c.session, c.number, c.band).diversityMetadata.copy(
                            scenarioCategory = c.scenarios.first(),
                        ),
                    )
            }
            val s = LevelSessionService(w, ctx).start(123, null, "start")
            assertFailsWith<LevelTestException> { LevelQuestionService(w, ctx, ai, audio, 30).current(123, s.id) }

            // 실패 뒤 사용자 문항과 재사용 후보 어느 쪽에도 부작용이 없어야 한다.
            assertTrue(w.repo.items.isEmpty()); assertTrue(w.repo.pool.isEmpty())
        }
    }

    /** 보충이 꺼진 기본 설정으로 한 번 실행해 모델 호출과 문제풀 저장이 모두 생략되는지 확인한다. */
    @Test
    fun `자동 보충은 관리자 정책이 꺼져 있으면 AI를 호출하지 않는다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val ctx = TestLevelContext();
            val ai = TestLevelAi();
            var calls = 0

            // 예기치 않은 외부 호출은 즉시 드러나도록 횟수를 세고 실패하도록 만든다.
            ai.generateCall = { _, _ -> calls++; error("호출 금지") }
            LevelPoolMaintenance(w, ctx, ai, LevelAudioService(w, MemoryAudioStore(), "http://localhost")).refillOnce()
            assertEquals(0, calls);
            assertTrue(w.repo.pool.isEmpty())
        }
    }

    @Test
    fun `활성화한 자동 보충은 한 번에 한 후보만 저장한다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val ctx = TestLevelContext(); ctx.value = ctx.value.copy(poolReplenishmentEnabled = true)
            LevelPoolMaintenance(
                w, ctx, TestLevelAi(), LevelAudioService(w, MemoryAudioStore(), "http://localhost"),
            ).refillOnce()
            assertEquals(1, w.repo.pool.size); assertNull(w.repo.maintenance)
        }
    }

    /** 예약 키에 잘못된 토큰을 먼저 보내 거절을 확인한 뒤, 올바른 토큰으로 같은 바이트를 재전송해 저장이 하나로 수렴하는지 확인한다. */
    @Test
    fun `업로드는 예약된 토큰으로만 가능하고 같은 바이트 재전송은 허용한다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val store = MemoryAudioStore();
            val audio = LevelAudioService(w, store, "http://localhost")
            val upload = audio.reserveReference(123);
            val token = URI(upload.uploadUrl).rawQuery.substringAfter("token=")
            assertFailsWith<LevelTestException> {
                audio.upload(
                    upload.objectKey, "wrong", LevelFixtures.wav, "audio/wav",
                )
            }

            // 올바른 토큰으로 중복 업로드한 뒤 같은 저장 객체와 체크섬으로 검증할 수 있어야 한다.
            repeat(2) { audio.upload(upload.objectKey, token, LevelFixtures.wav, "audio/wav") }
            audio.verify(
                LevelReferenceAudio(upload.objectKey, "audio/wav", 1000, LevelTestRules.sha256(LevelFixtures.wav)),
                upload,
            )
            assertEquals(1, store.data.size); assertTrue(audio.healthy(upload.objectKey))
        }
    }

    /** 저장된 음성의 체크섬 불일치와 예약 만료 후의 재업로드가 각각 거절되는지 확인한다. */
    @Test
    fun `만료된 업로드 토큰과 체크섬 불일치를 거부한다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val audio = LevelAudioService(w, MemoryAudioStore(), "http://localhost")
            val upload = audio.reserveReference(123);
            val token = URI(upload.uploadUrl).rawQuery.substringAfter("token=")

            // 먼저 유효한 객체를 올려 체크섬 검사 실패를 재현한다. 토큰 자체의 유효성은 이 시점에 유지한다.
            audio.upload(upload.objectKey, token, LevelFixtures.wav, "audio/wav")
            assertFailsWith<LevelTestException> {
                audio.verify(
                    LevelReferenceAudio(upload.objectKey, "audio/wav", 1000, "wrong"), upload,
                )
            }

            // 같은 키를 쓰고 시각만 움직여 이전 토큰이 만료됐는지 확인한다.
            w.now = w.now.plusMinutes(11)
            assertFailsWith<LevelTestException> {
                audio.upload(
                    upload.objectKey, token, LevelFixtures.wav, "audio/wav",
                )
            }
        }
    }

    /** 소유자라도 완료 전에는 답변 음성을 읽을 수 없고, 완료 후에는 본인만 읽으며 보관기한 이후에는 객체가 정리되는지 확인한다. */
    @Test
    fun `답변 음성은 완료 전에는 노출하지 않고 7일 후 정리한다`() {
        runBlocking {
            val w = MemoryLevelTest();
            val ctx = TestLevelContext();
            val store = MemoryAudioStore();
            val audio = LevelAudioService(w, store, "http://localhost")
            val session = w.repo.saveSession(LevelFixtures.session());
            val item = w.repo.saveItem(LevelFixtures.item(session, 18))
            val saved = audio.storeAnswer(123, LevelFixtures.wav, "audio/wav")
            w.repo.saveSubmission(
                LevelSubmission(
                    itemId = item.id, idempotencyKey = "audio", fingerprint = "hash", audioKey = saved.key,
                    submittedAt = w.now,
                ),
            )

            // 저장과 공개 가능 시점은 별개다. 동일 객체로 미완료·완료·다른 사용자 조회를 순서대로 확인한다.
            val reads = LevelReadService(w, audio, TestLevelAi(), ctx)
            assertFailsWith<LevelTestException> { reads.answer(123, item.id) }
            w.repo.saveSession(session.copy(status = LevelTestSessionStatus.COMPLETED))
            assertTrue(reads.answer(123, item.id).bytes.contentEquals(LevelFixtures.wav))
            assertFailsWith<LevelTestException> { reads.answer(456, item.id) }

            // 보관 기한을 넘긴 뒤 작업을 실행해 상태와 실제 파일이 모두 정리되는지 확인한다.
            w.now = w.now.plusDays(7);
            audio.sweep()

            assertEquals("DELETED", w.repo.audio(saved.key)?.status);
            assertFalse(store.exists(saved.key))
        }
    }

    /** 임시 저장소에서 같은 바이트의 재전송은 허용하되, 경로 탈출과 같은 키의 다른 바이트 덮어쓰기를 거부하는지 확인한다. */
    @Test
    fun `로컬 파일 저장은 경로 탈출과 기존 바이트 덮어쓰기를 거부한다`() {
        runBlocking {
            val root = Files.createTempDirectory("ll-level-audio-test")
            try {
                val store = LocalLevelTestAudioStore(root);
                val key = "${UUID.randomUUID()}.audio"
                store.store(key, LevelFixtures.wav); store.store(key, LevelFixtures.wav)

                // 정상 게시와 재전송 뒤 금지된 쓰기를 시도한다. 기존 콘텐츠가 살아 있어야 한다.
                assertFailsWith<Exception> { store.store("../outside.audio", LevelFixtures.wav) }
                assertFailsWith<Exception> { store.store(key, LevelFixtures.wav + 1.toByte()) }

                // 원본이 보존됐음을 확인한 뒤 같은 키의 삭제도 확인한다.
                assertTrue(store.load(key).contentEquals(LevelFixtures.wav));
                store.delete(key);
                assertFalse(store.exists(key),)
            } finally {
                Files.walk(root)
                    .use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
            }
        }
    }

    /** 따라 말하기 두 슬롯의 활성 응답에서 원문을 일반 프롬프트로 숨기고, 18번에만 전용 필드를 표시하는지 확인한다. */
    @Test
    fun `활성 따라말하기 원문은 18번만 별도 필드에 노출한다`() {
        val s = LevelFixtures.session().copy(id = 1)
        for (n in 18..19) {
            val i = LevelFixtures.item(s, n)
                .copy(
                    data = LevelFixtures.question(s, n)
                        .copy(
                            promptText = "秘密の原文です。",
                            referencePayload = buildJsonObject { put("referenceText", "秘密の原文です。") },
                        ),
                )

            // 원문이 모두 들어 있는 문항을 매핑한 뒤 두 공개 필드를 독립적으로 검사한다.
            val dto = LevelResponseMapper.question(s, i, null, true)
            assertEquals("", dto.promptText)
            if (n == 18) assertEquals("秘密の原文です。", dto.repeatReferenceText) else assertNull(
                dto.repeatReferenceText,
            )
        }
    }

    /** 정상 평가 계약을 먼저 확인한 뒤 세션 ID, 점수 상한, 필수 점수 각각을 어길 때 거절되는지 확인한다. */
    @Test
    fun `평가 응답의 다른 세션 점수와 비정상 score를 거부한다`() {
        val s = LevelFixtures.session().copy(id = 1);
        val i = LevelFixtures.item(s, 13).copy(id = 1)
        val e = LevelEvaluationData(
            sessionId = 1, itemId = 1, domain = i.data.domain, itemType = i.data.itemType, evaluable = true, score = 80,
            evaluationVersion = "test",
        )

        // 기준 평가가 유효해야 이후 한 필드씩 바꾼 실패를 해당 변경에 귀속할 수 있다.
        LevelQuestionPolicy.validateEvaluation(e, s, i)
        assertFailsWith<LevelTestException> { LevelQuestionPolicy.validateEvaluation(e.copy(sessionId = 2), s, i) }
        assertFailsWith<LevelTestException> { LevelQuestionPolicy.validateEvaluation(e.copy(score = 101), s, i) }
        assertFailsWith<LevelTestException> { LevelQuestionPolicy.validateEvaluation(e.copy(score = null), s, i) }
    }
}
