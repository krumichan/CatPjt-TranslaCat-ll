package jp.co.translacat.languagelearning.architecture

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 추가 라이브러리 없이 소스의 package/import 경계를 검사한다.
 * 완전 수식 호출·리플렉션까지 분석하는 컴파일러/바이트코드 의존성 검사는 아니다.
 * Gradle test 또는 프로젝트 안의 작업 디렉토리에서 실행한다.
 */
class SourceArchitectureTest {
    /** 제품·테스트 Kotlin을 별도의 루트에서 찾는다. 파일이 하나 이상 존재하며 각 package 선언이 해당 루트 기준의 상대 디렉터리와 같은지 확인한다. */
    @Test
    fun `소스와 테스트의 패키지는 디렉토리와 일치한다`() {
        val project = projectRoot()
        for (relativeRoot in listOf("src/main/kotlin", "src/test/kotlin")) {
            val root = project.resolve(relativeRoot)
            val sources = readSources(root)
            assertTrue(sources.isNotEmpty(), "소스 파일을 찾을 수 없습니다: $root")
            for (source in sources) {
                val expected = root.relativize(source.path.parent).joinToString(".")
                assertEquals(expected, source.packageName, "패키지/경로 불일치: ${source.path}")
            }
        }
    }

    /** 도메인 패키지의 import를 검사해 프레임워크·JDBC 및 허용된 공통 패키지 밖의 애플리케이션 계층을 직접 가져오지 못하게 한다. */
    @Test
    fun `도메인은 전송 계층과 영속성 구현에 의존하지 않는다`() {
        val sources = productionSources().filter { ".domain." in "${it.packageName}." }
        assertTrue(sources.isNotEmpty(), "도메인 소스가 없어 검사를 수행할 수 없습니다.")
        assertNoImports(sources) { target ->
            isFrameworkOrJdbc(target) || (target.startsWith("$ROOT.") && ".domain." !in target && !target.startsWith(
                "$ROOT.shared.error.",
            ) && !target.startsWith(
                "$ROOT.shared.time.",
            ))
        }
    }

    /** 애플리케이션 패키지의 명시 import를 확인한다. 구현·전송·기동 패키지나 프레임워크 참조가 있을 경우 위반 위치를 보고한다. */
    @Test
    fun `애플리케이션은 Ktor Exposed와 저장소 구현에 의존하지 않는다`() {
        val sources = productionSources().filter { ".application." in "${it.packageName}." }
        assertTrue(sources.isNotEmpty(), "애플리케이션 소스가 없어 검사를 수행할 수 없습니다.")
        assertNoImports(sources) { target ->
            isFrameworkOrJdbc(target) || (target.startsWith(
                "$ROOT.",
            ) && (".infrastructure." in target || ".api." in target || target.startsWith(
                "$ROOT.bootstrap.",
            ) || target.startsWith("$ROOT.shared.persistence.") || target.startsWith("$ROOT.shared.http.")))
        }
    }

    @Test
    fun `공통 영속성은 Ktor와 특정 기능의 코드를 참조하지 않는다`() {
        val sources = productionSources().filter { it.packageName.startsWith("$ROOT.shared.persistence") }
        assertTrue(sources.isNotEmpty(), "공통 영속성 소스가 없어 검사를 수행할 수 없습니다.")
        assertNoImports(sources) { target ->
            target.startsWith("io.ktor.") || target.startsWith("$ROOT.features.") || target.startsWith(
                "$ROOT.bootstrap.",
            )
        }
    }

    @Test
    fun `다른 기능의 영속성 구현 참조는 의도한 연결만 허용한다`() {
        val violations = crossFeaturePersistenceViolations(productionSources())
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    /** 실제 소스와 대상 정보를 표본으로 가져와 승인된 계정 삭제 쌍만 허용하는지 확인한다. 어느 한쪽을 다른 클래스나 테이블로 바꾸면 거부해야 한다. */
    @Test
    fun `계정 삭제 연결의 허용은 정확한 저장 어댑터와 학습자 잠금 구현에만 적용한다`() {
        // 준비: 실제 프로젝트의 유효한 package/path를 유지하고 검사할 import만 바꾼다.
        val sources = productionSources()
        val approvedSource = sources.single {
            it.primaryName == "$ROOT.features.accountdeletion.infrastructure.ExposedAccountDeletionStore"
        }
        val otherSource = sources.single {
            it.primaryName == "$ROOT.features.accountdeletion.infrastructure.AccountLearningDataPurge"
        }
        val approvedTarget = "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository"
        val otherTarget = "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable"

        // 실행 / 검증: 같은 실제 정책으로 승인된 한 쌍만 허용하고 양쪽 범위의 확대를 거절한다.
        assertTrue(crossFeaturePersistenceViolations(listOf(approvedSource.copy(imports = listOf(approvedTarget)))).isEmpty())
        assertEquals(
            listOf("${approvedSource.primaryName} -> $otherTarget"),
            crossFeaturePersistenceViolations(listOf(approvedSource.copy(imports = listOf(otherTarget)))),
        )
        assertEquals(
            listOf("${otherSource.primaryName} -> $approvedTarget"),
            crossFeaturePersistenceViolations(listOf(otherSource.copy(imports = listOf(approvedTarget)))),
        )
    }

    /** 기능 간 구현 import를 확인하고 정확한 허용 쌍 이외의 참조를 소스명과 대상 경로로 반환한다. */
    private fun crossFeaturePersistenceViolations(sources: List<SourceFile>): List<String> {
        // 같은 LL DB 안의 learner FK와 UnitOfWork 조립만 명시적으로 허용한다.
        val allowed = setOf(
            // 현재 활동 조회 버전은 동일 LL 학습자 FK에 속한다.
            "$ROOT.features.growth.infrastructure.persistence.table.GrowthActivityRevisionsTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.growth.infrastructure.persistence.table.GrowthActivitiesTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.growth.infrastructure.persistence.table.GrowthEvidenceTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.growth.infrastructure.persistence.table.GrowthProfilesTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.growth.infrastructure.persistence.table.GrowthSignalsTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.growth.infrastructure.persistence.table.KeywordMasteriesTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.growth.infrastructure.persistence.ExposedGrowthUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            // 활성 언어쌍 조회는 UoW에서 설정 포트를 조립한다. 업무 repository는 다른 기능의 Table을 참조하지 않는다.
            "$ROOT.features.growth.infrastructure.persistence.ExposedGrowthUnitOfWork" to "$ROOT.features.settings.infrastructure.persistence.repository.ExposedUserSettingsRepository",
            "$ROOT.features.writing.infrastructure.persistence.ExposedWritingSetUnitOfWork" to "$ROOT.features.settings.infrastructure.persistence.repository.ExposedUserSettingsRepository",
            "$ROOT.features.practice.infrastructure.ExposedPracticeUnitOfWork" to "$ROOT.features.settings.infrastructure.persistence.repository.ExposedUserSettingsRepository",
            "$ROOT.features.speaking.infrastructure.ExposedSpeakingUnitOfWork" to "$ROOT.features.settings.infrastructure.persistence.repository.ExposedUserSettingsRepository",
            "$ROOT.features.leveltest.infrastructure.persistence.repository.ExposedLevelTestRepository" to "$ROOT.features.growth.infrastructure.persistence.repository.ExposedGrowthRepository",
            "$ROOT.features.leveltest.infrastructure.persistence.table.LevelSessionsTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.leveltest.infrastructure.persistence.table.LevelBaselinesTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.leveltest.infrastructure.persistence.ExposedLevelTestUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            "$ROOT.features.keyword.infrastructure.persistence.table.CustomKeywordsTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.keyword.infrastructure.persistence.table.SystemKeywordSelectionsTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.keyword.infrastructure.persistence.ExposedKeywordUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            "$ROOT.features.settings.infrastructure.persistence.table.UserSettingsTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.settings.infrastructure.persistence.ExposedSettingsUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            "$ROOT.features.writing.infrastructure.persistence.table.WritingSetsTable" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.writing.infrastructure.persistence.ExposedWritingSetUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            "$ROOT.features.writing.infrastructure.persistence.ExposedWritingSetUnitOfWork" to "$ROOT.features.growth.infrastructure.persistence.repository.ExposedGrowthRepository",
            // Web AI도 같은 사용자 잠금 아래 언어를 재확인하고 결과·성장 점수를 한 트랜잭션에 반영한다.
            "$ROOT.features.webaiplan.infrastructure.persistence.ExposedWebAiStore" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            "$ROOT.features.webaiplan.infrastructure.persistence.ExposedWebAiStore" to "$ROOT.features.learner.infrastructure.persistence.table.LearnersTable",
            "$ROOT.features.webaiplan.infrastructure.persistence.ExposedWebAiStore" to "$ROOT.features.settings.infrastructure.persistence.table.UserSettingsTable",
            "$ROOT.features.webaiplan.infrastructure.persistence.ExposedWebAiStore" to "$ROOT.features.growth.infrastructure.persistence.repository.ExposedGrowthRepository",
            // 계정 삭제도 동일 learner 행 잠금 아래 개인 기록 정리를 한 트랜잭션으로 직렬화한다.
            "$ROOT.features.accountdeletion.infrastructure.ExposedAccountDeletionStore" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            // 같은 LL 사용자 잠금과 트랜잭션에서 기존 Growth/설정 저장소를 조립하는 연결이다.
            "$ROOT.features.listening.infrastructure.persistence.ExposedListeningUnitOfWork" to "$ROOT.features.growth.infrastructure.persistence.repository.ExposedGrowthRepository",
            "$ROOT.features.listening.infrastructure.persistence.ExposedListeningUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            "$ROOT.features.listening.infrastructure.persistence.ExposedListeningUnitOfWork" to "$ROOT.features.settings.infrastructure.persistence.repository.ExposedUserSettingsRepository",
            "$ROOT.features.practice.infrastructure.ExposedPracticeUnitOfWork" to "$ROOT.features.growth.infrastructure.persistence.repository.ExposedGrowthRepository",
            "$ROOT.features.practice.infrastructure.ExposedPracticeUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            "$ROOT.features.speaking.infrastructure.ExposedSpeakingUnitOfWork" to "$ROOT.features.growth.infrastructure.persistence.repository.ExposedGrowthRepository",
            "$ROOT.features.speaking.infrastructure.ExposedSpeakingUnitOfWork" to "$ROOT.features.learner.infrastructure.persistence.repository.ExposedLearnerRepository",
            // 키워드 변경 가능 여부는 원본처럼 Writing 세트와 Speaking 세션의 존재만 읽는다.
            "$ROOT.features.keyword.infrastructure.persistence.ExposedKeywordLearningFacts" to "$ROOT.features.speaking.infrastructure.persistence.table.SpeakingSessions",
            "$ROOT.features.keyword.infrastructure.persistence.ExposedKeywordLearningFacts" to "$ROOT.features.writing.infrastructure.persistence.table.WritingSetsTable",
        )

        // 승인 목록을 먼저 고정한 뒤 각 소스의 기능 소유자를 확인해 다른 기능의 구현 참조만 수집한다.
        val violations = mutableListOf<String>()
        for (source in sources) {
            val owner = featureOf(source.packageName) ?: continue
            for (target in source.imports) {
                val other = featureOf(target) ?: continue
                if (
                    owner != other &&
                    ".infrastructure." in target &&
                    (source.primaryName to target) !in allowed
                ) {
                    violations += "${source.primaryName} -> $target"
                }
            }
        }
        return violations
    }

    /** 기능 소스의 파일 이름 규칙으로 테이블·Exposed 구현·저장소 계약을 판별한다. 실제 패키지가 각 책임의 위치에 맞는지 검사한다. */
    @Test
    fun `Table과 저장소 계약 및 구현은 각 책임의 패키지에 둔다`() {
        for (source in productionSources()) {
            if (featureOf(source.packageName) == null) continue
            val name = source.path.fileName.toString().removeSuffix(".kt")
            when {
                name.endsWith("Table") || name.endsWith("Tables") -> assertTrue(
                    source.packageName.endsWith(".infrastructure.persistence.table"), source.primaryName,
                )

                name.startsWith("Exposed") && name.endsWith("Repository") -> assertTrue(
                    source.packageName.endsWith(".infrastructure.persistence.repository"), source.primaryName,
                )

                name.endsWith("Repository") -> assertTrue(
                    source.packageName.endsWith(".domain.repository"), source.primaryName,
                )
            }
        }
    }

    private fun productionSources(): List<SourceFile> {
        val files = readSources(projectRoot().resolve("src/main/kotlin"))
        check(files.isNotEmpty()) { "검사할 main Kotlin 소스가 없습니다." }
        return files
    }

    private fun projectRoot(): Path = generateSequence(
        Paths.get("").toAbsolutePath().normalize(),
    ) { it.parent }.firstOrNull { Files.isDirectory(it.resolve("src/main/kotlin")) } ?: error(
        "프로젝트 루트(src/main/kotlin)를 찾을 수 없습니다. 작업 디렉토리를 확인해 주세요.",
    )

    /** 지정 디렉터리에서 Kotlin 파일을 경로 순으로 읽고 package·import를 수집한다. 경로나 선언이 없으면 즉시 실패한다. */
    private fun readSources(root: Path): List<SourceFile> {
        check(Files.isDirectory(root)) { "소스 디렉토리가 없습니다: $root" }

        // 경로를 먼저 정렬해 실행 환경과 관계없이 실패 보고가 같은 순서로 나오게 한다.
        return Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }.sorted().map { path ->
                val text = Files.readString(path).replace("\r\n", "\n")
                val packageName = Regex("(?m)^package\\s+([\\w.]+)\\s*$").find(text)?.groupValues?.get(1) ?: error(
                    "package 선언이 없습니다: $path",
                )
                val imports = Regex("(?m)^import\\s+([\\w.*]+)(?:\\s+as\\s+\\w+)?\\s*$").findAll(text)
                    .map { it.groupValues[1] }
                    .toList()
                SourceFile(path, packageName, imports)
            }.toList()
        }
    }

    private fun assertNoImports(sources: List<SourceFile>, forbidden: (String) -> Boolean) {
        val violations = sources.flatMap { source ->
            source.imports.filter(forbidden).map { "${source.primaryName} -> $it" }
        }
        assertTrue(violations.isEmpty(), violations.joinToString("\n"))
    }

    private fun isFrameworkOrJdbc(target: String): Boolean = listOf(
        "io.ktor.", "org.jetbrains.exposed.", "org.flywaydb.", "com.zaxxer.hikari.",
        "java.sql.", "javax.sql.",
    ).any { target.startsWith(it) }

    private fun featureOf(name: String): String? =
        name.takeIf { it.startsWith("$ROOT.features.") }?.removePrefix("$ROOT.features.")?.substringBefore('.')

    private data class SourceFile(
        val path: Path,
        val packageName: String,
        val imports: List<String>,
    ) {
        val primaryName: String
            get() = "$packageName.${path.fileName.toString().removeSuffix(".kt")}"
    }

    private companion object {
        const val ROOT = "jp.co.translacat.languagelearning"
    }
}
