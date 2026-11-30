package homer.app.runners.ssh

import homer.app.exceptions.RunnerTransferTooLargeException
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.TestTimeSource

/**
 * [SftpDownloadBudget]'s refusal text over generated remote paths: a path the agent wrote reaches a log or an
 * error, so every refusal strips its ISO controls and truncates it (ADR-0047 rule 7, CWE-117). The bounds
 * themselves, and the example cases for the text, live in `SftpDownloadBudgetTest`.
 */
class SftpDownloadBudgetPropertyTest {
    /** A remote path of any shape, plus a run long enough to cross the 256-character cap. */
    private val remotePaths: Arb<String> =
        Arb.bind(Arb.list(Arb.element(PATH_CHARS), 0..40).map { it.joinToString("") }, Arb.int(0..300)) { path, filler ->
            path + "x".repeat(filler)
        }

    @Test
    fun `an entry refusal strips the controls from a generated path and truncates it`() =
        runTest {
            checkAll(remotePaths) { remote ->
                val budget = SftpDownloadBudget(maxBytes = 1_000, maxEntries = 0, maxDepth = 3, maxDuration = 1.hours)

                val refusal = assertFailsWith<RunnerTransferTooLargeException> { budget.countEntry(remote) }
                assertNamesSanitisedPath(remote, refusal.message.orEmpty())
            }
        }

    @Test
    fun `a nesting refusal strips the controls from a generated path and truncates it`() =
        runTest {
            checkAll(remotePaths) { remote ->
                val budget = SftpDownloadBudget(maxBytes = 1_000, maxEntries = 10, maxDepth = 0, maxDuration = 1.hours)

                val refusal = assertFailsWith<RunnerTransferTooLargeException> { budget.checkDepth(0, remote) }
                assertNamesSanitisedPath(remote, refusal.message.orEmpty())
            }
        }

    @Test
    fun `a deadline refusal strips the controls from a generated path and truncates it`() =
        runTest {
            checkAll(remotePaths) { remote ->
                val clock = TestTimeSource()
                val budget = SftpDownloadBudget(maxBytes = 1_000, maxEntries = 10, maxDepth = 3, maxDuration = 1.hours, timeSource = clock)
                clock += 2.hours

                val refusal = assertFailsWith<IOException> { budget.checkDeadline(remote) }
                assertNamesSanitisedPath(remote, refusal.message.orEmpty())
            }
        }

    @Test
    fun `a byte refusal strips the controls from a generated path and truncates it`() =
        runTest {
            checkAll(remotePaths) { remote ->
                val budget = SftpDownloadBudget(maxBytes = 0, maxEntries = 10, maxDepth = 3, maxDuration = 1.hours)

                val refusal =
                    assertFailsWith<RunnerTransferTooLargeException> {
                        budget.copy(ByteArrayInputStream(byteArrayOf(1)), ByteArrayOutputStream(), remote)
                    }
                assertNamesSanitisedPath(remote, refusal.message.orEmpty())
            }
        }

    /** The refusal must carry no ISO control character and name [remote] with its controls stripped and 256 chars at most. */
    private fun assertNamesSanitisedPath(
        remote: String,
        message: String,
    ) {
        val named = message.substringAfter("at '").substringBeforeLast("'")
        assertTrue(named.length <= MAX_PATH_CHARS, "the named path must be truncated to $MAX_PATH_CHARS chars: $message")
        assertEquals(remote.filterNot { it.isISOControl() }.take(MAX_PATH_CHARS), named, "refusal for '$remote' named the wrong path")
        assertFalse(message.any { it.isISOControl() }, "a refusal must carry no ISO control character: $message")
    }

    private companion object {
        /** The path cap the refusal truncates to, asserted by the property rather than only by an example. */
        const val MAX_PATH_CHARS = 256

        /** Separators, a quote, the ISO controls (C0, DEL, C1) and a character outside the BMP. */
        val PATH_CHARS =
            listOf(
                'a',
                'Z',
                '0',
                '/',
                '\\',
                '\'',
                '"',
                ' ',
                '.',
                '-',
                '\u0000',
                '\u0001',
                '\n',
                '\r',
                '\t',
                '\u001b',
                '\u007f',
                '\u009f',
                'é',
                '☃',
                // The two halves of a character outside the BMP, so a truncation can split a pair.
                '\uD834',
                '\uDD1E',
            )
    }
}
