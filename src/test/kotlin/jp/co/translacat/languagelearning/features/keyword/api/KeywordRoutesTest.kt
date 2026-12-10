package jp.co.translacat.languagelearning.features.keyword.api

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
import jp.co.translacat.languagelearning.features.keyword.application.DefaultKeywordOperations
import jp.co.translacat.languagelearning.features.keyword.application.KeywordLearningDate
import jp.co.translacat.languagelearning.features.keyword.application.KeywordLearningFacts
import jp.co.translacat.languagelearning.shared.security.InternalApiSettings
import jp.co.translacat.languagelearning.support.MemoryKeywordUnitOfWork
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.LocalDate
import java.util.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeywordRoutesTest {
    private var serverStarted = false
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val settings = InternalApiSettings(enabled = true, secretBase64 = Base64.getEncoder().encodeToString(key))
    private val path = "/internal/v1/language-learning/keywords"
    private val adminPath = "/internal/v1/admin/language-learning/system-keywords"

    /** 키워드 테스트에서 사용자의 역할·발급 시각·수명 및 옛 학습 시작 클레임을 제어하는 합성 JWT를 서명한다. */
    private fun token(
        user: Long = 123,
        admin: Boolean = false,
        started: Boolean? = null,
        use: String = "ll-keywords",
        issued: Long = 0,
        ttl: Long = 60,
        signingKey: ByteArray = key,
        wrongType: Boolean = false,
    ): String {
        val now = Instant.now().plusSeconds(issued)
        val builder =
            JWT.create().withIssuer("translacat-be").withAudience("translacat-ll").withSubject(user.toString())
                .withClaim("service", "translacat-be").withClaim("tokenUse", use)
                .withArrayClaim("roles", arrayOf(if (admin) "ADMIN" else "USER"))
                .withIssuedAt(Date.from(now)).withExpiresAt(Date.from(now.plusSeconds(ttl)))

        // 서명 전에 옛 클레임을 생략하거나 값을 바꿔 서버의 학습 사실 조회와 독립적인지 비교할 수 있게 한다.
        if (started != null) builder.withClaim("keywordLearningStarted", started)
        if (wrongType) builder.withClaim("keywordLearningStarted", "false")
        return builder.sign(Algorithm.HMAC256(signingKey))
    }

    /** 실제 Ktor 인증·직렬화·라우팅을 설정한다. 학습일과 시작 사실은 테스트에서 설정하며 저장은 메모리 대역이다. */
    private fun configureTestApplication(app: io.ktor.server.application.Application, db: MemoryKeywordUnitOfWork) {
        app.configureSerialization()
        app.configureStatusPages()
        app.configureInternalAuthentication(settings)

        // 공유 플러그인 뒤에 실제 정책을 연결하고 날짜와 시작 사실만 고정해 환경에 의존하지 않게 한다.
        app.routing {
            keywordRoutes(
                DefaultKeywordOperations(db, KeywordLearningDate { LocalDate.of(2026, 9, 24) }),
                KeywordLearningFacts { serverStarted },
            )
        }
    }

    /** 키워드 인증 없이 호출하거나 다른 용도·서명의 토큰을 사용하면 저장소에 도달하지 않는지 확인한다. */
    @Test
    fun `토큰이 없거나 기존 Settings 용도면 키워드에 접근할 수 없다`() {
        testApplication {
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            application { configureTestApplication(this, db) }

            // 인증 헤더 누락부터 확인한 뒤 Settings 용도와 서명 실패를 같은 경로에서 비교한다.
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            for (t in listOf(
                token(use = "ll-internal"),
                token(use = "ll-settings-service"),
                token(signingKey = ByteArray(32) { 99 }),
            )) {
                assertEquals(HttpStatusCode.Unauthorized, client.get(path) { bearerAuth(t) }.status)
            }

            // 거부된 읽기 요청으로 learner가 생성되면 인증이 업무 호출보다 늦은 것이다.
            assertTrue(db.learnerIds.isEmpty())
        }
    }

    /** 만료 및 최대 수명 위반이 올바른 용도와 서명으로도 거부되는지 확인한다. */
    @Test
    fun `만료되거나 지나치게 긴 키워드 토큰은 거부한다`() {
        testApplication {
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            application { configureTestApplication(this, db) }

            // 먼저 만료된 토큰, 이어 유효기간이 한도를 넘는 토큰으로 시간 클레임의 두 경계를 확인한다.
            for (t in listOf(token(issued = -300), token(ttl = 121))) {
                assertEquals(HttpStatusCode.Unauthorized, client.get(path) { bearerAuth(t) }.status)
            }
            assertTrue(db.learnerIds.isEmpty())
        }
    }

    /** 인증 주체와 서버 학습 사실이 오래된 claim과 사용자 지정 query·헤더보다 우선하는지 확인한다. */
    @Test
    fun `외부 started 주장과 사용자 ID는 LL의 시작 사실과 인증 주체를 바꾸지 못한다`() {
        testApplication {
            // 준비: 학습 시작 사실은 토큰 밖의 LL 조회에서 제공한다.
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            serverStarted = true
            application { configureTestApplication(this, db) }

            // 실행: 반대 값의 옛 클레임과 헤더를 주어도 LL 사실을 따른다.
            val response = client.post("$path/custom?userId=999&hasStartedLearning=false") {
                bearerAuth(token(started = false));
                header("X-User-Id", "999");
                header("X-Learning-Started", "false")
                contentType(ContentType.Application.Json);
                setBody("""{"text":"IT","type":"TOPIC"}""")
            }

            // 검증: 인증된 사용자에게만 다음 날 예약값이 저장된다.
            assertEquals(HttpStatusCode.Created, response.status)
            val row = db.customRows.values.single()
            assertEquals(123L, row.userId);
            assertEquals(LocalDate.of(2026, 9, 25), row.pendingEffectiveDate)
        }
    }

    /** 기존 시작 클레임이 필요하지 않고 시작 사실이 없는 사용자는 바로 키워드를 활성화하는지 확인한다. */
    @Test
    fun `BE 토큰에 학습 사실이 없어도 동작하고 옛 true 클레임은 시작으로 간주하지 않는다`() {
        testApplication {
            // 시작 조회가 false인 환경을 만들어 토큰의 주장만 true로 바꿀 수 있게 한다.
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            application { configureTestApplication(this, db) }

            // 클레임 없는 조회를 먼저 확인하고, 옛 true 클레임을 붙여 키워드를 만든다.
            assertEquals(HttpStatusCode.OK, client.get(path) { bearerAuth(token()) }.status)
            val response = client.post("$path/custom") {
                bearerAuth(token(started = true))
                contentType(ContentType.Application.Json)
                setBody("""{"text":"Synthetic","type":"TOPIC"}""")
            }

            // 검증: LL에 시작 이력이 없으므로 즉시 활성화하며 옛 BE 주장은 무시한다.
            assertEquals(HttpStatusCode.Created, response.status)
            assertTrue(db.customRows.values.single().active)
            assertEquals(null, db.customRows.values.single().pendingEffectiveDate)
        }
    }

    /** 인증된 일반 사용자가 시스템 카탈로그를 생성하면 403으로 거부하고 저장하지 않는지 확인한다. */
    @Test
    fun `일반 사용자에게 관리자 쓰기를 허용하지 않는다`() {
        testApplication {
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            application { configureTestApplication(this, db) }

            // 유효한 본문으로 요청해 거부가 필드 검증이 아니라 관리자 권한 검사에서 일어나는지 확인한다.
            assertEquals(
                HttpStatusCode.Forbidden,
                client.post(adminPath) {
                    bearerAuth(token());
                    contentType(ContentType.Application.Json);
                    setBody(
                        """{"text":"IT","type":"TOPIC"}""",
                    )
                }.status,
            )
            assertTrue(db.systemRows.isEmpty())
        }
    }

    /** 키워드 생성 응답의 13개 항목과 실제 생성 ID의 수정·조회·논리 삭제 수명 주기를 확인한다. */
    @Test
    fun `커스텀 생성 조회 수정 삭제가 기존 응답 13개 필드를 유지한다`() {
        testApplication {
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            application { configureTestApplication(this, db) }

            // 생성이 성공한 뒤 서버 응답의 ID를 다음 요청들에 사용한다.
            val created = client.post("$path/custom") {
                bearerAuth(token()); contentType(ContentType.Application.Json); setBody(
                """{"text":"IT","type":"TOPIC"}""",
            )
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val json = Json.parseToJsonElement(created.bodyAsText()).jsonObject
            assertEquals(13, json.size); assertEquals(JsonNull, json["pendingEffectiveDate"])

            // 생성 응답 계약을 확인한 뒤 같은 항목에 부분 변경을 보내고 목록에서 반영을 읽는다.
            val id = json.getValue("id").jsonPrimitive.long
            assertEquals(
                HttpStatusCode.OK,
                client.patch("$path/custom/$id") {
                    bearerAuth(token()); contentType(ContentType.Application.Json); setBody("""{"text":"Business"}""")
                }.status,
            )
            val list = Json.parseToJsonElement(client.get(path) { bearerAuth(token()) }.bodyAsText()).jsonObject
            assertEquals(
                "Business",
                list.getValue("customKeywords").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content,
            )

            // 삭제 이후에는 행을 다시 찾아 물리 삭제가 아닌 비활성화를 확인한다.
            assertEquals(HttpStatusCode.OK, client.delete("$path/custom/$id") { bearerAuth(token()) }.status)
            assertEquals(false, db.customRows.getValue(id).active)
        }
    }

    /** 깨진 JSON·필수 타입 누락·알 수 없는 enum과 필드가 모두 400이며 생성 상태가 깨끗한지 확인한다. */
    @Test
    fun `잘못된 JSON 유형 미지정 유형 알 수 없는 필드를 거부한다`() {
        testApplication {
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            application { configureTestApplication(this, db) }

            // 인증은 유지하고 JSON 구조·필수 필드·업무 타입·외부 소유자 필드만 바꿔 본다.
            for (body in listOf(
                "{",
                "[]",
                """{"text":"IT"}""",
                """{"text":"IT","type":"OTHER"}""",
                """{"text":"IT","type":"TOPIC","userId":999}""",
            )) {
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("$path/custom") {
                        bearerAuth(token());
                        contentType(ContentType.Application.Json);
                        setBody(body)
                    }.status,
                )
            }
            assertTrue(db.customRows.isEmpty())
        }
    }

    /** 이미 학습을 시작한 사용자의 새 키워드는 적용일 후보부터 보이며 날짜 누락은 오류인지 확인한다. */
    @Test
    fun `후보 응답은 예약값이 아닌 오늘의 활성값이며 날짜는 필수다`() {
        testApplication {
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            serverStarted = true
            application { configureTestApplication(this, db) }

            // 먼저 내일 적용되는 키워드를 만든 다음 필수 날짜와 전후 학습일을 직접 요청한다.
            client.post("$path/custom") {
                bearerAuth(token(started = true)); contentType(ContentType.Application.Json); setBody(
                """{"text":"IT","type":"TOPIC"}""",
            )
            }
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("$path/candidates") { bearerAuth(token(started = true)) }.status,
            )

            // 오늘은 예약을 후보에서 제외하고 다음 학습일에만 동일한 항목을 노출해야 한다.
            val current = client.get("$path/candidates?learningDate=2026-09-24") { bearerAuth(token(started = true)) }
            assertTrue(
                Json.parseToJsonElement(current.bodyAsText()).jsonObject.getValue("candidates").jsonArray.isEmpty(),
            )
            val next = client.get("$path/candidates?learningDate=2026-09-25") { bearerAuth(token(started = true)) }
            assertEquals(1, Json.parseToJsonElement(next.bodyAsText()).jsonObject.getValue("candidates").jsonArray.size)
        }
    }

    /** 관리자가 만든 시스템 키워드 ID로 일반 사용자가 선택하고 저장된 참조가 일치하는지 확인한다. */
    @Test
    fun `관리자 카탈로그 생성과 시스템 선택은 동일 ID를 사용한다`() {
        testApplication {
            environment { config = MapApplicationConfig() }
            val db = MemoryKeywordUnitOfWork()
            application { configureTestApplication(this, db) }

            // 관리자 생성의 결과에서 ID를 읽어 정확히 그 카탈로그 행에 일반 사용자 선택을 건다.
            val created = client.post(adminPath) {
                bearerAuth(
                    token(
                        user = 900,
                        admin = true,
                    ),
                ); contentType(ContentType.Application.Json); setBody("""{"text":"IT","type":"TOPIC"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val id = Json.parseToJsonElement(created.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.long
            assertEquals(
                HttpStatusCode.OK,
                client.put("$path/system/$id/selection") {
                    bearerAuth(token()); contentType(ContentType.Application.Json); setBody("""{"selected":true}""")
                }.status,
            )

            // 선택은 실제 생성 ID를 가리키며 경로 ID가 숫자가 아닌 별도 요청은 입력 오류로 끝난다.
            assertEquals(id, db.selectionRows.values.single().systemKeywordId)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.delete("$path/custom/not-a-number") { bearerAuth(token()) }.status,
            )
        }
    }
}
