package homer.app.services

import homer.app.exceptions.ValidationException
import homer.app.infra.AgentInputResolver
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
    /** Throws on the first failed gate; returns the origin run's owner, which the dispatch row records. */
    suspend fun check(
        originProcessId: Int,
        originAgentName: String,
        agent: String,
        answerParam: String,
        params: Map<String, String>,
        effectiveTtl: Int,
        label: String,
    ): String? {
        val origin = processManager.getProcessInfo(originProcessId)
        val owner = origin?.owner
        val target = authorizer.dispatchableTarget(agentsService, owner, originAgentName, agent)
        val inherited = inheritedOriginInputs({ origin }, originAgentName, owner, target, label, logger)
        agentInputResolver.validateSatisfiable(target, params.keys + answerParam + inherited.params.keys)
        if (effectiveTtl <= 0) {
            throw ValidationException("ttlSec must be > 0; got $effectiveTtl", "ttlSec")
        }
        return owner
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
        questionId: String,
        agent: String,
        answerParam: String,
        params: Map<String, String>,
        originProcessId: Int,
        originAgentName: String,
        effectiveTtl: Int,
        now: Long,
        owner: String?,
        kind: DispatchKind = DispatchKind.SINGLE,
    ): Dispatch =
        Dispatch(
            id = 0,
            questionId = questionId,
            status = DispatchStatus.PENDING,
            agentName = agent,
            answerParam = answerParam,
            params = params,
            originProcessId = originProcessId,
            originAgentName = originAgentName,
            expiresAt = now + effectiveTtl,
            createdAt = now,
            owner = owner,
            // Captured now, read at fire: a value collected under `secret: true` must not become a
            // trace tag or an unredacted API field once the flag is flipped. See ADR-0052.
            secretInputKeys = agentsService.agents[agent]?.secretEnvNames,
            // paramName counterpart of secretInputKeys — see Dispatch.secretParamNames.
            secretParamNames = agentsService.agents[agent]?.secretParamNames,
            kind = kind,
        )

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
