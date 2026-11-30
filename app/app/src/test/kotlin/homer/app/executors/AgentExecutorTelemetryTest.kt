package homer.app.executors

import homer.app.exceptions.CommandExecutionException
import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.infra.SecretRedactor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.verify
import io.opentelemetry.api.trace.StatusCode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/** [AgentExecutor] tests for the per-command spans. */
class AgentExecutorTelemetryTest : AgentExecutorTestBase() {
    @Test
    fun `execute stamps session metadata onto command spans`() =
        runTest {
            every { mockSession.metadata } returns mapOf("pod.name" to "homer-123-abc")

            executor().execute()

            verify { span.setAttribute("pod.name", "homer-123-abc") }
        }

    @Test
    fun `execute should create span for each command`() =
        runTest {
            val agent = AgentFixtures.multiCommandAgent() // 3 commands

            val executor = executor(agent = agent)

            executor.execute()

            verify(exactly = 3) { mockTelemetryService.tracer.spanBuilder(any()) }
            verify(exactly = 3) { span.end() }
            // The span is named after the command's INDEX, so the step's own name has to ride
            // along as an attribute — for a script step it is the only place it appears at all.
            verify { span.setAttribute("command.label", "cmd") }
            verify { span.setAttribute("command.label", "script") }
            verify { span.setAttribute("command.label", "claude") }
        }

    @Test
    fun `execute should set command type attribute`() =
        runTest {
            val executor = executor()

            executor.execute()

            verify { span.setAttribute("cmd.type", "Cmd") }
        }

    @Test
    fun `execute should set exit code attribute`() =
        runTest {
            val executor = executor()

            executor.execute()

            verify { span.setAttribute("output.exitCode", "0") }
        }

    @Test
    fun `execute should set span status to OK on success`() =
        runTest {
            val executor = executor()

            executor.execute()

            verify { span.setStatus(StatusCode.OK) }
        }

    @Test
    fun `execute should set span status to ERROR on failure`() =
        runTest {
            coEvery { mockExecutor.execute(any(), any(), any()) } returns TestFixtures.mockCommandResult(exitCode = 1)

            val executor = executor()

            assertThrows<CommandExecutionException> {
                executor.execute()
            }

            verify { span.setStatus(StatusCode.ERROR, any()) }
        }

    @Test
    fun `execute should record no exception event in span`() =
        runTest {
            coEvery { mockExecutor.execute(any(), any(), any()) } returns TestFixtures.mockCommandResult(exitCode = 1)

            val executor = executor()

            assertThrows<CommandExecutionException> {
                executor.execute()
            }

            // The event would carry the raw message and stack trace beside the screened status. CWE-532.
            verify(exactly = 0) { span.recordException(any<Throwable>()) }
        }

    @Test
    fun `a failing step masks the declared secret on its command span`() =
        runTest {
            val secret = "step-secret-${UUID.randomUUID()}"
            val workspace =
                TestFixtures.mockWorkspace(
                    TestFixtures.mockWorkspaceConfig(
                        env = mapOf("SECRET_IN" to secret),
                        secretEnvNames = setOf("SECRET_IN"),
                    ),
                )
            coEvery { mockExecutor.execute(any(), any(), any()) } throws
                CommandExecutionException(message = "step failed with $secret", exitCode = 1, command = "echo hi")

            assertThrows<CommandExecutionException> { executor(workspace = workspace).execute() }

            verify {
                span.setStatus(
                    StatusCode.ERROR,
                    "Command 'echo hi' failed with exit code 1: step failed with ${SecretRedactor.REDACTED}",
                )
            }
            verify(exactly = 0) { span.recordException(any<Throwable>()) }
        }

    @Test
    fun `execute should end span after each command`() =
        runTest {
            val executor = executor()

            executor.execute()

            verify { span.end() }
        }

    @Test
    fun `execute should set output env span attribute`() =
        runTest {
            val executor = executor()

            executor.execute()

            // Verify output.env attribute is set
            verify { span.setAttribute("output.env", any<String>()) }
        }
}
