package homer.app.models

import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
data class HeartbeatResponse(
    val status: String = "ok",
    val version: String = "dev",
)

@Serializable
data class ServerStatusResponse(
    val startTime: String,
    val currentTime: String,
    val lastProcessId: Int,
)

@Serializable
data class ExecuteResponse(
    val processId: Int,
)

@Serializable
data class ProcessStatusResponse(
    val status: String,
)

@Serializable
data class ProcessInfoResponse(
    val id: Int,
    val status: String,
    val agentName: String,
    // The agent's group, read from the *current* agent definition at response time —
    // never stored on the process row. Null when the agent is ungrouped or gone.
    val group: String? = null,
    val history: List<ProcessHistoryEntry>,
    val executions: List<ExecutionInfoResponse>,
    val currentCommand: String? = null,
    val currentCommandStart: Long? = null,
    // Tag of the command running now (`cmd`, `claude`, `agent`, `langgraph`, ...); in-memory,
    // so null when nothing runs or after a restart.
    val currentCommandKind: String? = null,
    // Index of the command running now; in-memory, null when nothing runs or after a restart.
    val currentCommandIndex: Int? = null,
    val purgeAt: Long? = null, // Unix epoch seconds; null if not yet scheduled or process is active
    val inputParams: Map<String, String> = emptyMap(),
    val runner: RunnerStateResponse? = null,
    val costUsd: Double = 0.0,
    // 'cli' | 'session' | 'mixed': which pricing rung produced costUsd. See ADR-0061.
    val costSource: String = "cli",
    // Count of OPEN operator questions waiting on this process (ADR-0019).
    val openQuestions: Int = 0,
    val owner: String? = null,
    // Deep link to this run's Langfuse trace; null without a trace id or without both
    // `langfuse.serverUrl` and `langfuse.projectId` configured.
    val langfuseTraceUrl: String? = null,
    // Id of the run that caused this one; null at the root of a flow. See ADR-0058.
    val parentProcessId: Int? = null,
    // Id of the first run of this run's flow; null at the root itself. Filter a
    // whole flow with `?rootProcessId=`. See ADR-0058.
    val rootProcessId: Int? = null,
    // Whether server.maxRetainedArtifactBytes cut the retained-artifact set short
    // at the workspace purge. Null until a retention prune has run. See ADR-0053.
    val retainedTruncated: Boolean? = null,
    // Subject tags carried by this run: `key:value` strings resolved from inputs at
    // start and/or declared at run time. Filter runs by them with `?tag=`. See ADR-0060.
    val tags: List<String> = emptyList(),
    // Why the run failed before any command started (claim timeout, lock skip, run cap, full
    // queue); null otherwise. Names a blocking run only to a caller who may see it. ADR-0098.
    val failureReason: String? = null,
    // Why and where a graceful stop ended this run (cause, interrupted step, `onStop:` outcome);
    // null otherwise. The status is still `FAILED`. ADR-0108.
    val stop: RunStop? = null,
)

@Serializable
data class RunnerStateResponse(
    // Alias is admin-only (CWE-200, fail closed): null for a non-admin caller. See ADR-0077.
    val alias: String? = null,
    // Generic backend kind (`local` / `ssh` / `kubernetes` / `external` / `unknown`), always
    // emitted so a non-admin row keeps a backend label. Same mapping as `GET /api/v1/runners`.
    val type: String,
    val podName: String? = null,
    val podPhase: String,
    val createdAt: Long? = null,
    val readyAt: Long? = null,
    val endedAt: Long? = null,
    val startupFailure: PodStartupFailureResponse? = null,
    val termination: PodTerminationResponse? = null,
    val jobName: String? = null,
)

@Serializable
data class PodTerminationResponse(
    val reason: String,
    val message: String,
    // Whether the command had started when the exec channel was lost; null when unknown or not
    // an ExecChannelLost loss. See ADR-0103.
    val launched: Boolean? = null,
    /** Why the channel ended without an exit status; null when the termination recorded no loss. See ADR-0103. */
    val execLoss: ExecLoss? = null,
)

@Serializable
data class PodStartupFailureResponse(
    val reason: String,
    val message: String,
    val events: List<String>,
)

@Serializable
data class SweepDeletedPodResponse(
    val namespace: String,
    val name: String,
    val processId: Int? = null,
    // Alias is admin-only (CWE-200, fail closed): null for a non-admin caller. See ADR-0077.
    val runnerAlias: String? = null,
)

@Serializable
data class SweepDeletedJobResponse(
    val namespace: String,
    val name: String,
    val processId: Int? = null,
    // Alias is admin-only (CWE-200, fail closed): null for a non-admin caller. See ADR-0077.
    val runnerAlias: String? = null,
)

@Serializable
data class SweepStatusResponse(
    val ranAt: Long, // Unix epoch seconds, matching every other API timestamp
    val scanned: Int,
    val deleted: List<SweepDeletedPodResponse>,
    val errors: List<String>,
    // Null when no Job-mode kubernetes runner was swept. See ADR-0100.
    val deletedJobs: List<SweepDeletedJobResponse>? = null,
)

@Serializable
data class RunnerSummary(
    // Alias is admin-only (CWE-200, fail closed): null for a non-admin caller. See ADR-0077.
    val alias: String? = null,
    val type: String,
)

@Serializable
data class HealthResponse(
    val status: String = "ok",
    val runners: List<RunnerSummary>,
    val sweep: SweepStatusResponse? = null,
    // Admin maintenance mode: true while new starts are queued and cron is skipped. Read
    // from the in-memory flag, so polling this costs no database read. See ADR-0092.
    val maintenance: Boolean = false,
)

/** `GET`/`POST /api/v1/maintenance`: the admin maintenance-mode state. See ADR-0092. */
@Serializable
data class MaintenanceResponse(
    val enabled: Boolean,
    // Epoch seconds the mode was turned on; null while off, and null for a mode that was
    // already on when this process booted (the toggle time is not persisted).
    val since: Long? = null,
    // Starts waiting in the queue right now.
    val queued: Int = 0,
)

/** `POST /api/v1/maintenance` body. An unknown key or a non-boolean `enabled` is rejected with 400. */
@Serializable
data class SetMaintenanceRequest(
    val enabled: Boolean,
)

@Serializable
data class LivenessResponse(
    val status: String = "alive",
)

@Serializable
data class ReadinessResponse(
    val status: String,
)

@Serializable
data class ProcessListResponse(
    val processes: List<ProcessInfoResponse>,
    val total: Int, // Total count before pagination
    val offset: Int, // Offset applied
    val limit: Int, // Limit applied
)

@Serializable
data class ProcessHistoryEntry(
    val timestamp: Long,
    val status: String,
)

@Serializable
data class ExecutionInfoResponse(
    val label: String,
    val start: Long,
    val end: Long,
    val resultCode: Int,
    val stdOut: String?,
    val stdErr: String?,
    val errMsg: String?,
    val skipped: Boolean = false,
    val llmAccounting: LlmAccounting? = null,
    val kind: String = "",
    // Why a graceful stop interrupted this step (`step_timeout`, `run_deadline`); null when
    // it was not interrupted. See ADR-0108.
    val stoppedBy: String? = null,
    // Whether this entry is one of the agent's `onStop:` steps.
    val onStop: Boolean = false,
    // The command's index in the agent's `commands`; null for rows written before it existed.
    val commandIndex: Int? = null,
)

data class CommandResult(
    val exitCode: Int,
    val stdOut: Path,
    val stdErr: Path,
    // Set only by LlmHarnessExecutor (Claude/Codex): how this command's spend was priced. See ADR-0061.
    val llmAccounting: LlmAccounting? = null,
)

@Serializable
data class AgentsListResponse(
    val agents: List<AgentInfo>,
)

@Serializable
data class CronInfo(
    val expression: String,
    val timezone: String,
    // False when `cron.enabled` resolved to false: the schedule is off, the agent stays runnable by hand.
    val enabled: Boolean = true,
    val nextRunAt: Long?,
    val lastRunAt: Long?,
    val lastRunProcessId: Int?,
)

@Serializable
data class AgentInfo(
    val name: String,
    val description: String? = null,
    // The agent's optional group label, null when unset. The console renders one
    // tab per distinct non-null value; ungrouped agents appear under "All" only.
    val group: String? = null,
    // Declared inputs. `queryParams` is the alias older clients read; the list endpoint
    // must send both or a migrated agent shows no parameters. ADR-0031.
    val inputs: List<Param>? = null,
    val queryParams: List<Param>? = null,
    val scriptCount: Int,
    val cron: CronInfo? = null,
    val writable: Boolean = true,
) {
    companion object {
        /**
         * Maps a loaded [Agent] to its API summary: the single source of truth for the `GET /agents`
         * mapping, so route and tests can't drift. A secret input's `default` and `values` are dropped,
         * not masked — any grant-holder reads this summary. See ADR-0071.
         */
        fun from(
            name: String,
            agent: Agent,
            cron: CronInfo? = null,
        ): AgentInfo =
            AgentInfo(
                name = name,
                description = agent.description,
                group = agent.group,
                inputs = agent.inputs?.map { it.redactedForSummary() },
                // The `queryParams` alias stays populated for older clients. ADR-0031.
                queryParams = @Suppress("DEPRECATION") agent.queryParams?.map { it.redactedForSummary() },
                scriptCount = agent.commands.size,
                cron = cron,
                writable = agent.writable,
            )

        /** The [Param] shape served by `GET /agents`: a secret input carries no `default` or `values`. */
        private fun Param.redactedForSummary(): Param = if (secret) copy(default = null, values = null) else this
    }
}

@Serializable
data class ErrorResponse(
    val err: Int = 1,
    val msg: String,
)

@Serializable
data class LoginRequest(
    val username: String,
    val password: String,
) {
    init {
        // Caps field sizes so an oversized login body cannot burden bcrypt verify or the JSON decoder. CWE-400.
        require(username.length <= MAX_USERNAME_LEN) {
            "LoginRequest.username must be <= $MAX_USERNAME_LEN chars; got ${username.length}"
        }
        require(password.length <= MAX_PASSWORD_LEN) {
            "LoginRequest.password must be <= $MAX_PASSWORD_LEN chars; got ${password.length}"
        }
    }

    companion object {
        const val MAX_USERNAME_LEN: Int = 256
        const val MAX_PASSWORD_LEN: Int = 1024
    }
}

@Serializable
data class LoginResponse(
    val username: String,
)

@Serializable
data class MeResponse(
    val username: String,
    val role: String?,
    val grants: List<Grant>,
)

/** `GET /api/v1/auth/methods`: which interactive login methods this instance offers. */
@Serializable
data class AuthMethodsResponse(
    val password: Boolean,
    val oidc: AuthMethodsOidc? = null,
)

/** The OIDC login button's label; no issuer or client details are exposed (ADR-0120). */
@Serializable
data class AuthMethodsOidc(
    val label: String,
)

@Serializable
data class CostsResponse(
    val globalUsdLast60s: Double,
    val globalCapUsdPerMin: Double? = null,
    val perAgentUsdLast24h: Map<String, Double>,
    val perAgentCapUsdPerDay: Map<String, Double>,
    val snapshotAtSec: Long,
    val costTrackedTagKeys: List<String> = emptyList(),
)

@Serializable
data class MonthlyCostsResponse(
    val month: String,
    val perAgentUsd: Map<String, Double>,
    val totalUsd: Double,
    val availableMonths: List<String>,
)

@Serializable
data class TotalCostsResponse(
    val perAgentUsd: Map<String, Double>,
    val totalUsd: Double,
)

@Serializable
data class CostByTagResponse(
    val key: String,
    val valuesUsd: Map<String, Double>,
    val totalUsd: Double,
    // True when more runs carried this tag than the repository's row bound summed —
    // see ADR-0062's amendment.
    val truncated: Boolean = false,
)
