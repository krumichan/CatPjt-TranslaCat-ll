package jp.co.translacat.languagelearning.features.listening.application

import jp.co.translacat.languagelearning.features.listening.domain.model.*
import jp.co.translacat.languagelearning.features.overview.application.OverviewFacts
import jp.co.translacat.languagelearning.features.overview.application.SourceTrendProjection
import jp.co.translacat.languagelearning.features.settings.application.SettingsServiceOperations
import jp.co.translacat.languagelearning.features.settings.application.model.UserSettingsResult
import jp.co.translacat.languagelearning.features.settings.application.model.UserSettingsSnapshot
import jp.co.translacat.languagelearning.support.SettingsFixtures
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.lang.reflect.Proxy
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ListeningEvaluationDateTest {
    private val task = ListeningTaskType.DICTATION
    private val day = LocalDate.parse("2026-12-21")
    private val empty = JsonObject(emptyMap())
    private val times = listOf(
        "2026-12-20T14:59:59", "2026-12-20T15:00", "2026-12-20T23:59:59",
        "2026-12-21T00:00", "2026-12-21T14:59:59", "2026-12-21T15:00",
    )

    /** 자정 직전·자정·08:59·09:00과 다음 자정에서 세 조회 경로가 같은 표본을 고르는지 확인한다. */
    @Test
    fun `서울과 도쿄의 평가일은 UTC 날짜가 바뀌어도 하나의 날짜에 모인다`() = runBlocking {
        for (zone in listOf("Asia/Seoul", "Asia/Tokyo")) {
            // 같은 UTC 입력에서 첫 자정은 구형 단일 평가, 나머지는 기록 배열에서 읽는다.
            val reads = service(zone, day, times)
            val rows = reads.report(41, day, day, task).getValue("evaluations").jsonArray
            val dashboard = reads.dashboard(41, day, day, task).getValue("taskTrends").jsonArray
            val metrics = reads.metricTrends(41, "ja", day, day, task)

            // 기존 HTTP 보고서에 현지 집계용 필드를 노출하지 않고 UTC 시각과 시간순을 보존한다.
            assertEquals(times.subList(1, 5), rows.map { it.jsonObject.getValue("evaluatedAt").jsonPrimitive.content })
            rows.forEach { assertFalse("evaluationDate" in it.jsonObject) }
            for (chart in listOf(dashboard, metrics)) {
                val point = chart.single().jsonObject
                assertEquals(day.toString(), point.getValue("date").jsonPrimitive.content)
                assertEquals(4, point.getValue("sampleCount").jsonPrimitive.int)
                assertEquals(35.0, point.getValue("averageScore").jsonPrimitive.double)
            }
        }
    }

    /** 통합 개요에서도 UTC 날짜로 다시 자르지 않고 조회 시 선택한 현지 평가일을 표시한다. */
    @Test
    fun `개요의 듣기 지표와 사용자별 날짜 필터가 일치한다`() = runBlocking {
        // 같은 시각을 UTC 사용자에게 조회하면 하루 뒤로 넘어간 표본은 포함하지 않는다.
        val utc = service("UTC", day, times).report(41, day, day, null)
        assertEquals(times.drop(3), utc.getValue("evaluations").jsonArray.map {
            it.jsonObject.getValue("evaluatedAt").jsonPrimitive.content
        })

        // 서울 설정에서는 자정부터 시작해 UTC 날짜를 가로지르는 네 건이 같은 하루의 지표가 된다.
        val listening = service("Asia/Seoul", day, times).report(41, day, day, null, includeEvaluationDate = true)
        val facts = OverviewFacts(empty, empty, emptyList(), listening, empty)
        val overview = SourceTrendProjection.project(facts, "LISTENING", day, day)

        val point = overview.getValue("metrics").jsonObject.getValue("WORD").jsonArray.single().jsonObject
        assertEquals(day.toString(), point.getValue("date").jsonPrimitive.content)
        assertEquals(4, overview.getValue("sampleCount").jsonPrimitive.int)
    }

    /** 현지 날짜가 23시간인 서머타임 시작일에도 다음 자정부터는 조회에 포함하지 않는다. */
    @Test
    fun `뉴욕의 서머타임 전환일은 고정된 UTC 오프셋으로 계산하지 않는다`() = runBlocking {
        val date = LocalDate.parse("2026-03-08")
        val clock = listOf("2026-03-08T04:59:59", "2026-03-08T05:00", "2026-03-09T03:59:59", "2026-03-09T04:00")

        val rows = service("America/New_York", date, clock).report(41, date, date, null)
            .getValue("evaluations").jsonArray

        assertEquals(clock.subList(1, 3), rows.map { it.jsonObject.getValue("evaluatedAt").jsonPrimitive.content })
    }

    // UTC 시각별로 점수가 다른 공식 시도를 만들어 잘못된 경계의 표본이 평균에 섞이는 경우까지 구분한다.
    private fun attempt(index: Int, time: String): ListeningAttemptState {
        val id = index + 1L
        val score = (index + 1) * 10
        val result = ListeningTaskResult(
            task, "EVALUATED", true, score, 1.0, metrics = listOf(ListeningMetric("WORD", score.toDouble(), 1.0, 1.0)),
        )

        // 옛 형식에서는 평가 이력 배열 없이 응답의 마지막 시각과 결과만 저장했다.
        val records = if (index == 1) emptyList() else listOf(ListeningEvaluationRecord(id, time, result))
        val response = ListeningResponseState(
            id, task, "EVALUATED", evaluation = result, evaluatedAt = time, evaluationRecords = records,
        )
        return ListeningAttemptState(id, id, index + 1, 1, "OFFICIAL", time, listOf(response), "EVALUATED")
    }

    // 사용자의 활성 시간대와 미적용 예약 시간대를 구분하고 실제 조회 서비스에 저장소 포트만 대역으로 공급한다.
    private fun service(zone: String, date: LocalDate, clock: List<String>): ListeningReadService {
        val current = SettingsFixtures.configured(41).copy(
            learningLanguage = "ja", timezone = zone, pendingTimezone = "UTC",
        )
        val settings = port<SettingsServiceOperations> { name ->
            check(name == "userSnapshot")
            UserSettingsSnapshot(41, date, UserSettingsResult(current, SettingsFixtures.policy()))
        }

        // 세트의 학습일은 평가일과 다르게 두어 세트 날짜를 추세에 잘못 쓰는 경우도 검출한다.
        val set = ListeningSetState(1, 41, date.minusDays(1).toString(), "ko", "ja", "DICTATION", "MY_LEVEL", 1, empty)
        val session = ListeningSessionState(
            1, 41, set.id, "synthetic", listOf(task), clock.first(), clock.last(), clock.last(),
            attempts = clock.mapIndexed(::attempt),
        )
        val transaction = port<ListeningTransaction> { name ->
            when (name) {
                "reportSets", "reportSessions" -> emptyList<Any>()
                "evaluationCandidates" -> listOf(session)
                "metricHistory", "recommendations" -> emptyList<Any>()
                else -> error("Unexpected listening read: $name")
            }
        }
        return ListeningReadService(object : ListeningUnitOfWork {
            override suspend fun <T> read(block: ListeningTransaction.() -> T) = transaction.block()
            override suspend fun <T> write(userId: Long, block: ListeningTransaction.() -> T): T = error("No writes")
        }, settings)
    }

    // 조회 계약에 없는 포트 호출은 준비한 동작에서 즉시 실패하게 한다.
    private inline fun <reified T> port(crossinline read: (String) -> Any): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            read(method.name)
        } as T
}
