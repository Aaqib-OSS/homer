package homer.app.executors

import homer.app.SpanAttributes
import homer.app.config.ExecutionConfig
import homer.app.fixtures.TestFixtures
import homer.app.infra.LocalFileOperations
import homer.app.infra.SecretRedactor
import io.mockk.mockk
import io.mockk.verify
import io.opentelemetry.api.trace.Span
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * `setOutputValue` reads a run-writable stdout file only through the bounded read: a normal file lands
 * redacted, and one that is linked or past the cap lands as a file pointer, never as text (CWE-400,
 * CWE-59, ADR-0047 rules 2 and 4).
 */
class SpanOutputValueTest {
    private val fileOperations = LocalFileOperations()
    private val redactor = SecretRedactor.from(mapOf("TOKEN" to "s3cr3t"), setOf("TOKEN"))

    private fun context(stdOut: Path) =
        ExecutionContext(
            workspace = TestFixtures.mockWorkspace(TestFixtures.mockWorkspaceConfig(env = emptyMap())),
            config = ExecutionConfig(maxOutputSizeForTracing = 64),
            shell = TestFixtures.mockShellExecutor(),
            stdOut = stdOut,
            stdErr = stdOut.resolveSibling("cmd_0.err"),
        )

    @Test
    fun `a normal stdout lands redacted on the span`(
        @TempDir dir: Path,
    ) {
        val stdOut = dir.resolve("cmd_0.out").also { Files.writeString(it, "hello s3cr3t world") }
        val span = mockk<Span>(relaxed = true)

        span.setOutputValue(context(stdOut), fileOperations, redactor)

        verify { span.setAttribute(SpanAttributes.OUTPUT_VALUE, "hello *** world") }
    }

    @Test
    fun `a stdout past the cap lands as a file pointer, never its text`(
        @TempDir dir: Path,
    ) {
        val stdOut = dir.resolve("cmd_0.out").also { Files.writeString(it, "x".repeat(65)) }
        val span = mockk<Span>(relaxed = true)

        span.setOutputValue(context(stdOut), fileOperations, redactor)

        verify {
            span.setAttribute(SpanAttributes.OUTPUT_VALUE, "Output too large to display, file path: $stdOut")
        }
        verify(exactly = 0) {
            span.setAttribute(SpanAttributes.OUTPUT_VALUE, match<String> { it.contains("xxx") })
        }
    }

    @Test
    fun `a symlinked stdout lands as a file pointer, never the target's text`(
        @TempDir dir: Path,
    ) {
        val target = dir.resolve("elsewhere.txt").also { Files.writeString(it, "target s3cr3t") }
        val stdOut = dir.resolve("cmd_0.out").also { Files.createSymbolicLink(it, target) }
        val span = mockk<Span>(relaxed = true)

        span.setOutputValue(context(stdOut), fileOperations, redactor)

        verify {
            span.setAttribute(SpanAttributes.OUTPUT_VALUE, "Output too large to display, file path: $stdOut")
        }
        verify(exactly = 0) {
            span.setAttribute(SpanAttributes.OUTPUT_VALUE, match<String> { it.contains("target") })
        }
    }
}
