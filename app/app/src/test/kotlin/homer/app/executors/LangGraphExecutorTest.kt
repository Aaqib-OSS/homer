package homer.app.executors

import homer.app.EnvConstants
import homer.app.SpanAttributes
import homer.app.config.ExecutionConfig
import homer.app.fixtures.TestFixtures
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.LocalShellExecutor
import homer.app.infra.Workspace
import homer.app.infra.WorkspaceConfig
import homer.app.models.AppConfig
import homer.app.models.Command
import homer.app.models.ExecLoss
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for LangGraphExecutor
 * Tests argv construction, HOMER_LG_STATE_DIR injection, env passthrough, and result return.
 */
class LangGraphExecutorTest {
    private lateinit var langGraphExecutor: LangGraphExecutor
    private lateinit var mockWorkspace: Workspace
    private lateinit var mockShellExecutor: LocalShellExecutor
    private lateinit var mockFileOperations: homer.app.infra.FileOperations
    private lateinit var mockAppConfig: AppConfig
    private lateinit var mockSpan: Span
    private lateinit var mockStdOutPath: Path
    private lateinit var mockStdErrPath: Path
    private lateinit var executionContext: ExecutionContext

    private val stateDir = "/var/lib/homer/langgraph"

    @BeforeEach
    fun setup() {
        mockFileOperations = TestFixtures.mockFileOperations()
        mockAppConfig = mockk(relaxed = true)
        every { mockAppConfig.resolveLangGraphStateDir(owner = any()) } returns stateDir
        langGraphExecutor = LangGraphExecutor(mockFileOperations, mockAppConfig)
        mockWorkspace = mockk(relaxed = true)
        mockShellExecutor = mockk(relaxed = true)
        mockSpan = TestFixtures.mockSpan()
        mockStdOutPath = mockk(relaxed = true)
        mockStdErrPath = mockk(relaxed = true)

        val mockConfig = mockk<WorkspaceConfig>(relaxed = true)
        every { mockConfig.env } returns mapOf("TEST_ENV" to "value", "HMR_LG_THREAD" to "thread-1")
        every { mockWorkspace.config } returns mockConfig

        executionContext =
            ExecutionContext(
                workspace = mockWorkspace,
                config = ExecutionConfig(),
                shell = mockShellExecutor,
                stdOut = mockStdOutPath,
                stdErr = mockStdErrPath,
            )
    }

    @Test
    fun `execute builds python module argv`() =
        runTest {
            val command = Command.LangGraph(module = "my_graphs.flow", python = "python3", timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, executionContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match {
                        it.command ==
                            listOf(
                                "python3",
                                "-m",
                                "homer_langgraph",
                                "run",
                                "--module",
                                "my_graphs.flow",
                                "--input-env",
                                "HMR_LG_INPUT",
                            ) && it.timeout == 60.seconds && it.stdIn == null && it.interruptGrace == null
                    },
                    match { it.stdOut == mockStdOutPath && it.stdErr == mockStdErrPath && it.stdOutFilter == null },
                )
            }
        }

    @Test
    fun `execute redacts declared-secret values in the output span attribute`() =
        runTest {
            val command = Command.LangGraph(module = "my_graphs.flow", python = "python3", timeout = 60)
            every { mockFileOperations.fileSize(mockStdOutPath) } returns 100
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns "graph printed s3cr3t oops"
            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val secretWorkspace = mockk<Workspace>(relaxed = true)
            every { secretWorkspace.config } returns
                TestFixtures.mockWorkspaceConfig(env = mapOf("TOKEN" to "s3cr3t"), secretEnvNames = setOf("TOKEN"))

            langGraphExecutor.execute(command, executionContext.copy(workspace = secretWorkspace), mockSpan)

            verify { mockSpan.setAttribute("output.value", "graph printed *** oops") }
        }

    @Test
    fun `execute injects the state dir scoped to the process owner`() =
        runTest {
            val command = Command.LangGraph(module = "g", timeout = 60)
            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""
            every { mockAppConfig.resolveLangGraphStateDir(owner = "alice") } returns "$stateDir/alice"

            val request = slot<ExecRequest>()
            coEvery {
                mockShellExecutor.cmd(capture(request), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, executionContext.copy(owner = "alice"), mockSpan)

            assertEquals("$stateDir/alice", request.captured.env[EnvConstants.LG_STATE_DIR])
        }

    @Test
    fun `execute appends default input-env to argv`() =
        runTest {
            val command = Command.LangGraph(module = "g", timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            val request = slot<ExecRequest>()
            coEvery {
                mockShellExecutor.cmd(capture(request), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, executionContext, mockSpan)

            val argv = request.captured.command
            assertEquals("HMR_LG_INPUT", argv[argv.indexOf("--input-env") + 1], "default inputEnv must be passed")
        }

    @Test
    fun `execute appends custom input-env to argv`() =
        runTest {
            val command = Command.LangGraph(module = "g", inputEnv = "GRAPH_INPUT", timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            val request = slot<ExecRequest>()
            coEvery {
                mockShellExecutor.cmd(capture(request), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, executionContext, mockSpan)

            val argv = request.captured.command
            assertEquals("GRAPH_INPUT", argv[argv.indexOf("--input-env") + 1], "custom inputEnv must be passed")
        }

    @Test
    fun `execute uses configured python interpreter`() =
        runTest {
            val command = Command.LangGraph(module = "g", python = "/usr/bin/python3.12", timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, executionContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match {
                        it.command ==
                            listOf(
                                "/usr/bin/python3.12",
                                "-m",
                                "homer_langgraph",
                                "run",
                                "--module",
                                "g",
                                "--input-env",
                                "HMR_LG_INPUT",
                            ) && it.stdIn == null
                    },
                    any(),
                )
            }
        }

    @Test
    fun `execute injects HOMER_LG_STATE_DIR and passes workspace env through`() =
        runTest {
            val command = Command.LangGraph(module = "g", timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            val request = slot<ExecRequest>()
            coEvery {
                mockShellExecutor.cmd(capture(request), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, executionContext, mockSpan)

            assertEquals(stateDir, request.captured.env["HOMER_LG_STATE_DIR"], "state dir must be injected")
            assertEquals("value", request.captured.env["TEST_ENV"], "workspace env must pass through")
            assertEquals("thread-1", request.captured.env["HMR_LG_THREAD"], "resume params in env must pass through")
        }

    @Test
    fun `execute sets span input attribute`() =
        runTest {
            val command = Command.LangGraph(module = "my_graphs.flow", python = "python3", timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, executionContext, mockSpan)

            verify {
                mockSpan.setAttribute(
                    "input.value",
                    "python3 -m homer_langgraph run --module my_graphs.flow --input-env HMR_LG_INPUT",
                )
            }
        }

    @Test
    fun `execute returns CommandResult with exit code from shell`() =
        runTest {
            val command = Command.LangGraph(module = "g", timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 3, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val result = langGraphExecutor.execute(command, executionContext, mockSpan)

            assertEquals(3, result.exitCode)
        }

    @Test
    fun `a lost exec channel the shell reports lands on the step's span`() =
        runTest {
            val command = Command.LangGraph(module = "g", timeout = 60)
            val event = slot<Attributes>()
            val output = slot<ExecOutput>()

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""
            coEvery { mockShellExecutor.cmd(any(), capture(output)) } answers {
                output.captured.execLoss.record(ExecLoss(kind = "unparsable_status", closeCode = 1006))
                TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)
            }

            langGraphExecutor.execute(command, executionContext, mockSpan)

            verify { mockSpan.addEvent(SpanAttributes.EXEC_LOSS_EVENT, capture(event)) }
            assertEquals("unparsable_status", event.captured.get(AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_KIND)))
        }

    @Test
    fun `the step's capped timeout and interrupt grace reach the shell`() =
        runTest {
            // A stop step runs under the run's hard deadline and always under a grace, so the
            // step's own `timeout` must not win here. See ADR-0108.
            val command = Command.LangGraph(module = "g", timeout = 600)
            val stopStepContext = executionContext.copy(timeoutOverrideSeconds = 5, interruptGrace = 30.seconds)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""
            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            langGraphExecutor.execute(command, stopStepContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match { it.timeout == 5.seconds && it.interruptGrace == 30.seconds },
                    any(),
                )
            }
        }
}
