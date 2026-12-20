package homer.app.services

import homer.app.config.DispatchTuning
import homer.app.exceptions.DispatchGroupAnswersTooLargeException
import homer.app.exceptions.HomerException
import homer.app.exceptions.QuestionsClosedForProcessException
import homer.app.exceptions.ServerDrainingException
import homer.app.models.Agent
import homer.app.services.persistence.DispatchRepository
import kotlinx.coroutines.CancellationException
import org.slf4j.Logger

/** Status names used as the `dispatches.status` column value. */
enum class DispatchStatus { PENDING, DISPATCHING, DISPATCHED, FAILED, CANCELLED }

/**
 * A [SINGLE] dispatch is one question and one dispatch row. A [GROUP] dispatch is N questions answered
 * independently; the target fires once after the last, with all N answers in question order. See ADR-0109.
 */
enum class DispatchKind { SINGLE, GROUP }

/**
 * A registered ask-and-dispatch: an operator question plus the agent to start
 * (with [params] and the answer under [answerParam]) once it is answered. The
 * dispatch and its question outlive the asking process. See ADR-0021.
 */
data class Dispatch(
    val id: Int,
    val questionId: String,
    val status: DispatchStatus,
    val agentName: String,
    val answerParam: String,
    val params: Map<String, String>,
    val originProcessId: Int,
    val originAgentName: String,
    val expiresAt: Long?,
    val createdAt: Long,
    val dispatchedAt: Long? = null,
    val dispatchedProcessId: Int? = null,
    val error: String? = null,
    // The origin process's owner, copied in at registration (live, since the origin
    // may have finished by fire time) so the fired run inherits it. See ADR-0038.
    val owner: String? = null,
    // Target agent's `secret: true` envNames at registration, so a definition edited before the
    // fire cannot expose a stored value; a pre-v16 row's null falls back to the fire-time flags. See ADR-0052.
    val secretInputKeys: Set<String>? = null,
    // Target agent's `secret: true` paramNames at registration, matched against [params]'s keys
    // without the current definition; a pre-v17 row's null falls back to the envName check. See ADR-0052.
    val secretParamNames: Set<String>? = null,
    // A GROUP row's [questionId] is a sentinel and [questionIds] its ordered member set; a SINGLE
    // row's [questionIds] is empty. See ADR-0109.
    val kind: DispatchKind = DispatchKind.SINGLE,
    val questionIds: List<String> = emptyList(),
)

/**
 * The fire side of ask-and-dispatch: [fire] claims the answered row and starts the target through
 * [DerivedRunStarter], settling it DISPATCHED, deferred or FAILED; the registration and row
 * administration live on [DispatchRecordService]. See ADR-0021, ADR-0109.
 */
internal class DispatchService(
    private val repository: DispatchRepository,
    private val questionsService: QuestionsService,
    private val groupService: DispatchGroupService,
    private val derivedRunStarter: DerivedRunStarter,
    private val logger: Logger,
    private val tuning: DispatchTuning = DispatchTuning(),
) {
    /**
     * Fires the dispatch of the answered [questionId]: claims it PENDING→DISPATCHING before the start, so
     * a crash cannot fire it twice. Null when there is nothing to fire or the claim is lost; after the
     * claim any failure settles it FAILED, except a drain refusal ([startTarget]). See ADR-0021.
     */
    suspend fun fire(
        questionId: String,
        answer: String,
    ): Dispatch? {
        val dispatch = repository.findByQuestionId(questionId) ?: return null
        if (dispatch.status != DispatchStatus.PENDING) return null
        // A member question of a group resolves to the group row, so a group is fired from the
        // same answer route as a single dispatch, with the group's own gate in front of the claim.
        if (dispatch.kind == DispatchKind.GROUP) return fireGroup(dispatch)
        return claimAndStart(dispatch, answer)
    }

    /** Claims [dispatch], re-checks its target, and starts it with [payload]; null if the claim was lost. */
    private suspend fun claimAndStart(
        dispatch: Dispatch,
        payload: String,
    ): Dispatch? {
        if (!repository.claim(dispatch.id)) return null
        val now = tuning.nowSec()
        return when (
            val check =
                derivedRunStarter.checkTarget(
                    targetAgentName = dispatch.agentName,
                    owner = dispatch.owner,
                    dispatchingAgent = dispatch.originAgentName,
                )
        ) {
            is DerivedTargetCheck.Ready -> {
                startTarget(dispatch, check.agent, payload, now)
            }

            DerivedTargetCheck.NotLoaded -> {
                markFailed(dispatch, "Target agent '${dispatch.agentName}' not found", now)
            }

            DerivedTargetCheck.NotAuthorized -> {
                markFailed(
                    dispatch,
                    "agent '${dispatch.originAgentName}' is not authorized to dispatch to '${dispatch.agentName}'",
                    now,
                )
            }

            DerivedTargetCheck.NotOptedIn -> {
                markFailed(dispatch, "Target agent '${dispatch.agentName}' is no longer an allowed dispatch target", now)
            }
        }
    }

    /**
     * Fires a GROUP dispatch once every member is answered, null while any is OPEN; the claim CAS is
     * what starts it exactly once. An oversized aggregate settles it FAILED here, since a throw would
     * abort boot reconciliation. See ADR-0109.
     */
    private suspend fun fireGroup(dispatch: Dispatch): Dispatch? {
        val payload =
            try {
                groupService.aggregateAnswers(dispatch.id) ?: return null
            } catch (e: DispatchGroupAnswersTooLargeException) {
                if (!repository.claim(dispatch.id)) return null
                return markFailed(dispatch, e.message ?: "Group answers exceed the payload bound", tuning.nowSec())
            }
        return claimAndStart(dispatch, payload)
    }

    private suspend fun markFailed(
        dispatch: Dispatch,
        msg: String,
        now: Long,
    ): Dispatch {
        repository.markFailed(dispatch.id, msg, now)
        return dispatch.copy(status = DispatchStatus.FAILED, error = msg, dispatchedAt = now)
    }

    /**
     * Starts the claimed [dispatch]'s target with the operator's [answer]; any failure settles it
     * FAILED, except a drain refusal, which [deferForDrain] releases for [refirePendingAnswered]. ADR-0102.
     */
    private suspend fun startTarget(
        dispatch: Dispatch,
        agent: Agent,
        answer: String,
        now: Long,
    ): Dispatch =
        try {
            val processId = startDispatchRun(dispatch, agent, answer)
            repository.markDispatched(dispatch.id, processId, now)
            logger.info("Dispatch {} fired -> run {}", dispatch.id, processId)
            dispatch.copy(status = DispatchStatus.DISPATCHED, dispatchedProcessId = processId, dispatchedAt = now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerDrainingException) {
            deferForDrain(dispatch, e)
        } catch (e: HomerException) {
            repository.markFailed(dispatch.id, e.message ?: "Dispatch failed", now)
            logger.warn("Dispatch {} failed to fire: {}", dispatch.id, e.message)
            dispatch.copy(status = DispatchStatus.FAILED, error = e.message ?: "Dispatch failed", dispatchedAt = now)
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected dispatch failure"
            repository.markFailed(dispatch.id, msg, now)
            logger.warn("Dispatch {} failed to fire (unexpected): {}", dispatch.id, msg, e)
            dispatch.copy(status = DispatchStatus.FAILED, error = msg, dispatchedAt = now)
        }

    /**
     * Releases a drain-refused claim back to PENDING with the answer intact, for the next boot's
     * [refirePendingAnswered]; FAILED would consume the answer of a run that never started. ADR-0102.
     */
    private suspend fun deferForDrain(
        dispatch: Dispatch,
        e: ServerDrainingException,
    ): Dispatch {
        repository.releaseForRetry(dispatch.id)
        logger.info(
            "Dispatch {} deferred: the server is draining ({}); the answer stays pending for the next start-up",
            dispatch.id,
            e.message,
        )
        return dispatch.copy(status = DispatchStatus.PENDING)
    }

    /**
     * Starts the run with the origin run's stored inputs under the dispatch's params and the answer
     * (ADR-0101). Called inside [startTarget]'s try: after the claim, a failed read must settle FAILED.
     */
    private suspend fun startDispatchRun(
        dispatch: Dispatch,
        agent: Agent,
        answer: String,
    ): Int =
        derivedRunStarter.startInheriting(
            origin =
                derivedRunStarter.originRun(
                    id = dispatch.originProcessId,
                    agentName = dispatch.originAgentName,
                    owner = dispatch.owner,
                ),
            agent = agent,
            params = dispatch.params,
            payloadParam = dispatch.answerParam,
            payload = { answer },
            secretSnapshot =
                RegistrationSecretSnapshot(
                    envNames = dispatch.secretInputKeys.orEmpty(),
                    paramNames = dispatch.secretParamNames,
                ),
            source = "dispatch",
            label = "Dispatch",
        )

    /**
     * Starts [agent] now, with no question or dispatch row, on a fresh invocation chain, and returns its
     * process id. The origin must be live ([QuestionsClosedForProcessException]) and the target opted in
     * via `dispatch.enabled`; the referer is recorded on the run's span. See ADR-0022.
     */
    suspend fun dispatchNow(
        originProcessId: Int,
        agent: String,
        params: Map<String, String>,
    ): Int {
        val registration = questionsService.liveRegistration(originProcessId)
        val processId = derivedRunStarter.startDispatchNow(originProcessId, registration.agentName, agent, params)
        logger.info(
            "Process {} ('{}') dispatched run {} -> agent '{}'",
            originProcessId,
            registration.agentName,
            processId,
            agent,
        )
        return processId
    }

    /**
     * [dispatchNow]'s checks without the start: live origin, dispatchable and authorized target,
     * resolvable [params]. A multi-run request checks every entry before it starts any. See ADR-0026.
     */
    suspend fun validateDispatchNow(
        originProcessId: Int,
        agent: String,
        params: Map<String, String>,
    ) {
        val registration = questionsService.liveRegistration(originProcessId)
        derivedRunStarter.validateDispatchNow(originProcessId, registration.agentName, agent, params)
    }

    /** Fails dispatches left DISPATCHING by a restart (avoids duplicate re-fire). Boot only. */
    suspend fun failOrphanedDispatching() {
        val orphaned = repository.failOrphanedDispatching(tuning.nowSec())
        if (orphaned.isNotEmpty()) {
            logger.warn("Failed {} dispatch(es) interrupted mid-dispatch by restart", orphaned.size)
        }
    }

    suspend fun refirePendingAnswered() {
        for ((dispatch, answer) in repository.listPendingAnswered()) {
            // A GROUP row's own `answer` is empty by construction: fire() re-resolves its sentinel
            // and aggregates the member answers itself. See ADR-0109.
            if (dispatch.kind != DispatchKind.GROUP && answer.isBlank()) continue
            logger.info("Re-firing dispatch {} answered before restart", dispatch.id)
            fire(dispatch.questionId, answer)
        }
    }
}
