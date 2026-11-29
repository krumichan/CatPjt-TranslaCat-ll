package jp.co.translacat.languagelearning.features.speaking.application

import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticePublisher
import jp.co.translacat.languagelearning.features.autopractice.application.AutoPracticeResource
import jp.co.translacat.languagelearning.features.autopractice.domain.AutoPracticeJob
import jp.co.translacat.languagelearning.features.speaking.domain.SpeakingSessionStatus
import jp.co.translacat.languagelearning.shared.identity.LearningPublicId

internal const val AUTOMATIC_SPEAKING_KEY_PREFIX = "auto-practice-speaking:"

/** 학습일이 이월돼도 같은 예약과 같은 문항을 재사용한다. */
internal fun automaticSpeakingKey(jobId: Long): String = "$AUTOMATIC_SPEAKING_KEY_PREFIX$jobId:"

/** 각 문항의 문장과 음성을 기존 개시 실행기로 준비한다. 사용자 세션 시작은 별도 요청이다. */
internal class AutomaticSpeakingPublisher(
    private val context: SpeakingContextService,
    private val opening: SpeakingOpeningExecution,
    private val work: SpeakingUnitOfWork,
) : AutoPracticePublisher {
    override suspend fun enqueue(owner: Long, job: AutoPracticeJob, checkLease: suspend () -> Unit): AutoPracticeResource {
        val prompts = buildList {
            repeat(job.quantity.easy) { add("EASY") }
            repeat(job.quantity.standard) { add("STANDARD") }
            repeat(job.quantity.hard) { add("HARD") }
        }
        prompts.forEachIndexed { index, difficulty ->
            checkLease()
            val saved = context.createPrepared(owner, job, index + 1, difficulty)
            opening.start(saved)
        }
        return AutoPracticeResource(resourceId(job.id), ready = true)
    }

    override suspend fun state(owner: Long, job: AutoPracticeJob): String = work.read {
        val sessions = records.plannedSessions(owner, automaticSpeakingKey(job.id))
        when {
            sessions.any {
                it.openingReady && it.status in setOf(SpeakingSessionStatus.PREPARED, SpeakingSessionStatus.IN_PROGRESS)
            } -> "READY"
            sessions.isNotEmpty() && sessions.size.toLong() == job.quantity.total -> "COMPLETED"
            else -> job.state
        }
    }

    override suspend fun start(owner: Long, job: AutoPracticeJob): Long =
        LearningPublicId.encode(context.startPrepared(owner, job).id)

    private fun resourceId(value: Long): String = LearningPublicId.encode(value).toString()
}
