package homer.app.services

import homer.app.exceptions.InvocationCycleDetectedException
import homer.app.exceptions.InvocationDepthExceededException
import homer.app.models.Agent
import homer.app.models.Command

/**
 * The request-boundary refusals every start runs before a process row exists: the invocation cycle
 * and depth checks, the cost-cap preflight (ADR-0007) and the cooldown gate (ADR-0051, ADR-0106).
 * Split out of `AgentRunStarter` so a start path reads as its own ordering (root CLAUDE.md section 2).
 */
internal class RunPreflight(
    private val maxInvocationDepth: Int,
    private val costMeter: CostMeter,
    private val cooldownGate: CooldownGate,
) {
    /**
     * Cycle, depth, cost cap and cooldown, in that order. [withCooldown] false leaves the cooldown to
     * [checkKeyedCooldown], once the start has rendered its key from the resolved inputs. See ADR-0106.
     */
    suspend fun check(
        agent: Agent,
        invocationChain: List<String>,
        withCooldown: Boolean = true,
    ) {
        if (agent.name in invocationChain) {
            throw InvocationCycleDetectedException(agent.name, invocationChain)
        }
        if (invocationChain.size + 1 > maxInvocationDepth) {
            throw InvocationDepthExceededException(agent.name, maxInvocationDepth, invocationChain)
        }
        // Cost cap is checked at the request boundary so a refusal reaches the caller; agents
        // with no LLM command cannot accrue spend and are skipped. See ADR-0007.
        if (agent.commands.any { it is Command.LlmCommand }) {
            costMeter.checkCaps(agent.name)
        }
        if (withCooldown) cooldownGate.check(agent)
    }

    /** The cooldown refusal for a start whose [cooldownKey] is a template over its resolved inputs. ADR-0106. */
    suspend fun checkKeyedCooldown(
        agent: Agent,
        cooldownKey: String?,
    ) = cooldownGate.check(agent, cooldownKey)
}
