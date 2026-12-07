package homer.app.services

import homer.app.infra.toolResult
import homer.app.models.Agent
import homer.app.models.ProcessStatus
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What an MCP-started run reports back: its id and status right away, or — when the caller passed
 * `_wait` — its final status, cost and artifacts once it reaches a terminal state. See ADR-0018.
 */
internal class McpRunOutcome(
    private val processManager: ProcessManager,
    private val artifactService: ArtifactService,
    private val processEventBroadcaster: ProcessEventBroadcaster,
) {
    /** The `_wait`-less result: the run's id and current status, with a hint to poll. */
    suspend fun startedResult(
        agent: Agent,
        processId: Int,
    ): CallToolResult {
        val status = processManager.getProcessStatus(processId)
        return toolResult(
            "Started agent '${agent.name}': run $processId is ${status.name}. " +
                "Poll with get_run_info, or pass _wait to block until it finishes.",
            buildJsonObject {
                put("runId", processId)
                put("status", status.name)
            },
        )
    }

    /** Waits up to [waitSec] for the run, then reports its status, cost and artifacts. */
    suspend fun finishedResult(
        agent: Agent,
        processId: Int,
        waitSec: Long,
    ): CallToolResult {
        val finished = awaitTerminalStatus(processId, waitSec)
        val info =
            processManager.getProcessInfo(processId)
                ?: error("Process $processId disappeared while waiting")
        val artifacts =
            artifactService
                .listArtifacts(processId)
                .getOrNull()
                ?.files
                .orEmpty()
        val structured =
            buildJsonObject {
                put("runId", processId)
                put("status", info.status.name)
                put("costUsd", info.costUsd)
                put(
                    "artifacts",
                    buildJsonArray {
                        artifacts.forEach { entry ->
                            add(
                                buildJsonObject {
                                    put("path", entry.path)
                                    put("size", entry.size)
                                },
                            )
                        }
                    },
                )
            }
        val text =
            if (finished) {
                "Agent '${agent.name}' run $processId finished with status ${info.status.name} " +
                    "(cost $${info.costUsd}, ${artifacts.size} artifact(s))."
            } else {
                "Agent '${agent.name}' run $processId is still ${info.status.name} after ${waitSec}s. " +
                    "Poll with get_run_info(runId=$processId)."
            }
        return toolResult(text, structured)
    }

    /**
     * True once the run is terminal within [waitSec] seconds, false on timeout. Status events are merged
     * with a 2 s poll, which covers the subscribe race and `DROP_OLDEST` loss. See ADR-0018.
     */
    private suspend fun awaitTerminalStatus(
        processId: Int,
        waitSec: Long,
    ): Boolean =
        withTimeoutOrNull(waitSec * 1000) {
            merge(
                processEventBroadcaster
                    .subscribe()
                    .filterIsInstance<ProcessEvent.StatusChanged>()
                    .filter { it.processId == processId }
                    .map { },
                flow {
                    while (true) {
                        delay(POLL_FALLBACK_MS)
                        emit(Unit)
                    }
                },
            )
                // The initial check runs inside this collection, after the subscription is live:
                // checking before subscribing would miss an event landing in between.
                .onStart { emit(Unit) }
                .map { processManager.getProcessStatus(processId) }
                .first { it in TERMINAL_STATUSES }
        } != null

    private companion object {
        private const val POLL_FALLBACK_MS = 2_000L
        private val TERMINAL_STATUSES =
            setOf(
                ProcessStatus.FINISHED,
                ProcessStatus.FAILED,
                ProcessStatus.KILLED,
            )
    }
}
