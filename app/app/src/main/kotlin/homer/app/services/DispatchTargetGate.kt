package homer.app.services

import homer.app.exceptions.ValidationException
import homer.app.infra.AgentInputResolver
import homer.app.models.DispatchRegistration
import homer.app.services.QuestionsService.Question
import homer.app.services.QuestionsService.QuestionStatus
import org.slf4j.Logger
import java.util.UUID

/**
 * The registration gates a single and a grouped dispatch share: authorized, opted-in target, satisfiable
 * inputs (inherited ones count, ADR-0101), positive TTL. It builds the rows the two dispatch create paths
 * write and serves their ADR-0052-masked answer, so they cannot drift; a continuation's registration shares [check] through [ContinuationRegistrationGate], which builds its own row. See ADR-0021, ADR-0109.
 */
internal class DispatchTargetGate(
    private val authorizer: Authorizer,
    private val agentsService: AgentsService,
    private val agentInputResolver: AgentInputResolver,
    private val processManager: ProcessManager,
    private val logger: Logger,
) {
    /** The registration a passed gate resolved: its origin agent, owner and effective TTL, for the row. */
    data class GatedDispatch(
        val registration: DispatchRegistration,
        val originAgentName: String,
        val owner: String?,
        val effectiveTtl: Int,
    )

    /** Throws on the first failed gate; returns the step outcome the dispatch row records. */
    suspend fun check(
        registration: DispatchRegistration,
        originAgentName: String,
        effectiveTtl: Int,
        label: String,
    ): GatedDispatch {
        val origin = processManager.getProcessInfo(registration.originProcessId)
        val owner = origin?.owner
        val target =
            authorizer.dispatchableTarget(agentsService, owner, originAgentName, registration.agent)
        val inherited =
            inheritedOriginInputs(
                OriginRun(registration.originProcessId, originAgentName, owner) { origin },
                target,
                label,
                logger,
            )
        agentInputResolver.validateSatisfiable(
            target,
            registration.params.keys + registration.answerParam + inherited.params.keys,
        )
        if (effectiveTtl <= 0) {
            throw ValidationException("ttlSec must be > 0; got $effectiveTtl", "ttlSec")
        }
        return GatedDispatch(registration, originAgentName, owner, effectiveTtl)
    }

    /**
     * The dispatch-bound question row a registration creates: OPEN, owned by the origin process,
     * exempt from the ordinary-question teardown paths (ADR-0021).
     */
    fun questionRow(
        originProcessId: Int,
        originAgentName: String,
        text: String,
        options: List<String>,
        now: Long,
    ): Question =
        Question(
            id = UUID.randomUUID().toString(),
            processId = originProcessId,
            agentName = originAgentName,
            text = text,
            options = options,
            status = QuestionStatus.OPEN,
            createdAt = now,
            dispatchBound = true,
        )

    /**
     * The PENDING dispatch row a registration inserts, single or grouped by [kind]. The ADR-0052
     * secret snapshot is captured only here, so the two create paths cannot capture it differently.
     */
    fun dispatchRow(
        gated: GatedDispatch,
        questionId: String,
        now: Long,
        kind: DispatchKind = DispatchKind.SINGLE,
    ): Dispatch {
        val registration = gated.registration
        return Dispatch(
            id = 0,
            questionId = questionId,
            status = DispatchStatus.PENDING,
            agentName = registration.agent,
            answerParam = registration.answerParam,
            params = registration.params,
            originProcessId = registration.originProcessId,
            originAgentName = gated.originAgentName,
            expiresAt = now + gated.effectiveTtl,
            createdAt = now,
            owner = gated.owner,
            // Captured now, read at fire: a value collected under `secret: true` must not become a
            // trace tag or an unredacted API field once the flag is flipped. See ADR-0052.
            secretInputKeys = agentsService.agents[registration.agent]?.secretEnvNames,
            // paramName counterpart of secretInputKeys — see Dispatch.secretParamNames.
            secretParamNames = agentsService.agents[registration.agent]?.secretParamNames,
            kind = kind,
        )
    }

    /**
     * The answer [question] is served with, given its dispatch row [dispatch] — the batch a page already
     * reads. A dispatch-bound answer is the target run's input under the dispatch's `answerParam`, masked
     * by the registration snapshot's flags; a plain question keeps its own answer. See ADR-0052.
     */
    fun maskedAnswer(
        question: Question,
        dispatch: Dispatch?,
    ): String? =
        if (question.dispatchBound) {
            redactDispatchAnswer(question.answer, dispatch, dispatch?.let { agentsService.agents[it.agentName] })
        } else {
            question.answer
        }
}
