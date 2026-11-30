package homer.app.runners.ssh

import homer.app.exceptions.RunnerTransferTooLargeException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * [SftpDownloadBudget]'s cumulative bounds, each proven through its denial path (ADR-0047 rule 8, CWE-400, CWE-770).
 * The example cases over the real SFTP walk live in `WorkspaceSyncTest`.
 */
class SftpDownloadBudgetTest {
    private fun budget(
        maxBytes: Long = 1_000,
        maxEntries: Int = 10,
        maxDepth: Int = 3,
        maxDuration: Duration = 1.hours,
        timeSource: TimeSource = TimeSource.Monotonic,
    ) = SftpDownloadBudget(maxBytes, maxEntries, maxDepth, maxDuration, timeSource)

    private fun copyInto(
        budget: SftpDownloadBudget,
        content: ByteArray,
        remote: String = "f.bin",
    ): ByteArrayOutputStream = ByteArrayOutputStream().also { budget.copy(ByteArrayInputStream(content), it, remote) }

    @Test
    fun `bytes copied are counted across several files and refuse the one past the ceiling`() {
        val budget = budget(maxBytes = 1_000)
        repeat(2) { copyInto(budget, ByteArray(400), "f$it.bin") }

        val refusal = assertThrows<RunnerTransferTooLargeException> { copyInto(budget, ByteArray(400), "third.bin") }
        assertContains(refusal.message.orEmpty(), "limit of 1000 bytes")
    }

    @Test
    fun `a stream yielding more than it declared stops at the ceiling instead of being copied whole`() {
        val budget = budget(maxBytes = 100)
        val out = ByteArrayOutputStream()

        assertThrows<RunnerTransferTooLargeException> {
            budget.copy(ByteArrayInputStream(ByteArray(10_000)), out, "growing.bin")
        }
        assertTrue(out.size() <= 100, "no bytes past the ceiling may be written, wrote ${out.size()}")
    }

    @Test
    fun `the entry count spans the whole walk, not one directory listing`() {
        val budget = budget(maxEntries = 3)
        repeat(3) { budget.countEntry("entry$it") }

        val refusal = assertThrows<RunnerTransferTooLargeException> { budget.countEntry("one-too-many") }
        assertContains(refusal.message.orEmpty(), "limit of 3 entries")
    }

    @Test
    fun `nesting at the depth cap is refused`() {
        val budget = budget(maxDepth = 3)
        budget.checkDepth(2, "a/b/c")

        val refusal = assertThrows<RunnerTransferTooLargeException> { budget.checkDepth(3, "a/b/c/d") }
        assertContains(refusal.message.orEmpty(), "limit of 3 levels")
    }

    @Test
    fun `a walk that outlives the deadline is refused`() {
        val clock = TestTimeSource()
        val budget = budget(maxDuration = 1.hours, timeSource = clock)
        budget.checkDeadline("within.bin")

        clock += 2.hours
        val refusal = assertThrows<IOException> { budget.checkDeadline("late.bin") }
        assertContains(refusal.message.orEmpty(), "deadline")
    }

    @Test
    fun `a refusal names the limit and sanitises and truncates the remote path`() {
        val budget = budget(maxEntries = 1)
        budget.countEntry("first")

        val hostile = "bad\u0000name\u001b[31m" + "x".repeat(500)
        val refusal = assertThrows<RunnerTransferTooLargeException> { budget.countEntry(hostile) }
        val message = refusal.message.orEmpty()

        assertContains(message, "limit of 1 entries")
        assertFalse(message.any { it.isISOControl() }, "a remote-supplied path must lose its ISO controls")
        assertFalse(message.contains("x".repeat(300)), "a remote-supplied path must be truncated: $message")
    }

    @Test
    fun `a refusal carries no copied file content`() {
        val budget = budget(maxBytes = 8)

        val refusal =
            assertThrows<RunnerTransferTooLargeException> {
                budget.copy(ByteArrayInputStream("SECRET-PAYLOAD".toByteArray()), ByteArrayOutputStream(), "f.bin")
            }
        assertFalse(refusal.message.orEmpty().contains("SECRET"), "a refusal must never carry file content")
    }

    @Test
    fun `a copy within every bound succeeds and is counted`() {
        val budget = budget(maxBytes = 1_000, maxEntries = 2)

        assertEquals(400, copyInto(budget, ByteArray(400), "a.bin").size())
        budget.countEntry("a.bin")
        budget.countEntry("b.bin")
        budget.checkDepth(0, "b.bin")
        budget.checkDeadline("b.bin")
    }
}
