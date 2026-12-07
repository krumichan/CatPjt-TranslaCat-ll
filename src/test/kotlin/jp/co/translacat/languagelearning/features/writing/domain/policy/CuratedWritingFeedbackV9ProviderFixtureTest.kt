package jp.co.translacat.languagelearning.features.writing.domain.policy

import jp.co.translacat.languagelearning.features.writing.domain.model.WritingType
import jp.co.translacat.languagelearning.features.writing.domain.policy.CuratedWritingFeedbackV3Policy.Segment
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/** 동결된 이전 입력을 새 계약으로만 재생할 때 prompt 보존과 실제 서버 validator를 같은 코드로 확인한다. */
class CuratedWritingFeedbackV9ProviderFixtureTest {
    /**
     * V9 과제 원문과 요구가 모델 입력에서 보존되는지 검사한다.
     * 재생 목록을 명시한 실행에서는 지정 출력 디렉터리의 명령·승인 결과를 대조하거나 생성하고, 수집한 응답의 검증 오류를 모아서 실패한다.
     */
    @Test
    fun `v9 provider fixture keeps assignment input and validates any captured live output`() {
        val context = CuratedWritingFeedbackPolicy.Context(WritingType.FREE, buildJsonObject {}, "ko", "ja")
        val requirements = listOf("C1" to "자료를 고르고 이유를 설명할 것")
        val answer = "本を選びました。理由はまだ決めていません。"
        val segments = CuratedWritingFeedbackPolicy.segments(answer)

        // 재생 입력이 없어도 V9의 고정 버전, 요구 집합, 답안 원문을 검사한다.
        assertEquals("curated-writing-feedback-v9", CuratedWritingFeedbackV9Policy.version)
        assertEquals(setOf("C1"), CuratedWritingFeedbackV9Policy.schema(context, requirements, segments)
            .getValue("properties").jsonObject.getValue("observations").jsonObject
            .getValue("properties").jsonObject.keys)
        assertEquals(answer, Json.parseToJsonElement(CuratedWritingFeedbackV9Policy.prompt(context,
            buildJsonObject {}, answer, requirements, segments)).jsonObject
            .getValue("learnerAnswer").jsonObject.getValue("text").jsonPrimitive.content)

        // 응답 파일을 읽거나 쓰는 단계는 명시적으로 재생을 요청했을 때만 실행한다.
        val manifestPath = System.getenv("LL_V9_REPLAY_MANIFEST") ?: return
        val outputDirectory = Path.of(requireNotNull(System.getenv("LL_V9_REPLAY_OUTPUT")))
        require(Files.isDirectory(outputDirectory))
        val manifest = Json.parseToJsonElement(Files.readString(Path.of(manifestPath))).jsonArray
        require(manifest.isNotEmpty() && manifest.size <= 12)
        val invalid = mutableListOf<String>()
        manifest.forEach { entry ->
            val case = entry.jsonObject
            val id = case.getValue("caseId").jsonPrimitive.content
            require(Regex("[a-z0-9-]{1,80}").matches(id))
            val source = Json.parseToJsonElement(Files.readString(
                Path.of(case.getValue("providerRequestPath").jsonPrimitive.content))).jsonObject
            val priorPrompt = Json.parseToJsonElement(source.getValue("input").jsonArray.single().jsonObject
                .getValue("content").jsonPrimitive.content).jsonObject
            val task = priorPrompt.getValue("task").jsonObject
            val learner = priorPrompt.getValue("learnerAnswer").jsonObject
            val caseContext = CuratedWritingFeedbackPolicy.Context(
                WritingType.valueOf(task.getValue("writingType").jsonPrimitive.content),
                task.getValue("publicPromptAndConditions").jsonObject,
                task.getValue("originLanguage").jsonPrimitive.content,
                task.getValue("learningLanguage").jsonPrimitive.content,
            )
            val caseRequirements = task.getValue("requirements").jsonArray.map {
                val requirement = it.jsonObject
                requirement.getValue("id").jsonPrimitive.content to requirement.getValue("text").jsonPrimitive.content
            }
            val caseSegments = learner.getValue("segments").jsonArray.map {
                Segment(it.jsonObject.getValue("id").jsonPrimitive.content,
                    it.jsonObject.getValue("text").jsonPrimitive.content)
            }
            val reference = priorPrompt["referenceExamples"]?.jsonObject?.let {
                buildJsonObject {
                    put("referenceAnswers", it.getValue("answers"))
                    put("alternativeNote", it.getValue("alternativeNote"))
                }
            } ?: buildJsonObject {}

            // 이전 원문과 새 출력 스키마를 묶기 전에 재생 과정이 기존 입력을 바꾸지 않았음을 확인한다.
            val regenerated = Json.parseToJsonElement(CuratedWritingFeedbackV9Policy.prompt(caseContext,
                reference, learner.getValue("text").jsonPrimitive.content, caseRequirements, caseSegments))
            assertEquals(priorPrompt, regenerated, "Assignment input changed for $id")
            val schema = CuratedWritingFeedbackV9Policy.schema(caseContext, caseRequirements, caseSegments)
            val command = buildJsonObject {
                put("traceId", "v9-$id")
                put("instructions", CuratedWritingFeedbackV9Policy.instructions)
                put("messages", buildJsonArray { add(buildJsonObject {
                    put("role", "user"); put("content", regenerated.toString())
                }) })
                put("tier", "MINI")
                put("reasoningEffort", "low")
                put("verbosity", "low")
                put("maxOutputTokens", 4096)
                put("remainingMilliseconds", 240000)
                put("maxProviderCalls", 1)
                put("responseSchema", schema)
                put("schemaName", "curated_writing_feedback")
                put("strict", true)
                put("taskName", "LANGUAGE_LEARNING_CURATED_WRITING_FEEDBACK")
            }

            // 기존 명령을 우선 대조한 뒤, 응답이 있다면 현재 검증 결과와 비교한다.
            val commandPath = outputDirectory.resolve("$id.command.json")
            if (Files.exists(commandPath)) assertEquals(command, Json.parseToJsonElement(Files.readString(commandPath)))
            else Files.writeString(commandPath, command.toString())
            val responsePath = outputDirectory.resolve("$id.response.json")
            if (Files.exists(responsePath)) {
                val body = Json.parseToJsonElement(Files.readString(responsePath)).jsonObject
                val output = body["output"]
                if (output == null) invalid += "$id:MODEL_RESPONSE_MISSING_OUTPUT" else try {
                    val saved = CuratedWritingFeedbackV9Policy.validate(output, caseContext,
                        caseRequirements, caseSegments)
                    val validatedPath = outputDirectory.resolve("$id.validated.json")
                    if (Files.exists(validatedPath)) assertEquals(saved,
                        Json.parseToJsonElement(Files.readString(validatedPath)))
                    else Files.writeString(validatedPath, saved.toString())
                } catch (failure: IllegalArgumentException) {
                    invalid += "$id:${failure.message}"
                }
            }
        }

        // 개별 출력의 오류를 기록한 뒤 원본 재생 목록 전체를 확인하고 한 번에 실패를 알린다.
        assertTrue(invalid.isEmpty(), "v9 actual provider outputs rejected: ${invalid.joinToString()}")
    }
}
