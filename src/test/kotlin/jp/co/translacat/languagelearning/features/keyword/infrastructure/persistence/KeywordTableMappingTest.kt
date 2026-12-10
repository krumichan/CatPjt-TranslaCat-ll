package jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence

import jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence.table.CustomKeywordsTable
import jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence.table.SystemKeywordLocalesTable
import jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence.table.SystemKeywordSelectionsTable
import jp.co.translacat.languagelearning.features.keyword.infrastructure.persistence.table.SystemKeywordsTable
import org.jetbrains.exposed.v1.core.Table
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeywordTableMappingTest {
    /** V005에 선언한 네 테이블의 열 이름·null 허용과 LL 내부 참조 규약이 Exposed 매핑과 일치하는지 확인한다. */
    @Test
    fun `네 도메인 테이블의 컬럼 이름과 nullable이 V005와 일치한다`() {
        val sql = checkNotNull(javaClass.getResourceAsStream("/db/migration/V005__create_keyword_catalog.sql"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val tables: List<Table> =
            listOf(SystemKeywordsTable, SystemKeywordLocalesTable, CustomKeywordsTable, SystemKeywordSelectionsTable)

        // 테이블마다 migration 선언을 파싱한 뒤 전체 열 이름과 null 허용 위치를 비교한다.
        for (table in tables) {
            val body = sql.substringAfter("CREATE TABLE ${table.tableName} (").substringBefore(") ENGINE=")
            val declared =
                Regex("(?m)^    (\\w+) (?:BIGINT|INT|BOOLEAN|VARCHAR\\(\\d+\\)|DATETIME\\(6\\)|DATE) (NOT NULL|NULL)")
                    .findAll(body).associate { it.groupValues[1] to (it.groupValues[2] == "NULL") }
            assertEquals(declared.keys, table.columns.map { it.name }.toSet(), table.tableName)
            table.columns.forEach {
                assertEquals(
                    declared[it.name], it.columnType.nullable, "${table.tableName}.${it.name}",
                )
            }
        }

        // 열 매핑에 드러나지 않는 외부 스키마 참조와 파괴적 선언도 따로 검사한다.
        assertTrue(sql.contains("REFERENCES language_learning_learner (user_id)"))
        assertFalse(sql.contains("REFERENCES user"))
        assertFalse(sql.contains("translacat."))
        assertFalse(sql.contains("DROP TABLE"))
    }
}
