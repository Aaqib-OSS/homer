package homer.app.services

import homer.app.config.ContinuationTuning
import homer.app.exceptions.ValidationException
import homer.app.infra.validatePayloadParam
import homer.app.models.DispatchRegistration

/**
 * The gates a completion continuation passes before its row is written: the shared dispatch registration
 * gate [DispatchTargetGate.check], plus the join's `maxJoinSubs` and the ADR-0052 secret snapshot. ADR-0023, ADR-0026.
 */
internal class ContinuationRegistrationGate(
    private val targetGate: DispatchTargetGate,
    private val questionsService: QuestionsService,
    private val agentsService: AgentsService,
    private val authorizer: Authorizer,
    private val tuning: ContinuationTuning = ContinuationTuning(),
) {
    /** The origin agent, owner and TTL a registration check resolved; the row records the owner. */
    private data class Registration(
        val originAgentName: String,
        val owner: String?,
        val effectiveTtl: Int,
    )

    /**
     * Checks everything [ContinuationService.create] does before its insert, throwing what it would, and
     * returns the owner the row records. A caller starting a sub first must call it, so a 4xx leaves no
     * untracked run. See ADR-0023, ADR-0026, ADR-0039.
     */
    suspend fun check(
        registration: ContinuationRegistration,
    ): String? = checkRegistration(registration).owner

    /**
     * [check], a sub count of 1..`maxJoinSubs`, and every sub agent's dispatchability and hop authorization.
     * Call it before starting any sub, so a 4xx leaves none untracked. See ADR-0026, ADR-0039.
     */
    suspend fun validateJoin(
        registration: ContinuationRegistration,
        subAgents: List<String>,
    ) {
        val owner = check(registration)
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
        val originAgentName = questionsService.liveRegistration(registration.originProcessId).agentName
        subAgents.forEach { authorizer.dispatchableTarget(agentsService, owner, originAgentName, it) }
    }

    /**
     * [check]s a registration and builds its PENDING row, not yet inserted (id 0) and watching
     * nothing (`watchedProcessId` 0): the origin's live agent and the owner the check returned, with
     * the TTL counted from now.
     */
    suspend fun pendingContinuation(
        registration: ContinuationRegistration,
    ): Continuation {
        val checked = checkRegistration(registration)
        val now = tuning.nowSec()
        return Continuation(
            id = 0,
            watchedProcessId = 0,
            status = ContinuationStatus.PENDING,
            targetAgentName = registration.target,
            // See Dispatch.secretInputKeys: the target's flags as they stand now, so a
            // later edit cannot expose a stored value when this fires. ADR-0052.
            secretInputKeys = agentsService.agents[registration.target]?.secretEnvNames,
            // paramName counterpart — see Dispatch.secretParamNames.
            secretParamNames = agentsService.agents[registration.target]?.secretParamNames,
            params = registration.params,
            resumeParam = registration.resumeParam,
            originProcessId = registration.originProcessId,
            originAgentName = checked.originAgentName,
            expiresAt = now + checked.effectiveTtl,
            createdAt = now,
            owner = checked.owner,
        )
    }

    /** The shared gate [DispatchTargetGate.check] over the origin's live registration, [ContinuationRegistration.resumeParam] validated first. */
    private suspend fun checkRegistration(
        registration: ContinuationRegistration,
    ): Registration {
        val live = questionsService.liveRegistration(registration.originProcessId)
        validatePayloadParam(registration.resumeParam, "resumeParam", registration.params)
        val effectiveTtl = registration.ttlSec ?: tuning.dispatch.defaultTtlSec
        val owner =
            targetGate
                .check(
                    DispatchRegistration(
                        originProcessId = registration.originProcessId,
                        agent = registration.target,
                        answerParam = registration.resumeParam,
                        params = registration.params,
                        ttlSec = effectiveTtl,
                    ),
                    originAgentName = live.agentName,
                    effectiveTtl = effectiveTtl,
                    label = "Continuation",
                ).owner
        return Registration(live.agentName, owner, effectiveTtl)
    }
}
