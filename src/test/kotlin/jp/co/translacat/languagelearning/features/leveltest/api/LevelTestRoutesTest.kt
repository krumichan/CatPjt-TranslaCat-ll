package jp.co.translacat.languagelearning.features.leveltest.api

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.config.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import jp.co.translacat.languagelearning.bootstrap.configureInternalAuthentication
import jp.co.translacat.languagelearning.bootstrap.configureSerialization
import jp.co.translacat.languagelearning.bootstrap.configureStatusPages
import jp.co.translacat.languagelearning.features.leveltest.application.*
import jp.co.translacat.languagelearning.features.leveltest.support.*
import jp.co.translacat.languagelearning.shared.security.InternalApiSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.long
import java.time.Instant
import java.util.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LevelTestRoutesTest {
    /** 동일 키 재전송의 직접 선택 결과가 한 건으로 수렴하고, 본인 조회는 0문항 이력을 읽으며 다른 사용자에게는 반환되지 않는지 확인한다. */
    @Test
    fun `직접 선택은 0문항 결과와 이력으로 조회되며 다른 소유자에게 노출되지 않는다`() {
        app { work ->
            // 준비 및 실행: 같은 키를 재전송해도 최초 결과 하나만 생성한다.
            val payload = """{"band":"B2","idempotencyKey":"http-selection"}"""
            val first = client.post("$root/self-selection") {
                bearerAuth(token()); contentType(ContentType.Application.Json); setBody(payload)
            }
            assertEquals(HttpStatusCode.OK, first.status)
            val body = Json.parseToJsonElement(first.bodyAsText()).jsonObject
            val id = body.getValue("sessionId").jsonPrimitive.long
            val replay = client.post("$root/self-selection") {
                bearerAuth(token()); contentType(ContentType.Application.Json); setBody(payload)
            }

            // 검증: 시험 문항·평가 없이 본인의 저장 결과를 읽는다.
            assertEquals(first.bodyAsText(), replay.bodyAsText())
            assertEquals("SELF_SELECTED", body.getValue("sessionType").jsonPrimitive.content)
            assertEquals("0", body.getValue("totalQuestions").jsonPrimitive.content)
            assertEquals(HttpStatusCode.OK, client.get("$root/sessions/$id/result") { bearerAuth(token()) }.status)
            assertEquals(HttpStatusCode.OK, client.get("$root/history") { bearerAuth(token()) }.status)

            // 동일 결과를 본인이 읽을 수 있음을 확인한 뒤 타인 조회와 새 키로의 덮어쓰기를 검증한다.
            assertEquals(HttpStatusCode.NotFound,
                client.get("$root/sessions/$id/result") { bearerAuth(token(456)) }.status)
            assertEquals(HttpStatusCode.Conflict, client.post("$root/self-selection") {
                bearerAuth(token()); contentType(ContentType.Application.Json)
                setBody("""{"band":"B3","idempotencyKey":"overwrite"}""")
            }.status)
            assertEquals(1, work.repo.sessions.size)
            assertTrue(work.repo.items.isEmpty())
            assertTrue(work.repo.evaluations.isEmpty())
        }
    }

    /** 인증 누락, 허용되지 않는 상위 band, 외부의 점수·소유자 필드, 멱등 키 누락이 세션 저장 전에 각각 차단되는지 확인한다. */
    @Test
    fun `직접 선택의 권한과 엄격한 입력 계약을 확인한다`() {
        app { work ->
            // 준비 및 실행: 화면을 우회한 요청도 같은 서버 검증을 통과해야 한다.
            assertEquals(HttpStatusCode.Unauthorized, client.post("$root/self-selection") {
                contentType(ContentType.Application.Json)
                setBody("""{"band":"B1","idempotencyKey":"anonymous"}""")
            }.status)

            // 정상 사용자 권한을 사용해도 요청 형식과 허용 범위 검증을 통과해야 한다.
            listOf(
                """{"band":"B4","idempotencyKey":"upper"}""",
                """{"band":"B5","idempotencyKey":"upper"}""",
                """{"band":"B2","idempotencyKey":"inject","baseLevelScore":99}""",
                """{"band":"B2","idempotencyKey":"inject","userId":456}""",
                """{"band":"B1"}""",
            ).forEach { payload ->
                assertEquals(HttpStatusCode.BadRequest, client.post("$root/self-selection") {
                    bearerAuth(token()); contentType(ContentType.Application.Json); setBody(payload)
                }.status)
            }

            // 검증: 잘못된 요청은 세션과 기준점 모두 남기지 않는다.
            assertTrue(work.repo.sessions.isEmpty())
            assertTrue(work.repo.baselines.isEmpty())
        }
    }

    private val key = ByteArray(32) { it.toByte() }
    private val settings = InternalApiSettings(enabled = true, secretBase64 = Base64.getEncoder().encodeToString(key))
    private val root = "/internal/v1/language-learning/level-test"
    private fun token(user: Long = 123, use: String = "ll-internal"): String = JWT.create()
        .withIssuer("translacat-be")
        .withAudience("translacat-ll")
        .withSubject(user.toString())
        .withClaim("service", "translacat-be")
        .withClaim("tokenUse", use)
        .withArrayClaim("roles", arrayOf("USER"))
        .withIssuedAt(Date.from(Instant.now()))
        .withExpiresAt(Date.from(Instant.now().plusSeconds(60)))
        .sign(Algorithm.HMAC256(key))

    /** 메모리 저장소와 모의 AI를 실제 Ktor 레벨 라우트에 연결한다. 테스트 블록에는 서버 클라이언트와 조회 가능한 동일 작업 상태를 전달한다. */
    private fun app(block: suspend ApplicationTestBuilder.(MemoryLevelTest) -> Unit) = testApplication {
        environment { config = MapApplicationConfig() }
        val work = MemoryLevelTest();
        val context = TestLevelContext();
        val ai = TestLevelAi();
        val audio = LevelAudioService(work, MemoryAudioStore(), "http://localhost")

        // 각 테스트의 독립 저장소를 만든 뒤 직렬화·오류 매핑·인증을 설치해 제품과 같은 라우트 계약을 확인한다.
        application {
            configureSerialization();
            configureStatusPages();
            configureInternalAuthentication(settings)
            routing {
                levelTestRoutes(
                    work, LevelSessionService(work, context), LevelQuestionService(work, context, ai, audio),
                    LevelAnswerService(work, context, ai, audio), LevelReadService(work, audio, ai, context), audio,
                )
            }
        }
        block(work)
    }

    @Test
    fun `인증이 없는 조회와 서비스 조회용 토큰으로는 사용자 세션을 만들지 않는다`() {
        app { work ->
            assertEquals(HttpStatusCode.Unauthorized, client.get("$root/status").status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("$root/status") { bearerAuth(token(use = "ll-settings-service")) }.status,
            )
            assertTrue(work.repo.sessions.isEmpty())
        }
    }

    /** 초기 상태 조회는 가능하지만 이전 Core 동기화 엔드포인트는 노출되지 않으며 조회가 세션을 생성하지 않는지 확인한다. */
    @Test
    fun `옛 Core 기준점 전달 경로 없이 현재 초기 상태를 조회한다`() {
        app { work ->
            // 준비 및 실행
            val status = client.get("$root/status") { bearerAuth(token()) }

            // 검증: 현재 초기 흐름은 유지하며 옛 동기화 wrapper는 노출하지 않는다.
            assertEquals(HttpStatusCode.OK, status.status)
            assertEquals(HttpStatusCode.NotFound, client.get("$root/baseline") { bearerAuth(token()) }.status)
            assertEquals(HttpStatusCode.NotFound, client.get("$root/completions") { bearerAuth(token()) }.status)
            assertTrue(work.repo.sessions.isEmpty())
        }
    }

    /** 첫 문항을 열고 답변하지 않은 사용자가 직접 선택을 확정하면 이전 세션이 폐기 상태가 되고 현재 문항에는 접근할 수 없는지 확인한다. */
    @Test
    fun `미응답 최초 테스트를 직접 선택으로 전환할 수 있다`() {
        app { work ->
            // 준비: 사용자가 첫 테스트의 문항만 열었다.
            val active = LevelSessionService(work, TestLevelContext()).start(123, null, "opened")
            assertEquals(HttpStatusCode.OK, client.get("$root/sessions/${active.id}/current-item") {
                bearerAuth(token())
            }.status)

            // 실제로 첫 문항을 연 다음 상태를 읽어, 진행 중 세션이 있어도 전환 자격이 남았는지 확인한다.
            val status = client.get("$root/status") { bearerAuth(token()) }
            assertEquals(HttpStatusCode.OK, status.status)
            val body = Json.parseToJsonElement(status.bodyAsText()).jsonObject
            assertEquals(active.id, body.getValue("activeSessionId").jsonPrimitive.long)
            assertTrue(body.getValue("selfSelectionAvailable").jsonPrimitive.boolean)

            // 실행: B3를 선택한다.
            val result = client.post("$root/self-selection") {
                bearerAuth(token())
                contentType(ContentType.Application.Json)
                setBody("""{"band":"B3","idempotencyKey":"opened-skip"}""")
            }

            // 검증: 선택은 성공하고 이전 시험에는 더 이상 진입할 수 없다.
            assertEquals(HttpStatusCode.OK, result.status)
            val prior = client.get("$root/sessions/${active.id}") { bearerAuth(token()) }
            assertEquals(HttpStatusCode.OK, prior.status)
            assertEquals("ABANDONED", Json.parseToJsonElement(prior.bodyAsText()).jsonObject
                .getValue("status").jsonPrimitive.content)
            assertEquals(HttpStatusCode.Conflict, client.get("$root/sessions/${active.id}/current-item") {
                bearerAuth(token())
            }.status)
        }
    }

    /** 인증된 클라이언트가 세션을 열고 문항을 받은 뒤 답을 제출할 수 있으며, 활성 문항 JSON에 내부 정답 자료가 없음을 확인한다. */
    @Test
    fun `start current answer의 외부 body 계약과 정답 비노출을 확인한다`() {
        app { work ->
            val start = client.post("$root/sessions") {
                bearerAuth(token()); contentType(ContentType.Application.Json); setBody(
                """{"type":"INITIAL","idempotencyKey":"http-start"}""",
            )
            }
            assertEquals(HttpStatusCode.OK, start.status)
            val id = Json.parseToJsonElement(start.bodyAsText()).jsonObject.getValue("sessionId").jsonPrimitive.long

            // 시작 응답의 ID로 다음 요청을 연결한다. 실제 현재 문항 응답의 공개 필드를 검사한다.
            val current = client.get("$root/sessions/$id/current-item") { bearerAuth(token()) }
            assertEquals(HttpStatusCode.OK, current.status)
            val body = Json.parseToJsonElement(current.bodyAsText()).jsonObject
            assertFalse("internalAnswerKey" in body);
            assertFalse("referencePayload" in body);
            assertFalse(
                "correctOptionKey" in body,
            )

            // 같은 공개 문항 ID로 제출한 뒤 저장된 진행 번호가 한 단계 전진했는지 확인한다.
            val item = body.getValue("itemId").jsonPrimitive.long
            val result = client.post("$root/sessions/$id/items/$item/answers") {
                bearerAuth(token()); contentType(
                ContentType.Application.Json,
            ); setBody("""{"selectedOptionKey":"A","idempotencyKey":"answer"}""")
            }
            assertEquals(HttpStatusCode.OK, result.status); assertEquals(
            2, work.repo.session(id)?.currentQuestionNumber,
        )
        }
    }

    /** 다른 사용자의 세션 조회와 본인 미완료 결과 조회가 모두 404로 처리되는지 확인한다. */
    @Test
    fun `다른 사용자의 세션과 미완료 결과는 404다`() {
        app { work ->
            val session = LevelSessionService(work, TestLevelContext()).start(123, null, "owned")
            assertEquals(
                HttpStatusCode.NotFound, client.get("$root/sessions/${session.id}") { bearerAuth(token(456)) }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("$root/sessions/${session.id}/result") { bearerAuth(token()) }.status,
            )
        }
    }

    /** 세션 시작 JSON의 정의되지 않은 사용자 필드는 400, 유효한 예약 정보가 없는 음성 업로드는 404인지 확인한다. */
    @Test
    fun `알 수 없는 JSON 필드와 잘못된 업로드 capability를 거부한다`() {
        app { _ ->
            val r = client.post("$root/sessions") {
                bearerAuth(token()); contentType(ContentType.Application.Json); setBody(
                """{"type":"INITIAL","idempotencyKey":"x","userId":456}""",
            )
            }

            // 등록된 사용자로 보낸 JSON 거절과 음성 capability 거절을 각 경로의 상태 코드로 대조한다.
            assertEquals(HttpStatusCode.BadRequest, r.status)
            assertEquals(
                HttpStatusCode.NotFound,
                client.put("$root/audio-uploads/missing?token=wrong") {
                    contentType(
                        ContentType.parse("audio/wav"),
                    ); setBody(LevelFixtures.wav)
                }.status,
            )
        }
    }
}
