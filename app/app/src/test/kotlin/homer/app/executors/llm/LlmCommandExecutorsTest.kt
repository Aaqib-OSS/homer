package homer.app.executors.llm

import homer.app.executors.StepRecords
import homer.app.fixtures.TestFixtures
import homer.app.infra.LangfuseClient
import homer.app.models.ClaudeCmdOptions
import homer.app.models.Command
import homer.app.models.LlmPrompt
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.jupiter.api.Test
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * Unit tests for the LLM command family: one [LlmHarnessExecutor] per harness adapter, dispatched by
 * the command's kind (ADR-0070).
 */
class LlmCommandExecutorsTest {
    private fun executors(): LlmCommandExecutors =
        LlmCommandExecutors.create(
            langfuseClient = mockk<LangfuseClient>(relaxed = true),
            telemetry = mockk<LlmStepTelemetry>(relaxed = true),
            stepRecords = mockk<StepRecords>(relaxed = true),
            costRecorder = mockk<CostRecorder>(relaxed = true),
            settlementScope = CoroutineScope(SupervisorJob()),
            fileOperations = TestFixtures.mockFileOperations(),
        )

    private fun claude(prompt: String) =
        Command.Claude(prompt = LlmPrompt.Prompt(prompt), options = ClaudeCmdOptions(maxTurns = 40, model = null))

    @Test
    fun `executor should return an LlmHarnessExecutor for a Claude command`() {
        val executor = executors().executor(claude("test prompt"))

        assertIs<LlmHarnessExecutor<Command.Claude>>(executor, "Should return LlmHarnessExecutor for a Claude command")
    }

    @Test
    fun `executor should return an LlmHarnessExecutor for a Codex command`() {
        val executor = executors().executor(Command.Codex(prompt = LlmPrompt.Prompt("test prompt")))

        assertIs<LlmHarnessExecutor<Command.Codex>>(executor, "Should return LlmHarnessExecutor for a Codex command")
    }

    @Test
    fun `executor should return an LlmHarnessExecutor for an Opencode command`() {
        val executor = executors().executor(Command.Opencode(prompt = LlmPrompt.Prompt("test prompt")))

        assertIs<LlmHarnessExecutor<Command.Opencode>>(executor, "Should return LlmHarnessExecutor for an Opencode command")
    }

    @Test
    fun `executor should reuse the one executor of a harness across its commands`() {
        val executors = executors()

        assertSame(executors.executor(claude("prompt 1")), executors.executor(claude("prompt 2")))
    }

    @Test
    fun `executor should keep one executor per harness`() {
        val executors = executors()

        val claudeExecutor = executors.executor(claude("prompt"))
        val codexExecutor = executors.executor(Command.Codex(prompt = LlmPrompt.Prompt("prompt")))
        val opencodeExecutor = executors.executor(Command.Opencode(prompt = LlmPrompt.Prompt("prompt")))

        assertNotSame(claudeExecutor, codexExecutor)
        assertNotSame(codexExecutor, opencodeExecutor)
        assertNotSame(claudeExecutor, opencodeExecutor)
    }
}
