package jp.co.translacat.languagelearning.features.listening.infrastructure.persistence

import jp.co.translacat.languagelearning.features.listening.domain.model.ListeningSessionState
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.LocalDate

/** 기존 세션 JSON을 바꾸지 않고 보고서가 읽어야 할 세션을 좁힌다. */
internal object ListeningEvaluationCandidates {
    /**
     * 활성 시간대에서 가능한 UTC 날짜의 앞뒤 하루를 포함한다. 서머타임과 현지 자정 판정은 서비스에 남긴다.
     * 구형 단일 평가와 신규 배열을 모두 조회하며 최종 판정은 현재 채점 정책과 같은 기존 코드를 사용한다.
     */
    fun read(json: Json, userId: Long, language: String, from: LocalDate, to: LocalDate): List<ListeningSessionState> {
        val firstUtcDay = from.coerceAtLeast(LocalDate.MIN.plusDays(1)).minusDays(1).toString()
        val lastUtcDay = to.coerceAtMost(LocalDate.MAX.minusDays(1)).plusDays(1).toString()
        val sql = """
            SELECT s.state_json
            FROM language_learning_listening_session AS s
            JOIN (
                SELECT DISTINCT candidate.id AS session_id
                FROM language_learning_listening_set AS l
                JOIN language_learning_listening_session AS candidate
                  ON candidate.set_id = l.id AND candidate.user_id = l.user_id
                JOIN JSON_TABLE(CAST(candidate.state_json AS JSON), '$.attempts[*].tasks[*]' COLUMNS (
                    legacy_utc VARCHAR(40) PATH '$.evaluatedAt',
                    NESTED PATH '$.evaluationRecords[*]' COLUMNS (
                        record_utc VARCHAR(40) PATH '$.evaluatedAt'
                    )
                )) AS evaluation ON TRUE
                WHERE l.user_id = ? AND l.learning_language = ?
                  AND CAST(l.learning_language AS BINARY) = CAST(? AS BINARY)
                  AND (LEFT(evaluation.legacy_utc, 10) BETWEEN ? AND ?
                       OR LEFT(evaluation.record_utc, 10) BETWEEN ? AND ?)
            ) AS matching ON matching.session_id = s.id
            WHERE s.user_id = ?
            ORDER BY s.id DESC
        """.trimIndent()

        // 후보 세션의 JSON을 직접 펼친 뒤 ID만 중복 제거한다. 원본 세션은 사용자 범위에서 다시 연결한다.
        val text = TextColumnType()
        val arguments = listOf(
            LongColumnType() to userId, text to language, text to language,
            text to firstUtcDay, text to lastUtcDay, text to firstUtcDay, text to lastUtcDay,
            LongColumnType() to userId,
        )
        return checkNotNull(TransactionManager.current().exec(sql, arguments) { rows ->
            buildList { while (rows.next()) add(json.decodeFromString<ListeningSessionState>(rows.getString(1))) }
        })
    }
}
