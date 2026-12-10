package jp.co.translacat.languagelearning.features.settings.api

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
import jp.co.translacat.languagelearning.features.settings.application.SettingsOperations
import jp.co.translacat.languagelearning.features.settings.application.model.UserSettingsResult
import jp.co.translacat.languagelearning.features.settings.domain.model.AdminSettings
import jp.co.translacat.languagelearning.features.settings.domain.model.AdminSettingsChange
import jp.co.translacat.languagelearning.features.settings.domain.model.UserSettingsChange
import jp.co.translacat.languagelearning.module
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.shared.security.InternalApiSettings
import kotlinx.serialization.json.*
import java.time.Instant
import java.util.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import jp.co.translacat.languagelearning.support.SettingsFixtures as F

/** DB 없이 실제 Ktor 인증·직렬화·오류 경계와 업무 포트의 호출 여부를 검증한다. */
class SettingsRoutesTest {
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val settings = InternalApiSettings(enabled = true, secretBase64 = Base64.getEncoder().encodeToString(key))
    private val userPath = "/internal/v1/language-learning/settings"
    private val adminPath = "/internal/v1/admin/language-learning/settings"

    @Test
    fun `인증이 없으면 업무 서비스를 호출하지 않는다`() = app { ops ->
        assertEquals(HttpStatusCode.Unauthorized, client.get(userPath).status); assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun `서명이 잘못되면 거부한다`() = app { ops ->
        val response = client.get(userPath) { bearerAuth(token(key = ByteArray(32) { 99 })) }
        assertEquals(HttpStatusCode.Unauthorized, response.status); assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun `발급자 audience 서비스 용도가 다르면 거부한다`() = app { ops ->
        for (t in listOf(
            token(issuer = "other"), token(audience = "web"), token(service = "other"), token(use = "login"),
        )) {
            assertEquals(HttpStatusCode.Unauthorized, client.get(userPath) { bearerAuth(t) }.status)
        }
        assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun `만료 토큰과 과도한 유효기간은 거부한다`() = app { ops ->
        for (t in listOf(token(issued = -180, ttl = 60), token(ttl = 121), token(issued = 20, ttl = 60))) {
            assertEquals(HttpStatusCode.Unauthorized, client.get(userPath) { bearerAuth(t) }.status)
        }
        assertTrue(ops.calls.isEmpty())
    }

    /** 내부 JWT의 서명이 유효해도 필수 클레임이 없거나 허용 형식에 맞지 않으면 업무 호출 전에 거절하는지 확인한다. */
    @Test
    fun `iat exp sub 역할은 필수이며 타입도 검증한다`() = app { ops ->
        // 다른 조건을 고정한 토큰에서 iat·exp·주체·역할 중 하나씩 바꾸면 실패 원인을 격리할 수 있다.
        for (t in listOf(
            token(includeIssued = false),
            token(includeExpires = false),
            token(subject = "0"),
            token(subject = "abc"),
            token(roles = emptyList()),
            token(roles = listOf("ROOT")),
        )) {
            assertEquals(HttpStatusCode.Unauthorized, client.get(userPath) { bearerAuth(t) }.status)
        }

        // 인증 오류가 컨트롤러보다 먼저 발생해 업무 포트에는 아무 호출도 남기지 않아야 한다.
        assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun `사용자 ID 헤더와 query는 JWT 주체를 바꾸지 못한다`() = app { ops ->
        val response = client.get("$userPath?userId=999") {
            bearerAuth(token(subject = "123")); header("X-User-Id", "999"); header(
            "X-User-Role", "ADMIN",
        )
        }
        assertEquals(HttpStatusCode.OK, response.status); assertEquals(listOf("get:123"), ops.calls)
    }

    /** 미설정 사용자의 조회 응답이 두 설명 언어 필드와 명시적 null을 포함한 기존 HTTP 계약을 유지하는지 확인한다. */
    @Test
    fun `조회 body는 기존 23개 필드와 설명 언어 두 필드 및 null을 유지한다`() = app { _ ->
        // 실제 Ktor JSON 직렬화를 거쳐 nullable 기본 필드가 전송되는지 본다.
        val response = client.get(userPath) { bearerAuth(token()) }

        // 성공 응답을 확인한 뒤 필드 수와 null을 읽고 사용자 식별자·외부 래퍼의 누출도 검사한다.
        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(25, body.size); assertEquals(JsonNull, body["pendingEffectiveDate"])
        assertEquals(JsonNull, body["feedbackLanguage"])
        assertEquals(JsonNull, body["pendingFeedbackLanguage"])
        assertEquals(JsonNull, body["originLanguage"]); assertEquals(
        false, body.getValue("configured").jsonPrimitive.boolean,
    )
        assertEquals(5, body.getValue("dailySentenceCount").jsonPrimitive.int)
        assertFalse("userId" in body); assertFalse("resultCode" in body)
    }

    @Test
    fun `정상 PATCH는 검증된 주체와 요청 값을 전달한다`() = app { ops ->
        val response = client.patch(userPath) {
            bearerAuth(token(subject = "456")); contentType(ContentType.Application.Json)
            setBody("""{"originLanguage":"ko","learningLanguage":"ja","feedbackLanguage":"en","dailySentenceCount":7}""")
        }
        assertEquals(HttpStatusCode.OK, response.status); assertEquals(listOf("update:456"), ops.calls)
        assertEquals(7, ops.lastChange?.dailySentenceCount)
        assertEquals("en", ops.lastChange?.feedbackLanguage)
    }

    @Test
    fun `명시적 null과 누락은 미변경 요청으로 전달한다`() = app { ops ->
        val response =
            client.patch(userPath) {
                bearerAuth(token()); contentType(ContentType.Application.Json); setBody(
                """{"dailySentenceCount":null,"feedbackLanguage":null}""",
            )
            }
        assertEquals(HttpStatusCode.OK, response.status); assertEquals(UserSettingsChange(), ops.lastChange)
    }

    /** 정상 인증 아래에서도 역직렬화 불가 요청이 HTTP 400으로 끝나고 서비스에 전달되지 않는지 검사한다. */
    @Test
    fun `알 수 없는 필드와 잘못된 숫자 또는 JSON은 400이다`() = app { ops ->
        // 사용자가 직접 보낸 ID, 숫자 범위·타입, 깨진 JSON과 배열 루트를 각각 시험한다.
        for (body in listOf(
            """{"userId":999}""",
            """{"dailySentenceCount":"bad"}""",
            """{"dailySentenceCount":999999999999}""",
            "{",
            "[]",
        )) {
            val response = client.patch(userPath) {
                bearerAuth(token());
                contentType(ContentType.Application.Json);
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
        }
        assertTrue(ops.calls.isEmpty())
    }

    /** 요청 계층이 지원하지 않는 과제를 거부하고 null은 정책 유효성 검증에 넘기는지 비교한다. */
    @Test
    fun `Task null 원소는 정책으로 전달하고 알 수 없는 enum은 400이다`() = app { ops ->
        // 알 수 없는 과제 이름은 업무 포트가 호출되기 전에 거부되어야 한다.
        val bad =
            client.patch(userPath) {
                bearerAuth(token());
                contentType(ContentType.Application.Json);
                setBody(
                    """{"defaultListeningTaskTypes":["UNKNOWN"]}""",
                )
            }
        assertEquals(HttpStatusCode.BadRequest, bad.status); assertTrue(ops.calls.isEmpty())

        // null은 호출자가 제공한 목록 항목으로 보존하고 다음 계층이 해석할 수 있게 한다.
        val input =
            client.patch(userPath) {
                bearerAuth(token());
                contentType(ContentType.Application.Json);
                setBody(
                    """{"defaultListeningTaskTypes":[null]}""",
                )
            }
        assertEquals(HttpStatusCode.OK, input.status);
        assertEquals(
            listOf(null),
            ops.lastChange?.defaultListeningTaskTypes,
        )
    }

    /** 관리자 설정 조회와 수정이 일반 사용자에게 403을 반환하고 서비스에 도달하지 않는지 확인한다. */
    @Test
    fun `일반 사용자에게 관리자 API를 노출하지 않는다`() = app { ops ->
        assertEquals(HttpStatusCode.Forbidden, client.get(adminPath) { bearerAuth(token()) }.status)

        // 일부러 잘못된 본문을 보내 권한 검사가 역직렬화 오류보다 먼저 발생하는지도 확인한다.
        assertEquals(
            HttpStatusCode.Forbidden,
            client.patch(adminPath) {
                bearerAuth(token()); contentType(ContentType.Application.Json); setBody(
                "{",
            )
            }.status,
        )
        assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun `관리자 조회는 30개 기존 필드를 반환한다`() = app { ops ->
        val response = client.get(adminPath) { bearerAuth(token(roles = listOf("ADMIN"))) }
        assertEquals(HttpStatusCode.OK, response.status); assertEquals(listOf("admin-get"), ops.calls)
        assertEquals(30, Json.parseToJsonElement(response.bodyAsText()).jsonObject.size)
    }

    @Test
    fun `관리자 PATCH의 감사 주체는 토큰에서만 가져온다`() = app { ops ->
        val response = client.patch(adminPath) {
            bearerAuth(
                token(
                    subject = "987", roles = listOf("ADMIN"),
                ),
            ); contentType(ContentType.Application.Json); setBody("""{"dailyKeywordMaxCount":8}""")
        }
        assertEquals(HttpStatusCode.OK, response.status); assertEquals(listOf("admin-update:987"), ops.calls)
    }

    @Test
    fun `업무 오류는 원본 코드와 안전한 메시지를 반환한다`() = app { ops ->
        ops.failure = LearningBusinessException("LANGUAGE_LEARNING_SETTING_INVALID", "검증 오류")
        val response = client.get(userPath) { bearerAuth(token()) }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            "LANGUAGE_LEARNING_SETTING_INVALID",
            Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content,
        )
    }

    @Test
    fun `SQL과 내부 예외 원문은 응답에 노출하지 않는다`() = app { ops ->
        ops.failure = IllegalStateException("jdbc:mysql://secret.internal password=DO_NOT_LEAK")
        val response = client.get(userPath) { bearerAuth(token()) }
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertFalse(response.bodyAsText().contains("DO_NOT_LEAK")); assertFalse(response.bodyAsText().contains("jdbc:"))
    }

    @Test
    fun `외부 BE 경로를 인증 없는 별칭으로 만들지 않는다`() = app { ops ->
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/language-learning/settings").status)
        assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun `internalApi 비활성 상태에서 기존 health는 정상이고 Settings는 미등록이다`() = testApplication {
        environment { config = MapApplicationConfig("database.enabled" to "false", "internalApi.enabled" to "false") }
        application { module() }
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
        assertEquals(HttpStatusCode.NotFound, client.get(userPath) { bearerAuth(token()) }.status)
    }

    /** 테스트별로 클레임·유효기간·서명을 변경한 JWT를 만든다. 시간 오프셋과 ttl은 초 단위다. */
    private fun token(
        subject: String = "123",
        roles: List<String> = listOf("USER"),
        issuer: String = "translacat-be",
        audience: String = "translacat-ll",
        service: String = "translacat-be",
        use: String = "ll-internal",
        key: ByteArray = this.key,
        issued: Long = 0,
        ttl: Long = 60,
        includeIssued: Boolean = true,
        includeExpires: Boolean = true,
    ): String {
        val now = Instant.now().plusSeconds(issued)
        val builder = JWT.create()
            .withIssuer(issuer)
            .withAudience(audience)
            .withSubject(subject)
            .withArrayClaim("roles", roles.toTypedArray())
            .withClaim("service", service)
            .withClaim("tokenUse", use)

        // 필수 클레임 검사를 위해 정상 서명을 유지한 채 iat 또는 exp만 빼는 경우를 허용한다.
        if (includeIssued) builder.withIssuedAt(Date.from(now))
        if (includeExpires) builder.withExpiresAt(Date.from(now.plusSeconds(ttl)))
        return builder.sign(Algorithm.HMAC256(key))
    }

    /** 실제 인증·직렬화·오류 처리 플러그인과 기록용 설정 포트를 묶어 HTTP 콜백에 제공한다. DB는 필요 없다. */
    private fun app(block: suspend ApplicationTestBuilder.(FakeOperations) -> Unit) = testApplication {
        environment { config = MapApplicationConfig() }
        val ops = FakeOperations()
        application {
            configureSerialization();
            configureStatusPages();
            configureInternalAuthentication(settings);
            routing {
                settingsRoutes(
                    ops,
                )
            }
        }

        // 플러그인과 경로를 등록한 뒤 검증에 같은 대역을 제공해 인증 실패 시 포트 미호출을 검사한다.
        block(ops)
    }

    private class FakeOperations : SettingsOperations {
        val calls = mutableListOf<String>();
        var lastChange: UserSettingsChange? = null;
        var failure: Throwable? = null
        override suspend fun getUser(userId: Long): UserSettingsResult {
            calls += "get:$userId"; failure?.let { throw it }; return UserSettingsResult(F.user(userId), F.policy())
        }

        override suspend fun updateUser(userId: Long, change: UserSettingsChange): UserSettingsResult {
            calls += "update:$userId"; lastChange = change; return UserSettingsResult(F.user(userId), F.policy())
        }

        override suspend fun getAdmin(): AdminSettings {
            calls += "admin-get"; return F.admin()
        }

        override suspend fun updateAdmin(adminUserId: Long, change: AdminSettingsChange): AdminSettings {
            calls += "admin-update:$adminUserId"; return F.admin()
        }
    }
}
