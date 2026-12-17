package homer.app.executors.llm

import homer.app.executors.CommandExecutor
import homer.app.executors.StepRecords
import homer.app.infra.FileOperations
import homer.app.infra.LangfuseClient
import homer.app.infra.LlmCostResolver
import homer.app.models.Command
import kotlinx.coroutines.CoroutineScope

/**
 * The LLM command family's executors: one [LlmHarnessExecutor] per harness adapter, dispatched by the
 * command's kind. Split out of `CommandExecutorFactory` by command family (root CLAUDE.md section 2),
 * keeping the harness adapter boundary behind [LlmHarnessExecutor]. See ADR-0070.
 */
class LlmCommandExecutors(
    private val claude: CommandExecutor<Command.Claude>,
    private val codex: CommandExecutor<Command.Codex>,
    private val opencode: CommandExecutor<Command.Opencode>,
) {
    /** The executor for [command]'s harness; each kind maps to its own adapter's executor. */
    fun executor(command: Command.LlmCommand): CommandExecutor<*> =
        when (command) {
            is Command.Claude -> claude
            is Command.Codex -> codex
            is Command.Opencode -> opencode
        }

    companion object {
        /** Builds the three harness executors over [fileOperations] and the run's recording collaborators. */
        fun create(
            langfuseClient: LangfuseClient,
            telemetry: LlmStepTelemetry,
            stepRecords: StepRecords,
            costRecorder: CostRecorder,
            /** Where LLM session lookups settle after their step returned; must outlive the runs (ADR-0089). */
            settlementScope: CoroutineScope,
            fileOperations: FileOperations,
            llmCostResolver: LlmCostResolver = LlmCostResolver.DISABLED,
            config: LlmHarnessConfig = LlmHarnessConfig(),
        ): LlmCommandExecutors {
            /** One harness's executor over the shared collaborators; the recording is built per harness. */
            fun <C> harnessExecutor(harness: LlmHarness<C>): LlmHarnessExecutor<C> where C : Command, C : Command.LlmCommand =
                LlmHarnessExecutor(
                    harness = harness,
                    langfuseClient = langfuseClient,
                    recording = LlmAttemptRecording(harness, telemetry, stepRecords, costRecorder, settlementScope, llmCostResolver),
                    stepRecords = stepRecords,
                    fileOperations = fileOperations,
                )
            return LlmCommandExecutors(
                claude =
                    harnessExecutor(
                        ClaudeHarness(
                            requireClaudeCodeVersion = config.requireClaudeCodeVersion,
                            dropSystemSubtypes = config.claudeDropSystemSubtypes,
                        ),
                    ),
                codex = harnessExecutor(CodexHarness()),
                opencode = harnessExecutor(OpencodeHarness()),
            )
        }
    }
}
