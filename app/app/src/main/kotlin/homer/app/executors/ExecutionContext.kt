package homer.app.executors

import homer.app.EnvConstants
import homer.app.SpanAttributes
import homer.app.config.ExecutionConfig
import homer.app.infra.DefaultTextCompiler
import homer.app.infra.ExecOutput
import homer.app.infra.FileOperations
import homer.app.infra.SecretRedactor
import homer.app.infra.ShellExecutor
import homer.app.infra.Workspace
import homer.app.models.Command
import homer.app.models.LlmAccounting
import io.opentelemetry.api.trace.Span
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Context for command execution; the session-scoped shell keeps the runner backend transparent.
data class ExecutionContext(
    val workspace: Workspace,
    val config: ExecutionConfig,
    val shell: ShellExecutor,
    val stdOut: Path,
    val stdErr: Path,
    // -1 = no associated process (e.g. agentdebug CLI runs); cost reporting becomes a no-op.
    val processId: Int = -1,
    // Empty = no associated agent (e.g. agentdebug); cost-cap checks fall through.
    val agentName: String = "",
    // -1 = no associated command index (e.g. agentdebug ad-hoc runs).
    val cmdIndex: Int = -1,
    // The owning process's owner (grants-based authorization, ADR-0038), so a
    // Command.RunAgent child run can inherit it. Null = no owner (e.g. agentdebug).
    val owner: String? = null,
    // Renders per-attempt stdOut/stdErr paths for LlmHarnessExecutor's retry loop (see Agent.artifactNameTemplate).
    val artifactNames: ArtifactNameResolver =
        ArtifactNameResolver(
            template = EnvConstants.DEFAULT_ARTIFACT_NAME_TEMPLATE,
            textCompiler = DefaultTextCompiler(),
            artifactsDir = workspace.config.artifacts,
            cmdIndex = cmdIndex,
            envProvider = { workspace.config.env },
        ),
    // Caps this step's own `timeout` (the run's soft deadline, and every stop step's hard
    // deadline minus its safety margin). Null = the command's own `timeout`. See ADR-0108.
    val timeoutOverrideSeconds: Long? = null,
    // When set, a command stopped by its timeout is SIGINTed and given this long to exit
    // before the SIGKILL path runs. Null = today's immediate SIGKILL. See ADR-0108.
    val interruptGrace: Duration? = null,
    // Whether this row is one of the agent's `onStop:` steps.
    val onStop: Boolean = false,
    // Facts the executors report back to the agent loop for the stop phase.
    val facts: StepFacts = StepFacts(),
)

/** What an executor learned about a step the agent loop needs afterwards. Per step, written by the executor that ran it. See ADR-0108. */
class StepFacts {
    var cliSessionId: String? = null
    var interruptedAccounting: LlmAccounting? = null
}

/** This step's effective timeout: the run's deadline cap when one applies, else the command's own. */
fun ExecutionContext.timeoutFor(command: Command): Duration = (timeoutOverrideSeconds ?: command.timeout).seconds

// Redactor for this run's secret values; every executor writing command text or output into a span
// must pass values through it, or a secret egresses to Langfuse in cleartext.
fun ExecutionContext.secretRedactor(): SecretRedactor = SecretRedactor.from(workspace.config.env, workspace.config.secretEnvNames)

/** This step's output files carrying [span]'s exec-loss sink, as every executor hands them to its shell call. */
fun ExecutionContext.execOutput(span: Span): ExecOutput = ExecOutput(stdOut, stdErr, execLoss = span.execLossSink())

/** Records the command's stdout on this span as `output.value` through [redactor], or a file pointer past the size cap. */
fun Span.setOutputValue(
    context: ExecutionContext,
    fileOperations: FileOperations,
    redactor: SecretRedactor,
) {
    val text = fileOperations.readTextBounded(context.stdOut, context.config.maxOutputSizeForTracing)
    if (text != null) {
        setAttribute(SpanAttributes.OUTPUT_VALUE, redactor.redact(text))
    } else {
        setAttribute(SpanAttributes.OUTPUT_VALUE, "Output too large to display, file path: ${context.stdOut}")
    }
}
