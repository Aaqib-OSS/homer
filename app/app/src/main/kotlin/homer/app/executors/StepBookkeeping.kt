package homer.app.executors

import homer.app.EnvConstants
import homer.app.SpanAttributes
import homer.app.exceptions.CommandExecutionException
import homer.app.infra.DefaultTextCompiler
import homer.app.infra.ExecLossSink
import homer.app.infra.FileOperations
import homer.app.infra.ResultToEnvMapper
import homer.app.infra.SecretRedactor
import homer.app.infra.TelemetryService
import homer.app.infra.WhenEvaluator
import homer.app.infra.Workspace
import homer.app.models.Agent
import homer.app.models.Command
import homer.app.models.CommandResult
import homer.app.models.ExecLoss
import homer.app.models.ExecutionInfo
import homer.app.models.StopReason
import homer.app.models.kind
import homer.app.runners.RunnerSession
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Context
import java.nio.file.Path
import kotlin.io.path.relativeTo

/**
 * Step [index]'s artifact names and attempt-0 paths, the default stem's when [agent]'s own template
 * fails to render; that failure is returned for the step's try to rethrow.
 */
internal fun stepArtifacts(
    agent: Agent,
    textCompiler: DefaultTextCompiler,
    workspace: Workspace,
    index: Int,
): StepArtifacts {
    val artifactNames =
        ArtifactNameResolver(
            template = agent.artifactNameTemplate,
            textCompiler = textCompiler,
            artifactsDir = workspace.config.artifacts,
            cmdIndex = index,
            envProvider = { workspace.config.env },
            secrets = ArtifactStemSecrets.of(workspace.config.env, workspace.config.secretEnvNames),
        )
    // A stem validation failure (its env is attacker-influenced, ADR-0047 rule 2) is rethrown inside
    // the step's try, so the step still gets its row, a closed span and a cleared current command.
    val artifactNameFailure = runCatching { artifactNames.stdOut(0) to artifactNames.stdErr(0) }
    val (stdOut, stdErr) =
        artifactNameFailure.getOrElse {
            // The agent's own template failed to render — fall back to the
            // default stem (never attacker-influenced: only HMR_CMD_INDEX).
            val defaultStem =
                textCompiler.replaceArguments(
                    EnvConstants.DEFAULT_ARTIFACT_NAME_TEMPLATE,
                    mapOf(EnvConstants.CMD_INDEX to index.toString()),
                )
            workspace.config.artifacts.resolve("$defaultStem.out") to
                workspace.config.artifacts.resolve("$defaultStem.err")
        }
    return StepArtifacts(artifactNames, artifactNameFailure, stdOut, stdErr)
}

/** The span one command's execution is recorded under, parented to the run's own span. */
internal fun startCommandSpan(
    telemetryService: TelemetryService,
    parentContext: Context,
    session: RunnerSession,
    index: Int,
    command: Command,
): Span {
    val commandSpan =
        telemetryService.tracer
            .spanBuilder("command_execution_${index + 1}")
            .setParent(parentContext)
            .startSpan()
    commandSpan.setAttribute(SpanAttributes.RUNNER_ALIAS, session.runnerAlias)
    // The step's name next to the span's index: a script step's span is the only place it appears.
    commandSpan.setAttribute("command.label", command.label)
    session.metadata.forEach { (key, value) -> commandSpan.setAttribute(key, value) }
    return commandSpan
}

/**
 * The sink recording a runner's lost exec channel on [this] span: one event per loss, and the loss's fields as
 * attributes, where a later loss overwrites the fields it carries — an attribute OTel merges, never clears (ADR-0103).
 */
internal fun Span.execLossSink(): ExecLossSink = ExecLossSink { loss -> recordExecLoss(loss) }

private fun Span.recordExecLoss(loss: ExecLoss) {
    val attributes = execLossAttributes(loss)
    addEvent(SpanAttributes.EXEC_LOSS_EVENT, attributes)
    setAllAttributes(attributes)
}

private fun execLossAttributes(loss: ExecLoss): Attributes {
    val builder = Attributes.builder()
    builder.put(SpanAttributes.EXEC_LOSS_KIND, loss.kind)
    loss.closeCode?.let { builder.put(SpanAttributes.EXEC_LOSS_CLOSE_CODE, it.toLong()) }
    builder.put(SpanAttributes.EXEC_LOSS_CLOSE_REASON, loss.closeReason)
    loss.status?.let {
        builder.put(SpanAttributes.EXEC_LOSS_STATUS, it.status)
        builder.put(SpanAttributes.EXEC_LOSS_STATUS_REASON, it.reason)
        builder.put(SpanAttributes.EXEC_LOSS_STATUS_MESSAGE, it.message)
        builder.put(SpanAttributes.EXEC_LOSS_STATUS_CAUSES, it.causes.joinToString("; "))
    }
    builder.put(SpanAttributes.EXEC_LOSS_CHANNEL_OPEN_MS, loss.channelOpenMs)
    builder.put(SpanAttributes.EXEC_LOSS_STDOUT_BYTES, loss.stdoutBytes)
    builder.put(SpanAttributes.EXEC_LOSS_STDERR_BYTES, loss.stderrBytes)
    builder.put(SpanAttributes.EXEC_LOSS_STDIN_CLOSED, loss.stdinClosed)
    loss.stdinClosedBeforeEndMs?.let { builder.put(SpanAttributes.EXEC_LOSS_STDIN_CLOSED_BEFORE_END_MS, it) }
    return builder.build()
}

/** The command's `when` predicate evaluated on [session] against the current env; null when it has none.
 *  A channel lost while the predicate runs lands on [span], the same span the command's own exec reports to. */
internal suspend fun evaluateWhen(
    workspace: Workspace,
    command: Command,
    session: RunnerSession,
    index: Int,
    fileOperations: FileOperations,
    span: Span,
): WhenEvaluator.Result? {
    val clause = command.whenClause ?: return null
    return WhenEvaluator(
        shell = session.shell,
        artifactsDir = workspace.config.artifacts,
        fileOperations = fileOperations,
        execLoss = span.execLossSink(),
    ).evaluate(clause, workspace.config.env, index)
}

/**
 * The next step's current-command label and start time [now], or null when this
 * step ends the run or has no successor. Both the success path (via
 * [shouldStopAfter]) and the skip path share this one handover.
 */
internal fun nextBoundary(
    nextCommand: Command?,
    stop: Boolean,
    now: Long,
): Pair<String, Long>? {
    if (stop || nextCommand == null) return null
    return nextCommand.label to now
}

/**
 * True when the outcome ends the run, so the boundary clears the current command: always on a
 * Failure (the catch rethrows whatever `continueIfFail` says), and on a `finishExitCode` match
 * unless `continueIfFail`.
 */
private fun shouldStopAfter(
    outcome: CommandOutcome,
    command: Command,
): Boolean =
    when (outcome) {
        is CommandOutcome.Failure -> true
        is CommandOutcome.Success -> !command.continueIfFail && outcome.isFinishCode
    }

/**
 * Records [run]'s ExecutionInfo for [ending] and ends its span; returns the next step's start
 * time when one starts now.
 */
internal suspend fun completeCommand(
    run: StepRun,
    ending: StepEnding,
    stepRecords: StepRecords,
    processId: Int,
    artifactsDir: Path,
): Long? {
    val (index, command, nextCommand, startTime, commandSpan, stdOut, stdErr, _, onStop) = run
    val endTime = run.executionContext.config.nowEpochSec()
    // A retried attempt may write other files than attempt 0: the result's paths, else the tracked
    // per-attempt ones (the last attempt threw), else attempt 0 (the executor never ran).
    val recordedStdOut =
        ending.executedResult?.stdOut ?: stepRecords.getCommandArtifacts(processId, index)?.stdOut ?: stdOut
    val recordedStdErr =
        ending.executedResult?.stdErr ?: stepRecords.getCommandArtifacts(processId, index)?.stdErr ?: stdErr
    val executionInfo =
        ExecutionInfo(
            label = command.label,
            start = startTime,
            end = endTime,
            resultCode = ending.outcome.exitCode,
            stdOut = recordedStdOut.relativeTo(artifactsDir),
            stdErr = recordedStdErr.relativeTo(artifactsDir),
            errMsg = (ending.outcome as? CommandOutcome.Failure)?.errMsg,
            outputTruncated = (ending.outcome as? CommandOutcome.Failure)?.outputTruncated ?: false,
            // A step a graceful stop interrupted returns no result; its executor left the charge here,
            // so the step still carries what the CLI spent. ADR-0108.
            llmAccounting = ending.executedResult?.llmAccounting ?: run.executionContext.facts.interruptedAccounting,
            kind = command.kind,
            stoppedBy = ending.stoppedBy?.wire,
            onStop = onStop,
            commandIndex = index,
        )
    // The current command clears unless the next step starts now; success and skip share
    // nextBoundary, so the two paths cannot drift.
    val next = nextBoundary(nextCommand, stop = shouldStopAfter(ending.outcome, command), now = endTime)
    stepRecords.completeStep(processId, executionInfo, next?.first, next?.second)
    commandSpan.end()
    return next?.second
}

/** A step's ending: how it came out, the result its executor returned (null before it ran), and why a graceful stop interrupted it. */
internal data class StepEnding(
    val outcome: CommandOutcome,
    val executedResult: CommandResult?,
    val stoppedBy: StopReason?,
)

/** The `when`-predicate evaluation failure [whenResult] describes, with its operator-authored text redacted. */
internal fun evalError(
    command: Command,
    whenResult: WhenEvaluator.Result.EvalError,
    redactor: SecretRedactor,
): CommandExecutionException =
    CommandExecutionException(
        message =
            "when-predicate evaluation failed for '${redactor.redact(whenResult.expression)}': " +
                redactor.redact(whenResult.stderrSummary),
        exitCode = whenResult.exitCode,
        command = redactor.redact(command.toString()),
    )

/** The env [result] maps to, recorded on [span] with its values redacted. */
internal fun recordResultEnv(
    command: Command,
    result: CommandResult,
    redactor: SecretRedactor,
    span: Span,
    fileOperations: FileOperations,
): Map<String, String> {
    val envFromResult =
        ResultToEnvMapper(result, fileOperations).mapToEnv(
            command.resultEnvParam,
        )
    span.setAttribute(
        "output.env",
        redactor.redact(envFromResult.map { "${it.key}=${it.value}" }.joinToString(", ")),
    )
    return envFromResult
}
