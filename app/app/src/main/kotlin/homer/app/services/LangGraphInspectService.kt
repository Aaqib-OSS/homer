package homer.app.services

import homer.app.infra.LangGraphTopologyLimits
import homer.app.models.Agent
import homer.app.models.Command
import homer.app.models.LangGraphGraphInfo
import homer.app.models.LangGraphTopology
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Runs the `homer_langgraph inspect` subprocess for one LangGraph command; the port
 * [LangGraphInspectService] declares. A test seam, because `LangGraphInspectServiceTest`
 * builds it from lambdas. See ADR-0083.
 */
fun interface GraphInspectRunner {
    suspend fun run(
        python: String,
        module: String,
        env: Map<String, String>,
        timeout: Duration,
    ): GraphInspectResult
}

sealed class GraphInspectResult {
    /** stdout of `inspect --json`. */
    data class Ok(
        val json: String,
    ) : GraphInspectResult()

    data class Err(
        val message: String,
    ) : GraphInspectResult()
}

/** JSON printed by `homer_langgraph inspect --json` (see the runtime's README.md). */
@Serializable
private data class InspectOutput(
    val mermaid: String? = null,
    val topology: LangGraphTopology? = null,
)

/**
 * Each `Command.LangGraph`'s topology (and the deprecated Mermaid source, ADR-0073) from a read-only
 * `homer_langgraph inspect --json` subprocess given the agent's `env` on an allowlisted base. A failed
 * command surfaces as [LangGraphGraphInfo.error]; every command gets an entry. See ADR-0027.
 */
class LangGraphInspectService(
    private val runner: GraphInspectRunner,
    private val timeout: Duration = 15.seconds,
    maxConcurrentInspects: Int = 4,
    private val maxQueueWait: Duration = 5.seconds,
    private val requestBudget: Duration = 30.seconds,
) {
    // Bounds the interpreters across requests, with a bounded wait; independent of
    // LangGraphRunStatusService's budget. See ADR-0027, ADR-0047 rules 4–5.
    private val inspectSlots = Semaphore(maxConcurrentInspects)
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun inspect(agent: Agent): List<LangGraphGraphInfo> {
        val commands = agent.commands.filterIsInstance<Command.LangGraph>()
        if (commands.isEmpty()) return emptyList()
        // One permit per request (ADR-0027). Set `acquired` right after acquire(), with no suspension
        // between: withTimeoutOrNull can return null with the permit taken, and trusting it leaks one.
        var acquired = false
        withTimeoutOrNull(maxQueueWait) {
            inspectSlots.acquire()
            acquired = true
        }
        if (!acquired) {
            return commands.map { LangGraphGraphInfo(label = it.label, module = it.module, error = BUSY_MESSAGE) }
        }
        return try {
            val budgetStart = TimeSource.Monotonic.markNow()
            commands.map { cmd -> inspectCommand(cmd, agent.env, budgetStart) }
        } finally {
            inspectSlots.release()
        }
    }

    // The remaining budget rides the subprocess timeout, whose wait is one blocking waitFor,
    // so a coroutine timeout would not stop it. See ADR-0027, ADR-0073.
    private suspend fun inspectCommand(
        cmd: Command.LangGraph,
        env: Map<String, String>,
        budgetStart: TimeMark,
    ): LangGraphGraphInfo {
        val remaining = requestBudget - budgetStart.elapsedNow()
        // A slice under one second cannot run the interpreter: the subprocess wait floors to whole
        // seconds (ADR-0073), so it is spent already. ADR-0027, ADR-0047 rule 4.
        if (remaining < minCommandSlice) return failed(cmd, BUDGET_MESSAGE)
        return when (val result = runner.run(cmd.python, cmd.module, env, minOf(timeout, remaining))) {
            is GraphInspectResult.Ok -> {
                graphInfo(cmd, result.json)
            }

            is GraphInspectResult.Err -> {
                failed(cmd, result.message)
            }
        }
    }

    private fun failed(
        cmd: Command.LangGraph,
        message: String,
    ): LangGraphGraphInfo = LangGraphGraphInfo(label = cmd.label, module = cmd.module, error = message)

    private fun graphInfo(
        cmd: Command.LangGraph,
        raw: String,
    ): LangGraphGraphInfo {
        val output =
            runCatching { json.decodeFromString<InspectOutput>(raw) }
                .getOrElse { return failed(cmd, "unparseable inspect output: ${it.message}") }
        val topology = output.topology ?: return failed(cmd, "inspect output has no graph topology")
        LangGraphTopologyLimits.violation(topology)?.let { return failed(cmd, it) }
        return LangGraphGraphInfo(label = cmd.label, module = cmd.module, topology = topology, mermaid = output.mermaid)
    }

    companion object {
        /** Reported per command when no inspect slot came free in time; retrying is safe. */
        const val BUSY_MESSAGE = "graph inspection is busy (too many concurrent requests) — retry"

        /** Reported per command the request budget did not reach; retrying is safe. */
        const val BUDGET_MESSAGE = "graph inspection budget exceeded — retry"

        /** Smallest remaining budget that still starts a command: the subprocess wait floors to whole seconds (ADR-0073). */
        private val minCommandSlice = 1.seconds
    }
}
