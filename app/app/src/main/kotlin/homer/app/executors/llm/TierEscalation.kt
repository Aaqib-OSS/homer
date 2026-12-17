package homer.app.executors.llm

import homer.app.EnvConstants
import homer.app.exceptions.CommandExecutionException
import homer.app.executors.execLossSink
import homer.app.infra.FileOperations
import homer.app.infra.WhenEvaluator
import homer.app.models.Command
import org.slf4j.Logger

/**
 * [LlmHarnessExecutor]'s escalation tiers (ADR-0079): each tier's argv, and whether the next
 * tier runs, judged by its `when` against the outcome of the tier that just ran. Logs to the
 * executor's [logger].
 */
internal class TierEscalation<C>(
    private val harness: LlmHarness<C>,
    private val logger: Logger,
    private val fileOperations: FileOperations,
) where C : Command, C : Command.LlmCommand {
    /** Tier [tier]'s argv for [current] — tier 0 reuses [argv0] — recorded, redacted, on [step]'s span. */
    fun tierArgv(
        step: LlmStep<C>,
        tier: Int,
        current: C,
        argv0: List<String>,
    ): List<String> {
        val argv = if (tier == 0) argv0 else harness.argv(current, step.context.workspace.config.env)
        if (tier == 0) {
            step.span.setAttribute("input.argv", step.redactor.redact(argv.toString()))
        } else {
            step.span.setAttribute("llm.escalation.tier", tier.toLong())
            step.span.setAttribute("input.argv.tier_$tier", step.redactor.redact(argv.toString()))
        }
        return argv
    }

    /**
     * Whether tier [tier] + 1 of [step] runs: false when there is none, else its `when` evaluated against the
     * step's env plus the outcome of the tier that just ran. An eval error fails the step, as a
     * command's own `when` does. See ADR-0079.
     */
    suspend fun escalates(
        step: LlmStep<C>,
        tier: Int,
        outcome: String,
        exitCode: Int,
    ): Boolean {
        val context = step.context
        val next = step.command.escalate.getOrNull(tier) ?: return false
        val env =
            context.workspace.config.env +
                mapOf(EnvConstants.LLM_OUTCOME to outcome, EnvConstants.LLM_EXIT_CODE to exitCode.toString())
        val result =
            WhenEvaluator(context.shell, context.workspace.config.artifacts, fileOperations, execLoss = step.span.execLossSink())
                // The stem names the tier whose `when` this is (tier + 1, the one being judged), not the
                // tier that just ran, so `escalate_<cmdIndex>_1.out` holds tier 1's expressions. See ADR-0079.
                .evaluate(next.whenClause, env, context.cmdIndex, artifactStem = "escalate_${context.cmdIndex}_${tier + 1}")
        return when (result) {
            WhenEvaluator.Result.Run -> {
                logger.info("{} tier {} ended {} (exit {}); escalating to tier {}", harness.id, tier, outcome, exitCode, tier + 1)
                step.span.addEvent("llm.escalation.tier_${tier + 1}")
                true
            }

            is WhenEvaluator.Result.Skip -> {
                false
            }

            is WhenEvaluator.Result.EvalError -> {
                throw CommandExecutionException(
                    message =
                        "escalate[$tier].when evaluation failed for '${step.redactor.redact(result.expression)}': " +
                            step.redactor.redact(result.stderrSummary),
                    exitCode = result.exitCode,
                    command = step.redactor.redact(step.command.toString()),
                )
            }
        }
    }
}
