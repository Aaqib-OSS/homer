package homer.app.services

import homer.app.config.DispatchTuning
import homer.app.exceptions.DispatchNotFoundException
import homer.app.exceptions.DispatchNotPendingException
import homer.app.exceptions.TooManyPendingDispatchesException
import homer.app.infra.validatePayloadParam
import homer.app.models.RecordPageRequest
import homer.app.services.persistence.DispatchRepository
import homer.app.services.persistence.RecordPage
import org.slf4j.Logger

/**
 * The registration and row administration of ask-and-dispatch: [create], the cancel/read/page outlets, the
 * ADR-0052 answer masking and the TTL/retention sweeps. The fire side stays on [DispatchService]. See ADR-0021.
 */
internal class DispatchRecordService(
    private val repository: DispatchRepository,
    private val questionsService: QuestionsService,
    private val targetGate: DispatchTargetGate,
    private val broadcaster: ProcessEventBroadcaster,
    private val logger: Logger,
    private val tuning: DispatchTuning = DispatchTuning(),
) {
    data class CreateResult(
        val dispatchId: Int,
        val questionId: String,
    )

    /** Registers one question and the dispatch to fire once it is answered. */
    suspend fun create(
        originProcessId: Int,
        text: String,
        options: List<String>,
        agent: String,
        answerParam: String,
        params: Map<String, String>,
        ttlSec: Int?,
    ): CreateResult {
        val registration = questionsService.liveRegistration(originProcessId)
        validatePayloadParam(answerParam, "answerParam", params)
        questionsService.validateQuestionInput(text, options)
        val effectiveTtl = ttlSec ?: tuning.dispatch.defaultTtlSec
        val owner = targetGate.check(originProcessId, registration.agentName, agent, answerParam, params, effectiveTtl, "Dispatch")
        val now = tuning.nowSec()
        val question = targetGate.questionRow(originProcessId, registration.agentName, text, options, now)
        val dispatch =
            targetGate.dispatchRow(
                questionId = question.id,
                agent = agent,
                answerParam = answerParam,
                params = params,
                originProcessId = originProcessId,
                originAgentName = registration.agentName,
                effectiveTtl = effectiveTtl,
                now = now,
                owner = owner,
            )
        val dispatchId =
            repository.create(question, dispatch, tuning.dispatch.maxPending)
                ?: throw TooManyPendingDispatchesException(tuning.dispatch.maxPending)
        logger.info("Process {} registered dispatch {} -> agent '{}'", originProcessId, dispatchId, agent)
        broadcaster.emit(ProcessEvent.QuestionAsked(originProcessId, question.id, registration.agentName))
        return CreateResult(dispatchId, question.id)
    }

    suspend fun get(id: Int): Dispatch? = repository.get(id)

    suspend fun page(
        status: DispatchStatus?,
        agentName: String?,
        request: RecordPageRequest,
    ): RecordPage<Dispatch> = repository.page(status, agentName, request)

    suspend fun findByQuestionIds(ids: Collection<String>): Map<String, Dispatch> = repository.findByQuestionIds(ids)

    /** The answer [question] is served with, given its dispatch row [dispatch] — the batch a page already reads. */
    fun maskedAnswer(
        question: QuestionsService.Question,
        dispatch: Dispatch?,
    ): String? = targetGate.maskedAnswer(question, dispatch)

    /** The answer [question] is served with on a single-question outlet; its dispatch row is read here. */
    suspend fun maskedAnswer(question: QuestionsService.Question): String? =
        targetGate.maskedAnswer(question, if (question.dispatchBound) repository.findByQuestionId(question.id) else null)

    suspend fun cancel(id: Int) {
        // The pre-read only tells 404 from 409; cancelWithQuestion re-checks PENDING atomically,
        // so a claim racing this read still resolves correctly.
        val existing = repository.get(id) ?: throw DispatchNotFoundException(id)
        if (existing.status != DispatchStatus.PENDING) {
            throw DispatchNotPendingException(id, existing.status.name)
        }
        val cancelled =
            repository.cancelWithQuestion(id)
                ?: throw DispatchNotPendingException(id, repository.get(id)?.status?.name ?: existing.status.name)
        // One event per question the dispatch owned, so a cancelled group's members each leave
        // the questions inbox rather than only the sentinel. See ADR-0109.
        questionIdsOf(existing).forEach {
            broadcaster.emit(ProcessEvent.QuestionExpired(cancelled.originProcessId, it))
        }
    }

    /** The questions a dispatch owns: a GROUP's ordered member set, or a SINGLE's one question. */
    private fun questionIdsOf(dispatch: Dispatch): List<String> =
        if (dispatch.kind == DispatchKind.GROUP) dispatch.questionIds else listOf(dispatch.questionId)

    suspend fun sweepExpired() {
        val cancelled = repository.expirePending(tuning.nowSec())
        cancelled.forEach { dispatch ->
            questionIdsOf(dispatch).forEach {
                broadcaster.emit(ProcessEvent.QuestionExpired(dispatch.originProcessId, it))
            }
        }
        if (cancelled.isNotEmpty()) {
            logger.info("Swept {} expired dispatch(es)", cancelled.size)
        }
    }

    /** Deletes settled dispatches older than `settledRetentionSec`, with their questions. See ADR-0021. */
    suspend fun pruneSettled() {
        val retention = tuning.dispatch.settledRetentionSec
        val pruned = repository.pruneSettled(tuning.nowSec() - retention)
        if (pruned > 0) {
            logger.info("Pruned {} settled dispatch(es) older than {} s", pruned, retention)
        }
    }
}
