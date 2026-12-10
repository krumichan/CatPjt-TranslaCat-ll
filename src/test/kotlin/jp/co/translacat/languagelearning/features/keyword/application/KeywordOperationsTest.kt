package jp.co.translacat.languagelearning.features.keyword.application

import jp.co.translacat.languagelearning.features.keyword.domain.model.KeywordChange
import jp.co.translacat.languagelearning.features.keyword.domain.model.KeywordList
import jp.co.translacat.languagelearning.features.keyword.domain.model.KeywordType
import jp.co.translacat.languagelearning.features.keyword.domain.model.SystemKeywordLocale
import jp.co.translacat.languagelearning.features.settings.domain.model.ConfiguredLanguagePair
import jp.co.translacat.languagelearning.shared.error.LearningBusinessException
import jp.co.translacat.languagelearning.support.MemoryKeywordUnitOfWork
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import kotlin.test.*

class KeywordOperationsTest {
    private val today = LocalDate.of(2026, 9, 24)
    private val db = MemoryKeywordUnitOfWork()
    private var date = today
    private val service = DefaultKeywordOperations(db, KeywordLearningDate { date })
    private fun topic(text: String = "IT") = KeywordChange(text = text, type = KeywordType.TOPIC)

    /** 같은 사용자가 learning으로 다시 읽으면 최신 활성 언어쌍을 조회하고 명시적 UI 언어는 그대로 사용하는지 확인한다. */
    @Test
    fun `learning 목록은 활성 사용자 언어쌍을 조회하고 UI 선택은 그대로 유지한다`() = runBlocking {
        // 준비: 동일 사용자의 학습 언어가 바뀌어도 이전 호출의 일본어 표시를 캐시하지 않는다.
        val keyword = service.createSystem(900, topic()).id
        db.localeRows += listOf(
            SystemKeywordLocale(keyword, "ko-KR", "정보 기술"),
            SystemKeywordLocale(keyword, "ja-JP", "情報技術"),
            SystemKeywordLocale(keyword, "en-US", "Technology")
        )
        var language = "en"
        var reads = 0
        val localizedService = DefaultKeywordOperations(db, KeywordLearningDate { date }) { userId ->
            assertEquals(123L, userId)
            reads++
            ConfiguredLanguagePair("ko", language)
        }

        // 같은 사용자로 영어 조회 후 학습 언어를 일본어로 바꾸고, 마지막에는 한국어 UI를 명시한다.
        val english = localizedService.list(123, false, "learning").systemKeywords.single()
        language = "ja"
        val japanese = localizedService.list(123, false, "learning").systemKeywords.single()
        val koreanUi = localizedService.list(123, false, "ko").systemKeywords.single()

        // 검증: 설정 조회는 혼합 표시에서만 수행하고 새 예약값을 임의로 반영하지 않는다.
        assertEquals("Technology", english.displayName)
        assertEquals("정보 기술", english.secondaryDisplayName)
        assertEquals("情報技術", japanese.displayName)
        assertEquals("정보 기술", koreanUi.displayName)
        assertEquals(2, reads)
    }

    @Test
    fun `빈 카탈로그와 개인 목록을 안전하게 반환한다`() {
        runBlocking {
            assertEquals(KeywordList(emptyList(), emptyList()), service.list(123, false, "ko"))
            assertTrue(service.candidates(123, false, today).isEmpty())
        }
    }

    @Test
    fun `처음 학습하기 전에는 커스텀 키워드가 즉시 활성화된다`() {
        runBlocking {
            val created = service.createCustom(123, false, topic())
            assertTrue(created.active); assertTrue(created.selected); assertNull(created.pendingEffectiveDate)
            assertEquals("it", created.canonicalKey)
            assertEquals(listOf("IT"), service.candidates(123, false, today).map { it.text })
        }
    }

    @Test
    fun `학습 시작 후 새 커스텀 키워드는 다음 날 후보가 된다`() {
        runBlocking {
            val created = service.createCustom(123, true, topic())
            assertTrue(created.active) // 화면은 예약 의도를 표시한다.
            assertEquals(today.plusDays(1), created.pendingEffectiveDate)
            assertFalse(db.customRows.getValue(created.id).active)
            assertTrue(service.candidates(123, true, today).isEmpty())
            assertEquals(1, service.candidates(123, true, today.plusDays(1)).size)
        }
    }

    @Test
    fun `미학습자의 GET은 미래 예약도 즉시 승격한다`() {
        runBlocking {
            val created = service.createCustom(123, true, topic())
            service.list(123, false, "ko")
            val stored = db.customRows.getValue(created.id)
            assertTrue(stored.active); assertNull(stored.pendingEffectiveDate)
            assertEquals(today.plusDays(1), stored.availableFrom)
        }
    }

    @Test
    fun `커스텀 수정 화면과 오늘 문제 생성의 텍스트를 분리한다`() {
        runBlocking {
            val id = service.createCustom(123, false, topic()).id
            val view = service.updateCustom(123, true, id, KeywordChange(text = "Business"))
            assertEquals("Business", view.text)
            assertEquals("IT", service.candidates(123, true, today).single().text)
            assertEquals("Business", service.candidates(123, true, today.plusDays(1)).single().text)
            assertEquals("it", view.canonicalKey)
        }
    }

    /** 학습을 시작한 사용자의 부분 변경에서 부모 연결 해제는 화면에 먼저 보이고 적용일에는 저장 활성값에도 반영되는지 확인한다. */
    @Test
    fun `수정에서 생략된 부모는 원본대로 연결을 해제한다`() {
        runBlocking {
            // 먼저 기존 부모가 있는 어휘를 만들어야 partial PATCH의 부모 생략을 비교할 수 있다.
            val parent = service.createSystem(900, topic())
            val id = service.createCustom(
                123, false, KeywordChange(text = "deploy", type = KeywordType.VOCABULARY, parentKeywordId = parent.id),
            ).id

            // 예약 뷰에는 즉시 해제를 표시하지만 적용 전까지는 이전 부모를 저장값에 유지한다.
            val view = service.updateCustom(123, true, id, KeywordChange(text = "release"))
            assertNull(view.parentKeywordId)
            assertEquals(parent.id, db.customRows.getValue(id).parentSystemKeywordId)

            // 적용일에 다시 읽어 예약된 부모 해제가 활성 행에도 반영되는지 확인한다.
            date = today.plusDays(1)
            service.list(123, true, "ko")
            assertNull(db.customRows.getValue(id).parentSystemKeywordId)
        }
    }

    /** 키워드 ID가 존재해도 다른 사용자의 수정·삭제는 실패하고 원래 소유자의 행은 그대로인지 확인한다. */
    @Test
    fun `다른 사용자의 커스텀 키워드를 변경하거나 비활성화할 수 없다`() {
        runBlocking {
            val id = service.createCustom(123, false, topic()).id

            // 소유자가 다른 경우 수정으로 존재를 확인할 수 없어야 하며 삭제도 같은 경계를 지나야 한다.
            assertEquals(
                "KEYWORD_NOT_FOUND",
                assertFailsWith<LearningBusinessException> {
                    service.updateCustom(456, false, id, topic("Other"))
                }.code,
            )
            assertFailsWith<LearningBusinessException> { service.deleteCustom(456, false, id) }
            assertEquals("IT", db.customRows.getValue(id).text)
        }
    }

    /** 같은 사용자의 예약 텍스트와 정규화 후 충돌하는 새 키워드는 거부하며 다른 사용자의 별도 생성은 허용하는지 확인한다. */
    @Test
    fun `중복은 비활성 및 예약된 텍스트까지 검사하고 사용자별로 구분한다`() {
        runBlocking {
            val id = service.createCustom(123, false, topic()).id
            service.updateCustom(123, true, id, KeywordChange(text = "New"))

            // 전각 표기로도 자신의 예약된 키워드가 중복 검사를 우회할 수 없어야 한다.
            assertEquals(
                "KEYWORD_DUPLICATED",
                assertFailsWith<LearningBusinessException> { service.createCustom(123, true, topic("Ｎｅｗ")) }.code,
            )

            // 같은 정규화 값이라도 소유자가 다르면 서로의 개인 키워드를 막지 않아야 한다.
            service.createCustom(456, false, topic("New"))
            assertEquals(2, db.customRows.size)
        }
    }

    /** 텍스트 수정 예약 직후의 삭제가 기존 활성 텍스트를 기준으로 비활성화 예약을 만들고 행을 보존하는지 확인한다. */
    @Test
    fun `삭제는 물리 삭제가 아닌 활성값 기준 예약 비활성화다`() {
        runBlocking {
            val id = service.createCustom(123, false, topic()).id
            service.updateCustom(123, true, id, KeywordChange(text = "New"))

            // 수정 예약 다음에 삭제를 요청해 마지막 예약과 원래 활성값 중 무엇이 기준인지 확인한다.
            service.deleteCustom(123, true, id)
            val row = db.customRows.getValue(id)
            assertTrue(row.active);
            assertFalse(row.desiredActive);
            assertEquals("IT", row.desiredText)

            // 오늘 후보에는 남고 적용일 후보에서는 빠져야 하며 저장 행은 계속 존재한다.
            assertEquals(1, service.candidates(123, true, today).size)
            assertTrue(service.candidates(123, true, today.plusDays(1)).isEmpty())
            assertEquals(1, db.customRows.size)
        }
    }

    /** 동일 사용자와 시스템 키워드의 선택 해제가 기존 행과 최초 가용일을 유지하며 적용일에 반영되는지 확인한다. */
    @Test
    fun `시스템 선택은 사용자당 한 행이며 최초 availableFrom은 유지한다`() {
        runBlocking {
            val keyword = service.createSystem(900, topic())
            service.selectSystem(123, false, keyword.id, true)

            // 먼저 즉시 선택한 뒤 학습 시작 상태에서 해제하여 예약 시점과 최초 가용일을 구분한다.
            val result = service.selectSystem(123, true, keyword.id, false)
            assertFalse(result.selected);
            assertEquals(today.plusDays(1), result.pendingEffectiveDate)
            assertEquals(1, db.selectionRows.size);
            assertEquals(today, db.selectionRows.values.single().availableFrom)

            // 해제 전후 후보를 비교해 표시용 선택 결과가 오늘 문제 생성까지 바꾸지 않게 한다.
            assertEquals(1, service.candidates(123, true, today).size)
            assertTrue(service.candidates(123, true, today.plusDays(1)).isEmpty())
        }
    }

    /** 시스템 키워드를 비활성화해도 관리자 목록에는 남고 일반 목록·후보·선택에는 사용할 수 없는지 확인한다. */
    @Test
    fun `비활성 시스템 키워드는 일반 목록 후보 선택에서 제외한다`() {
        runBlocking {
            val keyword = service.createSystem(900, topic())
            service.selectSystem(123, false, keyword.id, true)

            // 이미 선택한 키워드를 비활성으로 변경해 기존 선택이 목록에 그대로 노출되는지도 확인한다.
            service.updateSystem(900, keyword.id, KeywordChange(active = false))
            assertTrue(service.list(123, true, "ko").systemKeywords.isEmpty())
            assertTrue(service.candidates(123, true, today).isEmpty())
            assertEquals(1, service.listSystem().size)
            assertFailsWith<LearningBusinessException> { service.selectSystem(123, false, keyword.id, true) }
        }
    }

    /** 시스템 어휘의 부모 누락, 어휘 아래 하위 어휘 추가, 자기 참조가 각각 유효하지 않은지 확인한다. */
    @Test
    fun `시스템 어휘는 활성 root 토픽 부모가 필요하고 3단계는 거부한다`() {
        runBlocking {
            // 먼저 시스템 어휘를 부모 없이 만들 수 없는지 확인한다.
            assertFailsWith<LearningBusinessException> {
                service.createSystem(
                    900, KeywordChange(text = "deploy", type = KeywordType.VOCABULARY),
                )
            }

            // 유효한 두 단계 계층을 만든 뒤 어휘를 부모로 사용하거나 토픽 자신을 부모로 지정한다.
            val parent = service.createSystem(900, topic())
            val word = service.createSystem(
                900, KeywordChange(text = "deploy", type = KeywordType.VOCABULARY, parentKeywordId = parent.id),
            )
            assertFailsWith<LearningBusinessException> {
                service.createCustom(
                    123, false, KeywordChange(text = "child", type = KeywordType.VOCABULARY, parentKeywordId = word.id),
                )
            }
            assertFailsWith<LearningBusinessException> {
                service.updateSystem(
                    900, parent.id, KeywordChange(parentKeywordId = parent.id),
                )
            }
        }
    }

    /** 활성 어휘의 기존 부모와 수정 예약의 새 부모 모두 참조되는 동안 토픽을 비활성화할 수 없는지 확인한다. */
    @Test
    fun `자식이나 커스텀 예약 참조가 있는 토픽은 비활성화할 수 없다`() {
        runBlocking {
            val parent = service.createSystem(900, topic())
            val other = service.createSystem(900, topic("Business"))
            val custom = service.createCustom(
                123, false, KeywordChange(text = "deploy", type = KeywordType.VOCABULARY, parentKeywordId = parent.id),
            )

            // 현재 부모와 예약 부모가 서로 달라야 두 종류의 참조 보호를 같은 테스트에서 확인할 수 있다.
            service.updateCustom(123, true, custom.id, KeywordChange(parentKeywordId = other.id))
            assertFailsWith<LearningBusinessException> {
                service.updateSystem(
                    900, parent.id, KeywordChange(active = false),
                )
            }
            assertFailsWith<LearningBusinessException> {
                service.updateSystem(
                    900, other.id, KeywordChange(active = false),
                )
            }

            // 두 요청이 실패한 뒤 두 부모가 모두 활성인지 읽어 실패한 수정의 부작용이 없는지도 확인한다.
            assertTrue(db.systemRows.getValue(parent.id).active); assertTrue(db.systemRows.getValue(other.id).active)
        }
    }

    /** 정규화된 시스템 이름의 중복과 음수 정렬 위치가 오류이며 공용 목록에 추가되지 않는지 확인한다. */
    @Test
    fun `시스템 중복 및 음수 정렬 순서를 거부한다`() {
        runBlocking {
            service.createSystem(900, topic())

            // 먼저 전각 이름의 정규화 충돌을, 이어 다른 이름의 잘못된 정렬 위치를 검사한다.
            assertFailsWith<LearningBusinessException> { service.createSystem(900, topic("ＩＴ")) }
            assertFailsWith<LearningBusinessException> {
                service.createSystem(
                    900, topic("Other").copy(sortOrder = -1),
                )
            }
            assertEquals(1, db.systemRows.size)
        }
    }

    @Test
    fun `커스텀 어휘에는 부모가 없어도 된다`() {
        runBlocking {
            assertNull(
                service.createCustom(
                    123, false, KeywordChange(text = "deploy", type = KeywordType.VOCABULARY),
                ).parentKeywordId,
            )
        }
    }

    /** 적용일에 맞춰 예약 상태를 먼저 활성화해도 같은 변경 요청이 검증 오류로 끝나면 원래 예약 행으로 돌아가는지 확인한다. */
    @Test
    fun `잘못된 수정은 앞선 pending 승격도 같은 키워드 트랜잭션에서 롤백한다`() {
        runBlocking {
            val id = service.createCustom(123, true, topic()).id
            val before = db.customRows.getValue(id)

            // 유효한 예약을 생성한 뒤 날짜만 옮겨 다음 변경이 검증 전에 승격을 수행하도록 한다.
            date = today.plusDays(1)
            assertFailsWith<LearningBusinessException> {
                service.updateCustom(
                    123, true, id, KeywordChange(text = " "),
                )
            }

            // 여전히 시작 행과 같아야 하며 실패한 수정이나 선행 승격의 결과가 남으면 안 된다.
            assertEquals(before, db.customRows.getValue(id))
        }
    }

    @Test
    fun `저장 실패는 새로운 learner와 키워드를 남기지 않는다`() {
        runBlocking {
            db.failWrites = true
            assertFailsWith<IllegalStateException> { service.createCustom(123, false, topic()) }
            assertTrue(db.learnerIds.isEmpty()); assertTrue(db.customRows.isEmpty())
        }
    }

    @Test
    fun `값이 바뀌지 않은 GET은 저장을 반복하지 않는다`() {
        runBlocking {
            service.createCustom(123, false, topic())
            val writes = db.writes
            repeat(3) { service.list(123, false, "ko") }
            assertEquals(writes, db.writes)
        }
    }

    /** 학습 표시가 지역화 이름을 사용해도 이름의 원문과 canonical 키, 문제 후보 텍스트가 바뀌지 않는지 확인한다. */
    @Test
    fun `표시 언어만 바뀌며 canonical 및 후보 텍스트는 보존한다`() {
        runBlocking {
            val keyword = service.createSystem(900, topic("shopping"))
            db.localeRows += SystemKeywordLocale(keyword.id, "ko-KR", "쇼핑")
            db.localeRows += SystemKeywordLocale(keyword.id, "ja-JP", "ショッピング")
            service.selectSystem(123, false, keyword.id, true)

            // 같은 활성 선택을 화면과 문제 후보에서 각각 읽어 표시 로케일 적용 위치를 구별한다.
            val view = service.list(123, false, "learning").systemKeywords.single()
            assertEquals("ショッピング", view.displayName);
            assertEquals("쇼핑", view.secondaryDisplayName)
            assertEquals("shopping", view.text);
            assertEquals("shopping", view.canonicalKey)
            assertEquals("shopping", service.candidates(123, false, today).single().text)
        }
    }

    @Test
    fun `시스템은 정렬 순서와 ID 커스텀은 ID로 반환한다`() {
        runBlocking {
            service.createSystem(900, topic("B").copy(sortOrder = 10))
            service.createSystem(900, topic("A").copy(sortOrder = 0))
            assertEquals(listOf("A", "B"), service.listSystem().map { it.text })
        }
    }

    @Test
    fun `필수 값과 canonical 길이를 검증한다`() {
        runBlocking {
            for (input in listOf(
                KeywordChange(), topic(" "), topic("x".repeat(201)), topic().copy(canonicalKey = "x".repeat(201)),
            )) {
                assertFailsWith<LearningBusinessException> { service.createCustom(123, false, input) }
            }
            assertFailsWith<IllegalArgumentException> { service.list(0, false, "ko") }
        }
    }
}
