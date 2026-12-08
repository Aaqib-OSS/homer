package homer.app.executors.llm

import homer.app.SpanAttributes
import homer.app.config.ExecutionConfig
import homer.app.executors.ExecutionContext
import homer.app.fixtures.TestFixtures
import homer.app.infra.ExecOutput
import homer.app.infra.LocalFileOperations
import homer.app.infra.SecretRedactor
import homer.app.models.ClaudeCmdOptions
import homer.app.models.Command
import homer.app.models.ExecLoss
import homer.app.models.LlmEscalation
import homer.app.models.LlmPrompt
import homer.app.models.When
import io.mockk.coEvery
import io.mockk.slot
import io.mockk.verify
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class TierEscalationTest {
    private val escalation =
        TierEscalation(FakeHarness(), LoggerFactory.getLogger(TierEscalationTest::class.java), LocalFileOperations())
    private val command = Command.Claude(prompt = LlmPrompt.Prompt("hi"), options = ClaudeCmdOptions(model = "small"))

    /** The step [command] runs as: its tiers judged in [context], recorded on [span]. */
    private fun step(
        command: Command.Claude,
        span: Span,
        context: ExecutionContext,
    ) = LlmStep(command, "hi", context, span, SecretRedactor.NONE)

    private fun context(dir: Path) =
        ExecutionContext(
            workspace = TestFixtures.mockWorkspace(TestFixtures.mockWorkspaceConfig(env = emptyMap())),
            config = ExecutionConfig(),
            shell = TestFixtures.mockShellExecutor(),
            stdOut = dir.resolve("out"),
            stdErr = dir.resolve("err"),
        )

    @Test
    fun `tier 0 reuses the step's argv and a later tier builds its own on its own attribute`(
        @TempDir dir: Path,
    ) {
        val span = TestFixtures.mockSpan()
        val argv0 = listOf("claude", "--fake", "small")
        val step = step(command, span, context(dir))

        assertEquals(argv0, escalation.tierArgv(step, 0, command, argv0))
        verify { span.setAttribute("input.argv", argv0.toString()) }

        val big = command.copy(options = command.options.copy(model = "big"))
        assertEquals(listOf("claude", "--fake", "big"), escalation.tierArgv(step, 1, big, argv0))
        verify { span.setAttribute("llm.escalation.tier", 1L) }
    }

    @Test
    fun `the last tier never escalates and evaluates no predicate`(
        @TempDir dir: Path,
    ) = runTest {
        val tiered = command.copy(escalate = listOf(LlmEscalation(model = "big", whenClause = When(When.Operator.ALL, listOf("true")))))
        val context = context(dir)

        assertFalse(escalation.escalates(step(tiered, TestFixtures.mockSpan(), context), 1, "failed", 1))
        assertFalse(escalation.escalates(step(command, TestFixtures.mockSpan(), context), 0, "failed", 1))
    }

    @Test
    fun `a lost exec channel during an escalation's when predicate lands on the step's span`(
        @TempDir dir: Path,
    ) = runTest {
        // The tier's predicate runs on the step's exec channel, so a loss there is reported to the
        // attempt's step span the same way the attempt's own exec reports to it (ADR-0103).
        val span = TestFixtures.mockSpan()
        val tiered =
            command.copy(escalate = listOf(LlmEscalation(model = "big", whenClause = When(When.Operator.ALL, listOf("false-expr")))))
        val context = context(dir)
        val event = slot<Attributes>()
        coEvery { context.shell.cmd(any(), any()) } answers {
            secondArg<ExecOutput>().execLoss.record(ExecLoss(kind = "failure_status_no_exit", closeCode = 1006))
            TestFixtures.mockCommandResult(
                exitCode = 1,
                stdOut = secondArg<ExecOutput>().stdOut,
                stdErr = secondArg<ExecOutput>().stdErr,
            )
        }

        assertFalse(escalation.escalates(step(tiered, span, context), 0, "failed", 1))

        verify { span.addEvent(SpanAttributes.EXEC_LOSS_EVENT, capture(event)) }
        assertEquals("failure_status_no_exit", event.captured.get(AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_KIND)))
    }
}
