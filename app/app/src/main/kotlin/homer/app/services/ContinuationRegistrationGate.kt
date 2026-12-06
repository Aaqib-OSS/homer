package homer.app.services

import homer.app.config.ContinuationTuning
import homer.app.exceptions.DispatchAgentNotFoundException
import homer.app.exceptions.ValidationException
import homer.app.infra.AgentInputResolver
import homer.app.infra.validatePayloadParam
import homer.app.models.ProcessInfo
import org.slf4j.Logger

/**
 * The registration gates a completion continuation passes before its row is written: a live origin, an
 * authorized hop to a dispatchable target, satisfiable inputs (inherited ones count, ADR-0101) and a
 * positive TTL, plus the join's sub count and the ADR-0052 secret snapshot. See ADR-0023, ADR-0026.
 */
internal class ContinuationRegistrationGate(
    private val questionsService: QuestionsService,
    private val agentsService: AgentsService,
    private val authorizer: Authorizer,
    private val agentInputResolver: AgentInputResolver,
    private val logger: Logger,
    private val tuning: ContinuationTuning = ContinuationTuning(),
) {
    /**
     * Checks everything [ContinuationService.create] does before its insert, throwing what it would. A caller
     * starting a sub first must call it, so a 4xx leaves no untracked run. [origin] is the origin run's row,
     * read by the caller. See ADR-0023, ADR-0026, ADR-0039.
     */
    suspend fun validate(
        origin: ProcessInfo?,
        originProcessId: Int,
        target: String,
        resumeParam: String,
        params: Map<String, String>,
        ttlSec: Int?,
    ) {
        val registration = questionsService.liveRegistration(originProcessId)
        val owner = origin?.owner
        if (!authorizer.canDispatchHop(owner, registration.agentName, target)) throw DispatchAgentNotFoundException(target)
        validatePayloadParam(resumeParam, "resumeParam", params)
        val agent = authorizer.dispatchableTarget(agentsService, owner, registration.agentName, target)
        // An inheriting continuation to the same agent counts the origin run's stored
        // inputs as provided, so a `required: true` subject input registers. See ADR-0101.
        val inherited = inheritedOriginInputs({ origin }, registration.agentName, owner, agent, "Continuation", logger)
        agentInputResolver.validateSatisfiable(agent, params.keys + resumeParam + inherited.params.keys)
        val effectiveTtl = ttlSec ?: tuning.dispatch.defaultTtlSec
        if (effectiveTtl <= 0) {
            throw ValidationException("ttlSec must be > 0; got $effectiveTtl", "ttlSec")
        }
    }

    /**
     * [validate], a sub count of 1..`maxJoinSubs`, and every sub agent's dispatchability and hop authorization.
     * Call it before starting any sub, so a 4xx leaves none untracked. See ADR-0026, ADR-0039.
     */
    suspend fun validateJoin(
        origin: ProcessInfo?,
        originProcessId: Int,
        target: String,
        subAgents: List<String>,
        resumeParam: String,
        params: Map<String, String>,
        ttlSec: Int?,
    ) {
        validate(origin, originProcessId, target, resumeParam, params, ttlSec)
        if (subAgents.isEmpty()) {
            throw ValidationException("a join must watch at least one sub", "subs")
        }
        val maxJoinSubs = tuning.dispatch.maxJoinSubs
        if (subAgents.size > maxJoinSubs) {
            throw ValidationException(
                "a join may fan out to at most $maxJoinSubs subs (server.dispatch.maxJoinSubs); got ${subAgents.size}",
                "subs",
            )
        }
        val registration = questionsService.liveRegistration(originProcessId)
        val owner = origin?.owner
        subAgents.forEach { authorizer.dispatchableTarget(agentsService, owner, registration.agentName, it) }
    }

    /**
     * [validate]s a registration and builds its PENDING row, not yet inserted (id 0) and watching
     * nothing (`watchedProcessId` 0): the origin's live agent and owner, with the hop authorization
     * re-checked against them, and the TTL counted from now.
     */
    suspend fun pendingContinuation(
        origin: ProcessInfo?,
        originProcessId: Int,
        target: String,
        params: Map<String, String>,
        resumeParam: String,
        ttlSec: Int?,
    ): Continuation {
        validate(origin, originProcessId, target, resumeParam, params, ttlSec)
        val registration = questionsService.liveRegistration(originProcessId)
        val owner = origin?.owner
        if (!authorizer.canDispatchHop(owner, registration.agentName, target)) throw DispatchAgentNotFoundException(target)
        val effectiveTtl = ttlSec ?: tuning.dispatch.defaultTtlSec
        val now = tuning.nowSec()
        return Continuation(
            id = 0,
            watchedProcessId = 0,
            status = ContinuationStatus.PENDING,
            targetAgentName = target,
            // See Dispatch.secretInputKeys: the target's flags as they stand now, so a
            // later edit cannot expose a stored value when this fires. ADR-0052.
            secretInputKeys = agentsService.agents[target]?.secretEnvNames,
            // paramName counterpart — see Dispatch.secretParamNames.
            secretParamNames = agentsService.agents[target]?.secretParamNames,
            params = params,
            resumeParam = resumeParam,
            originProcessId = originProcessId,
            originAgentName = registration.agentName,
            expiresAt = now + effectiveTtl,
            createdAt = now,
            owner = owner,
        )
    }
}
