package homer.app.services

import homer.app.infra.AgentInputResolver
import homer.app.infra.hookControlParams
import homer.app.infra.reservedControlParams
import homer.app.models.Agent
import homer.app.models.ProcessInfo
import homer.app.models.RunStartRequest
import io.opentelemetry.api.common.Attributes
import org.slf4j.Logger

/** What a claimed record's re-check found: the loaded [agent], or the gate that refused it. */
internal sealed interface DerivedTargetCheck {
    data class Ready(
        val agent: Agent,
    ) : DerivedTargetCheck

    /** The target agent is no longer loaded. */
    data object NotLoaded : DerivedTargetCheck

    /** The hop from the record's origin agent to the target is no longer authorized. */
    data object NotAuthorized : DerivedTargetCheck

    /** The target is no longer opted in via `dispatch.enabled`. */
    data object NotOptedIn : DerivedTargetCheck
}

/** The target's secret snapshot captured at registration: envNames (v16) and paramNames (v17). ADR-0052. */
internal data class RegistrationSecretSnapshot(
    val envNames: Set<String> = emptySet(),
    val paramNames: Set<String>? = null,
)

/**
 * The start paths a server derives the parent for: the re-check of a claimed record's target, the origin
 * inputs a fire inherits (ADR-0101), the flow-root gate on the owner (CWE-200, ADR-0058) and the start
 * itself. Every start here passes `serverDerivedParent`, so a live parent admits it. See ADR-0092.
 */
internal class DerivedRunStarter(
    private val agentsService: AgentsService,
    private val authorizer: Authorizer,
    private val agentRunStarter: AgentRunStarter,
    private val agentInputResolver: AgentInputResolver,
    private val processManager: ProcessManager,
    private val logger: Logger,
) {
    /**
     * Re-checks the target [targetAgentName] of a claimed record against the owner and the dispatching
     * agent. A dispatch also requires the opt-in; a hook is not a dispatch, so it passes `false`.
     */
    fun checkTarget(
        targetAgentName: String,
        owner: String?,
        dispatchingAgent: String,
        requireOptIn: Boolean = true,
    ): DerivedTargetCheck {
        val agent = agentsService.agents[targetAgentName] ?: return DerivedTargetCheck.NotLoaded
        if (!authorizer.canDispatchHop(owner, dispatchingAgent, targetAgentName)) return DerivedTargetCheck.NotAuthorized
        if (requireOptIn && agent.dispatch?.enabled != true) return DerivedTargetCheck.NotOptedIn
        return DerivedTargetCheck.Ready(agent)
    }

    /**
     * The origin a claimed dispatch or continuation row names, with the lazy row read a fire needs.
     * Built here so [processManager] stays the one place the read comes from.
     */
    fun originRun(
        id: Int,
        agentName: String,
        owner: String?,
    ): OriginRun = OriginRun(id, agentName, owner) { processManager.getProcessInfo(id) }

    /**
     * Starts a run for a claimed dispatch or continuation: [agent] with [params] and the [payloadParam]→
     * [payload] pair merged over [origin]'s stored inputs. [label] prefixes the inheritance warning.
     */
    suspend fun startInheriting(
        origin: OriginRun,
        agent: Agent,
        params: Map<String, String>,
        payloadParam: String,
        payload: suspend () -> String,
        secretSnapshot: RegistrationSecretSnapshot,
        source: String,
        label: String,
    ): Int {
        // Translate the paramName snapshot through the target's current definition and add it to
        // the literal envName snapshot, never replacing it. ADR-0052 (CWE-200).
        val repointedSecretEnvNames =
            agent.effectiveInputs
                .orEmpty()
                .filter { it.paramName in secretSnapshot.paramNames.orEmpty() }
                .map { it.envName }
                .toSet()
        // With `inheritInputs`, the origin run's stored inputs ride under the params, so a resumed
        // segment keeps its lock-key subject and fromInputs tags. See ADR-0101.
        val inherited = inheritedOriginInputs(origin, agent, label, logger)
        val inputParams = inherited.params + params + (payloadParam to payload())
        return agentRunStarter.start(
            RunStartRequest(
                agent = agent,
                invocationChain = emptyList(),
                source = source,
                owner = origin.owner,
                parentProcessId = origin.id,
                // The root is gated on the owner's visibility: a foreign flow-root id reaches no
                // row, env or span (CWE-200, ADR-0058).
                rootProcessId = processManager.visibleOriginRootProcessId(origin.id, origin.owner, authorizer),
                resolveInputs = {
                    // Stored inherited values are already transformed — validate, never re-transform.
                    agentInputResolver.resolveFromParams(
                        inputParams,
                        agent,
                        skipTransformFor = inherited.storedParamNames(params.keys + payloadParam),
                    ) + reservedControlParams(inputParams)
                },
            ),
            extraSecretInputKeys = secretSnapshot.envNames + inherited.secretInputKeys + repointedSecretEnvNames,
            // The origin asked for this start: while it is `WORKING` the start is admitted and
            // skips the maintenance queue. ADR-0092.
            serverDerivedParent = true,
        )
    }

    /**
     * Starts [agent] at once for the live origin [originProcessId], on a fresh invocation chain, recording
     * the referer on the run's span. The origin must be live; the target opted in via `dispatch.enabled`.
     * See ADR-0022.
     */
    suspend fun startDispatchNow(
        originProcessId: Int,
        originAgentName: String,
        agent: String,
        params: Map<String, String>,
    ): Int {
        val owner = processManager.getProcessInfo(originProcessId)?.owner
        val target = authorizer.dispatchableTarget(agentsService, owner, originAgentName, agent)
        val refererAttributes =
            Attributes
                .builder()
                .put("referer.process.id", originProcessId.toLong())
                .put("referer.agent.name", originAgentName)
                .build()
        return agentRunStarter.start(
            RunStartRequest(
                agent = target,
                invocationChain = emptyList(),
                source = "dispatch",
                owner = owner,
                parentProcessId = originProcessId,
                // Same root-visibility gate as a fire: the run carries the owner's grant (CWE-200, ADR-0058).
                rootProcessId = processManager.visibleOriginRootProcessId(originProcessId, owner, authorizer),
                resolveInputs = { agentInputResolver.resolveFromParams(params, target) },
            ),
            extraAttributes = refererAttributes,
            // The origin, proved live by the caller, makes this dispatch. ADR-0092.
            serverDerivedParent = true,
        )
    }

    /**
     * [startDispatchNow]'s checks without the start: dispatchable and authorized target, resolvable
     * [params]. A multi-run request checks every entry before it starts any. See ADR-0026.
     */
    suspend fun validateDispatchNow(
        originProcessId: Int,
        originAgentName: String,
        agent: String,
        params: Map<String, String>,
    ) {
        val owner = processManager.getProcessInfo(originProcessId)?.owner
        val target = authorizer.dispatchableTarget(agentsService, owner, originAgentName, agent)
        agentInputResolver.resolveFromParams(params, target)
    }

    /**
     * Starts a hook's [target], extending [declaringAgent]'s invocation chain and carrying the metadata
     * [params]. The child's root is the triggering run's own root, dropped when [owner] cannot see it.
     * See ADR-0107.
     */
    suspend fun startHook(
        target: Agent,
        declaringAgent: String,
        owner: String?,
        processId: Int,
        triggeringRun: ProcessInfo?,
        params: Map<String, String>,
    ): Int =
        agentRunStarter.start(
            RunStartRequest(
                agent = target,
                // The declaring agent is the chain this fire extends, so the start preflight's cycle
                // check refuses a hook that would re-enter it. See ADR-0008.
                invocationChain = listOf(declaringAgent),
                source = "hook",
                owner = owner,
                parentProcessId = processId,
                // From the triggering run: a rootless run is the flow root; a root the owner cannot see
                // is dropped, never replaced by the run's id (CWE-200, ADR-0058, ADR-0107).
                rootProcessId =
                    triggeringRun?.let { info ->
                        if (info.rootProcessId == null) {
                            info.id
                        } else {
                            processManager.visibleRootProcessId(owner, authorizer, info.rootProcessId)
                        }
                    },
                // The metadata is merged back over the declared defaults: the resolver emits only
                // declared inputs, and these names are reserved. See ADR-0107.
                resolveInputs = { agentInputResolver.resolveFromParams(emptyMap(), target) + hookControlParams(params) },
            ),
            // The origin link is server-derived, so a hook fired while its run is still
            // CREATED/WORKING is admitted rather than parked. ADR-0092.
            serverDerivedParent = true,
        )
}
