package homer.app.executors.llm

import homer.app.executors.ExecutionContext
import homer.app.executors.StepRecords
import homer.app.infra.LlmCostResolver
import homer.app.models.Command
import homer.app.models.CommandResult
import homer.app.models.LlmAccounting
import io.opentelemetry.api.trace.Span
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.nio.file.Path

/**
 * [LlmHarnessExecutor]'s per-attempt recording: the outcome shaping, the pricing and cost accounting
 * (ADR-0061, ADR-0089) and the telemetry hand-off, behind one collaborator so the executor keeps only its
 * retry and escalation loop (root CLAUDE.md section 2).
 */
class LlmAttemptRecording<C>(
    harness: LlmHarness<C>,
    telemetry: LlmStepTelemetry,
    stepRecords: StepRecords,
    costRecorder: CostRecorder,
    settlementScope: CoroutineScope,
    llmCostResolver: LlmCostResolver,
) where C : Command, C : Command.LlmCommand {
    /** The harness-named category every line of one attempt's execution logs under (ADR-0117). */
    internal val logger: Logger = LoggerFactory.getLogger("homer.app.executors.llm.${harness.id}")
    private val output = LlmAttemptOutput(harness, logger)
    private val accounting =
        LlmAttemptAccounting(LlmAttemptPricing(harness, llmCostResolver, logger), stepRecords, costRecorder, settlementScope, logger)
    private val telemetryHandOff = LlmTelemetryHandOff<C>(telemetry, accounting, output, settlementScope, logger)

    /** What an exit-0 attempt, its [result] already accounted, means. */
    internal fun exitZeroOutcome(
        command: C,
        result: CommandResult,
        attemptOut: Path,
        attemptIndex: Int,
        span: Span,
    ): RetryOutcome = output.exitZeroOutcome(command, result, attemptOut, attemptIndex, span)

    /** What a non-zero attempt, its [result] already accounted, means. */
    internal fun nonZeroOutcome(
        command: C,
        result: CommandResult,
        attemptOut: Path,
        span: Span,
    ): RetryOutcome = output.nonZeroOutcome(command, result, attemptOut, span)

    /** Appends the stdout filter's dropped-event summary to [stdErr] and records it on [span] (ADR-0063). */
    internal fun appendDropSummary(
        filter: LlmStdOutFilter,
        stdErr: Path,
        span: Span,
    ) = output.appendDropSummary(filter, stdErr, span)

    /** Accounts a finished attempt, returning its figure and the background settlement that replaces it, if any. */
    internal suspend fun finished(
        stdoutFile: Path,
        context: ExecutionContext,
        span: Span,
        window: LlmAttemptAccounting.Window,
    ): LlmAttemptAccounting.Accounted = accounting.finished(stdoutFile, context, span, window)

    /** Prices and charges one attempt inline, whatever its exit code. */
    internal suspend fun account(
        stdoutFile: Path,
        context: ExecutionContext,
        span: Span,
        window: LlmAttemptAccounting.Window,
        allowRemoteLookup: Boolean = true,
    ): LlmAccounting = accounting.account(stdoutFile, context, span, window, allowRemoteLookup)

    /** Hands an attempt's stream to telemetry, waiting for its [settlement] when it returned on a preview (ADR-0089). */
    internal suspend fun report(
        outcome: RetryOutcome.Returned,
        settlement: Deferred<LlmAccounting>?,
        trace: LlmStepTrace,
    ) = telemetryHandOff.report(outcome, settlement, trace)

    /** Hands an aborted attempt's stream to telemetry, bounded, so a cancellation is never held open. */
    internal suspend fun emitAbortTelemetry(
        attemptOut: Path,
        accounted: LlmAccounting,
        trace: LlmStepTrace,
    ) = telemetryHandOff.emitAbortTelemetry(attemptOut, accounted, trace)
}
