package homer.app.executors

import homer.app.SpanAttributes
import homer.app.config.ExecutionConfig
import homer.app.fixtures.TestFixtures
import homer.app.infra.ExecOutput
import homer.app.infra.LocalShellExecutor
import homer.app.infra.Workspace
import homer.app.infra.WorkspaceConfig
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
 * Unit tests for CmdExecutor
 * Tests command parsing and execution logic
 */
class CmdExecutorTest {
    private lateinit var cmdExecutor: CmdExecutor
    private lateinit var mockWorkspace: Workspace
    private lateinit var mockShellExecutor: LocalShellExecutor
    private lateinit var mockFileOperations: homer.app.infra.FileOperations
    private lateinit var mockSpan: Span
    private lateinit var mockArtifactsPath: Path
    private lateinit var mockStdOutPath: Path
    private lateinit var mockStdErrPath: Path
    private lateinit var executionContext: ExecutionContext

    @BeforeEach
    fun setup() {
        mockFileOperations = TestFixtures.mockFileOperations()
        cmdExecutor = CmdExecutor(mockFileOperations)
        mockWorkspace = mockk(relaxed = true)
        mockShellExecutor = mockk(relaxed = true)
        mockSpan = TestFixtures.mockSpan()
        mockArtifactsPath = mockk(relaxed = true)
        mockStdOutPath = mockk(relaxed = true)
        mockStdErrPath = mockk(relaxed = true)

        val mockConfig = mockk<WorkspaceConfig>(relaxed = true)
        every { mockConfig.artifacts } returns mockArtifactsPath
        every { mockConfig.env } returns mapOf("TEST_ENV" to "value")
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
    fun `execute should pass argv through to shell executor`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("echo", "hello", "world"), timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 100
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns "hello world"

            coEvery {
                mockShellExecutor.cmd(
                    match {
                        it.command == listOf("echo", "hello", "world") && it.stdIn == null &&
                            it.env == executionContext.workspace.config.env
                    },
                    match { it.stdOut == mockStdOutPath && it.stdErr == mockStdErrPath },
                )
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val result = cmdExecutor.execute(command, executionContext, mockSpan)

            assertEquals(0, result.exitCode)
            coVerify {
                mockShellExecutor.cmd(
                    match { it.command == listOf("echo", "hello", "world") && it.stdIn == null && it.interruptGrace == null },
                    match { it.stdOutFilter == null },
                )
            }
        }

    @Test
    fun `execute should preserve argv elements containing spaces`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("echo", "hello world"), timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            cmdExecutor.execute(command, executionContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match { it.command == listOf("echo", "hello world") && it.stdIn == null },
                    any(),
                )
            }
        }

    @Test
    fun `execute should call shellExecutor with correct parameters`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("ls", "-la"), timeout = 30)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 50
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns "output"

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            cmdExecutor.execute(command, executionContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match { it.command == listOf("ls", "-la") && it.stdIn == null },
                    match { it.stdOut == mockStdOutPath && it.stdErr == mockStdErrPath },
                )
            }
        }

    @Test
    fun `execute should set span attribute for input command`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("echo", "hello"), timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 10
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns "hello"

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            cmdExecutor.execute(command, executionContext, mockSpan)

            verify { mockSpan.setAttribute("input.value", "echo hello") }
        }

    @Test
    fun `execute should include output in span if small`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("echo", "test"), timeout = 60)
            val outputContent = "test output"

            every { mockFileOperations.fileSize(mockStdOutPath) } returns outputContent.length.toLong()
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns outputContent

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val context =
                executionContext.copy(
                    config = ExecutionConfig(maxOutputSizeForTracing = 4096),
                )

            cmdExecutor.execute(command, context, mockSpan)

            verify { mockSpan.setAttribute("output.value", outputContent) }
        }

    @Test
    fun `execute should report an output past the cap as a file pointer`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("echo", "test"), timeout = 60)

            // The real read returns null past the cap, so the span gets the path, never the text.
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns null
            every { mockStdOutPath.toString() } returns "/tmp/cmd_0.out"

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val context =
                executionContext.copy(
                    config = ExecutionConfig(maxOutputSizeForTracing = 4096),
                )

            cmdExecutor.execute(command, context, mockSpan)

            verify {
                mockSpan.setAttribute(
                    "output.value",
                    match<String> { it.contains("Output too large") },
                )
            }
        }

    @Test
    fun `execute should use timeout from command`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("sleep", "5"), timeout = 10)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            cmdExecutor.execute(command, executionContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match { it.timeout == 10.seconds },
                    any(),
                )
            }
        }

    @Test
    fun `execute should merge environment variables`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("env"), timeout = 60)
            val env = mapOf("VAR1" to "value1", "VAR2" to "value2")

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 10
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns "output"

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val customWorkspace = mockk<Workspace>(relaxed = true)
            val customConfig = mockk<WorkspaceConfig>(relaxed = true)
            every { customConfig.artifacts } returns mockArtifactsPath
            every { customConfig.env } returns env
            every { customWorkspace.config } returns customConfig

            val context = executionContext.copy(workspace = customWorkspace)

            cmdExecutor.execute(command, context, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match { it.env == env },
                    any(),
                )
            }
        }

    @Test
    fun `execute redacts declared-secret values in input and output span attributes`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("echo", "s3cr3t"), timeout = 60)
            every { mockFileOperations.fileSize(mockStdOutPath) } returns 100
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns "leaked s3cr3t value"
            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val secretWorkspace = mockk<Workspace>(relaxed = true)
            val secretConfig = mockk<WorkspaceConfig>(relaxed = true)
            every { secretConfig.env } returns mapOf("TOKEN" to "s3cr3t")
            every { secretConfig.secretEnvNames } returns setOf("TOKEN")
            every { secretWorkspace.config } returns secretConfig

            cmdExecutor.execute(command, executionContext.copy(workspace = secretWorkspace), mockSpan)

            verify { mockSpan.setAttribute("input.value", "echo ***") }
            verify { mockSpan.setAttribute("output.value", "leaked *** value") }
        }

    @Test
    fun `execute should return CommandResult with correct exit code`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("exit", "0"), timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val result = cmdExecutor.execute(command, executionContext, mockSpan)

            assertEquals(0, result.exitCode)
        }

    @Test
    fun `execute should return non-zero exit code on failure`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("exit", "1"), timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 1, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            val result = cmdExecutor.execute(command, executionContext, mockSpan)

            assertEquals(1, result.exitCode)
        }

    @Test
    fun `execute should use stdOut and stdErr from context`() =
        runTest {
            val command = Command.Cmd(cmd = listOf("echo", "test"), timeout = 60)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 10
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns "test"

            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            cmdExecutor.execute(command, executionContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    any(),
                    match { it.stdOut == mockStdOutPath && it.stdErr == mockStdErrPath },
                )
            }
        }

    @Test
    fun `a lost exec channel the shell reports lands on the step's span`() =
        runTest {
            // The runner reports the loss through the sink the executor hands its shell call; the
            // step's span is where the diagnostics end up (ADR-0103).
            val command = Command.Cmd(cmd = listOf("echo", "hi"), timeout = 60)
            val event = slot<Attributes>()
            val output = slot<ExecOutput>()

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""
            coEvery { mockShellExecutor.cmd(any(), capture(output)) } answers {
                output.captured.execLoss.record(ExecLoss(kind = "no_status_close", closeCode = 1006, closeReason = "gone"))
                TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)
            }

            cmdExecutor.execute(command, executionContext, mockSpan)

            verify { mockSpan.addEvent(SpanAttributes.EXEC_LOSS_EVENT, capture(event)) }
            assertEquals("no_status_close", event.captured.get(AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_KIND)))
            assertEquals(1006L, event.captured.get(AttributeKey.longKey(SpanAttributes.EXEC_LOSS_CLOSE_CODE)))
        }

    @Test
    fun `the step's capped timeout and interrupt grace reach the shell`() =
        runTest {
            // A stop step runs under the run's hard deadline and always under a grace, so the
            // step's own `timeout` must not win here. See ADR-0108.
            val command = Command.Cmd(cmd = listOf("echo", "stop"), timeout = 600)
            val stopStepContext = executionContext.copy(timeoutOverrideSeconds = 5, interruptGrace = 30.seconds)

            every { mockFileOperations.fileSize(mockStdOutPath) } returns 0
            every { mockFileOperations.readTextBounded(mockStdOutPath, any()) } returns ""
            coEvery {
                mockShellExecutor.cmd(any(), any())
            } returns TestFixtures.mockCommandResult(exitCode = 0, stdOut = mockStdOutPath, stdErr = mockStdErrPath)

            cmdExecutor.execute(command, stopStepContext, mockSpan)

            coVerify {
                mockShellExecutor.cmd(
                    match { it.timeout == 5.seconds && it.interruptGrace == 30.seconds },
                    any(),
                )
            }
        }
}
