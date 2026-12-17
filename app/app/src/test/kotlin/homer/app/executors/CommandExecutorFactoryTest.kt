package homer.app.executors

import homer.app.executors.llm.LlmCommandExecutors
import homer.app.fixtures.TestFixtures
import homer.app.infra.FileOperations
import homer.app.models.ClaudeCmdOptions
import homer.app.models.Command
import homer.app.models.LlmPrompt
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * Unit tests for CommandExecutorFactory
 * Tests executor routing and instance management
 */
class CommandExecutorFactoryTest {
    private lateinit var factory: CommandExecutorFactory
    private lateinit var mockFileOperations: FileOperations
    private lateinit var mockLlmExecutors: LlmCommandExecutors
    private lateinit var mockClaudeExecutor: CommandExecutor<Command.Claude>
    private lateinit var mockRunAgentExecutor: CommandExecutor<Command.RunAgent>
    private lateinit var mockLangGraphExecutor: CommandExecutor<Command.LangGraph>
    private lateinit var mockRunnerCmdExecutor: CommandExecutor<Command.RunnerCmd>

    @BeforeEach
    fun setup() {
        mockFileOperations = TestFixtures.mockFileOperations()
        mockClaudeExecutor = mockk(relaxed = true)
        mockLlmExecutors =
            mockk(relaxed = true) {
                every { executor(any()) } returns mockClaudeExecutor
            }
        mockRunAgentExecutor = mockk(relaxed = true)
        mockLangGraphExecutor = mockk(relaxed = true)
        mockRunnerCmdExecutor = mockk(relaxed = true)
        factory =
            CommandExecutorFactory(
                fileOperations = mockFileOperations,
                llmExecutors = mockLlmExecutors,
                runAgentExecutor = mockRunAgentExecutor,
                langGraphExecutor = mockLangGraphExecutor,
                runnerCmdExecutor = mockRunnerCmdExecutor,
            )
    }

    @Test
    fun `getExecutor should return CmdExecutor for Command_Cmd`() {
        val command = Command.Cmd(cmd = listOf("echo", "test"), timeout = 60)

        val executor = factory.getExecutor(command)

        assertIs<CmdExecutor>(executor, "Should return CmdExecutor for Cmd command")
    }

    @Test
    fun `getExecutor should return ScriptExecutor for Command_Script`() {
        val command = Command.Script(content = "echo test", shell = "bash", timeout = 60)

        val executor = factory.getExecutor(command)

        assertIs<ScriptExecutor>(executor, "Should return ScriptExecutor for Script command")
    }

    @Test
    fun `getExecutor should reuse CmdExecutor instance`() {
        val command1 = Command.Cmd(cmd = listOf("echo", "1"), timeout = 60)
        val command2 = Command.Cmd(cmd = listOf("echo", "2"), timeout = 60)

        val executor1 = factory.getExecutor(command1)
        val executor2 = factory.getExecutor(command2)

        assertSame(executor1, executor2, "Should reuse the same CmdExecutor instance")
    }

    @Test
    fun `getExecutor should reuse ScriptExecutor instance`() {
        val command1 = Command.Script(content = "echo 1", shell = "bash", timeout = 60)
        val command2 = Command.Script(content = "echo 2", shell = "sh", timeout = 60)

        val executor1 = factory.getExecutor(command1)
        val executor2 = factory.getExecutor(command2)

        assertSame(executor1, executor2, "Should reuse the same ScriptExecutor instance")
    }

    @Test
    fun `getExecutor should route an LLM command through the LLM command executors`() {
        val command =
            Command.Claude(
                prompt = LlmPrompt.Prompt("test prompt"),
                options = ClaudeCmdOptions(maxTurns = 40, model = null),
            )

        val executor = factory.getExecutor(command)

        assertSame(mockClaudeExecutor, executor, "Should return the executor the LLM command executors pick")
    }

    @Test
    fun `getExecutor should return RunAgentExecutor for Command_RunAgent`() {
        val command = Command.RunAgent(agentName = "some_agent")

        val executor = factory.getExecutor(command)

        assertSame(mockRunAgentExecutor, executor, "Should return the RunAgentExecutor for RunAgent command")
    }

    @Test
    fun `getExecutor should return LangGraphExecutor for Command_LangGraph`() {
        val command = Command.LangGraph(module = "my_graphs.flow")

        val executor = factory.getExecutor(command)

        assertSame(mockLangGraphExecutor, executor, "Should return the LangGraphExecutor for LangGraph command")
    }

    @Test
    fun `getExecutor should return RunnerCmdExecutor for Command_RunnerCmd`() {
        val command = Command.RunnerCmd(runner = "build-box", execute = "echo hi")

        val executor = factory.getExecutor(command)

        assertSame(mockRunnerCmdExecutor, executor, "Should return the RunnerCmdExecutor for RunnerCmd command")
    }

    @Test
    fun `getExecutor should return different instances for different command types`() {
        val cmdCommand = Command.Cmd(cmd = listOf("echo", "test"), timeout = 60)
        val scriptCommand = Command.Script(content = "echo test", shell = "bash", timeout = 60)
        val claudeCommand =
            Command.Claude(
                prompt = LlmPrompt.Prompt("test"),
                options = ClaudeCmdOptions(maxTurns = 40, model = null),
            )

        val cmdExecutor = factory.getExecutor(cmdCommand)
        val scriptExecutor = factory.getExecutor(scriptCommand)
        val claudeExecutor = factory.getExecutor(claudeCommand)

        // Two distinct executor classes plus the delegated LLM executor.
        assertIs<CmdExecutor>(cmdExecutor)
        assertIs<ScriptExecutor>(scriptExecutor)
        assertSame(mockClaudeExecutor, claudeExecutor)
    }
}
