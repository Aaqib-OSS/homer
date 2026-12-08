package homer.app.infra

import homer.app.models.CommandResult
import homer.app.models.ExecLoss
import java.nio.file.Path
import kotlin.time.Duration

/**
 * Interface for shell command execution
 */
interface ShellExecutor {
    /** Runs [request], writing its output to [output]. */
    suspend fun cmd(
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult
}

/**
 * One command for a [ShellExecutor]: the argv, its stdin and exact env, and how long it may run. [interruptGrace] gives a
 * timed-out command SIGINT and that long to exit before SIGKILL; null kills at once (ADR-0108).
 */
data class ExecRequest(
    val command: List<String>,
    val timeout: Duration,
    val stdIn: String? = null,
    val env: Map<String, String> = emptyMap(),
    val interruptGrace: Duration? = null,
) {
    // Arguments, stdin and env values can carry rendered inputs or secrets: the executable, presence and names only.
    // ADR-0047 rule 7, CWE-532.
    override fun toString() =
        "ExecRequest(executable=${command.firstOrNull()}, timeout=$timeout, hasStdIn=${stdIn != null}, " +
            "envKeys=${env.keys}, interruptGrace=$interruptGrace)"
}

/** Where a command's output goes: [stdOutFilter] filters stdout lines before they reach [stdOut]; null keeps all (ADR-0063). */
data class ExecOutput(
    val stdOut: Path,
    val stdErr: Path,
    val stdOutFilter: OutputLineFilter? = null,
    /** Where the runner reports a lost exec channel; [ExecLossSink.NONE] for a runner that cannot lose one (ADR-0103). */
    val execLoss: ExecLossSink = ExecLossSink.NONE,
)

/** Where a runner reports why an exec channel ended without an exit status; the step's span records it (ADR-0103). */
fun interface ExecLossSink {
    fun record(loss: ExecLoss)

    companion object {
        /** The sink of every runner that cannot lose an exec channel: it records nothing. */
        val NONE: ExecLossSink = ExecLossSink { }
    }
}
