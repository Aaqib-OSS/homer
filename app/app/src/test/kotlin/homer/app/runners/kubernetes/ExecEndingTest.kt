package homer.app.runners.kubernetes

import homer.app.models.ExecLossStatus
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExecEndingTest {
    @Test
    fun `the four kinds are the ones the ticket names`() {
        assertEquals(
            listOf("no_status_close", "unparsable_status", "failure_status_no_exit", "client_closed"),
            ExecLossKind.entries.map { it.wire },
        )
    }

    @Test
    fun `a close with no status frame is a close without a status`() {
        assertEquals(ExecLossKind.NO_STATUS_CLOSE, ending(closeCode = 1006, closeReason = "gone").classify())
    }

    @Test
    fun `status bytes that do not parse are an unparsable status`() {
        assertEquals(ExecLossKind.UNPARSABLE_STATUS, ending(statusBytes = "not json at all".toByteArray()).classify())
    }

    @Test
    fun `a Failure status carrying no exit code is a failure status without an exit`() {
        val failure = """{"status":"Failure","reason":"InternalError","message":"lost connection to the kubelet"}"""

        assertEquals(ExecLossKind.FAILURE_STATUS_NO_EXIT, ending(statusBytes = failure.toByteArray()).classify())
    }

    @Test
    fun `Homer destroying a channel nothing else ended is a client close`() {
        assertEquals(ExecLossKind.CLIENT_CLOSED, ending(clientClosed = true).classify())
    }

    @Test
    fun `a client close never relabels a channel that had already ended`() {
        val probe = ExecEndingProbe()
        probe.closed(1000, "Normal close")
        probe.failed(IOException("after the close"))
        probe.markClientClosed()

        val ending = probe.snapshot()
        assertEquals(ExecLossKind.NO_STATUS_CLOSE, ending.classify())
        assertEquals(1000, ending.closeCode)
        assertEquals("Normal close", ending.closeReason)
    }

    @Test
    fun `a websocket failure with no close frame is a close without a status`() {
        val probe = ExecEndingProbe()
        probe.failed(IOException("connection reset"))

        val ending = probe.snapshot()
        assertEquals(ExecLossKind.NO_STATUS_CLOSE, ending.classify())
        assertEquals("IOException", ending.closeReason, "the failure's class stands in for the missing close reason")
    }

    @Test
    fun `a close the peer sent no code or reason for is recorded without them`() {
        val probe = ExecEndingProbe()
        probe.closed(null, null)

        val ending = probe.snapshot()
        assertNull(ending.closeCode)
        assertEquals("", ending.closeReason)
    }

    @Test
    fun `the record carries the open time, the byte counts and the stdin close`() {
        val clock = Clock()
        val probe = ExecEndingProbe { clock.now }
        probe.addStdoutBytes(120)
        probe.addStderrBytes(7)
        probe.stdinClosed()
        clock.tick(30)
        probe.closed(1006, "gone")

        val loss = probe.snapshot().toExecLoss(emptyMap())

        assertEquals(30L, loss.channelOpenMs)
        assertEquals(120L, loss.stdoutBytes)
        assertEquals(7L, loss.stderrBytes)
        assertTrue(loss.stdinClosed)
        assertEquals(30L, loss.stdinClosedBeforeEndMs)
    }

    @Test
    fun `an env value in the pod's status never reaches the record, raw or encoded`() {
        val secret = "s3cr3t/t0ken+value"
        val encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
        val status = """{"status":"Failure","message":"token $secret refused","details":{"causes":[{"message":"$encoded"}]}}"""

        val loss = ending(statusBytes = status.toByteArray()).toExecLoss(mapOf("TOKEN" to secret))

        val recorded = loss.toString()
        assertFalse(recorded.contains(secret), "the raw env value must not be recorded: $recorded")
        assertFalse(recorded.contains(encoded), "the URL-encoded env value must not be recorded: $recorded")
        assertTrue(recorded.contains("***"), "the value is masked, not dropped: $recorded")
    }

    @Test
    fun `an exec URL in the close reason becomes a placeholder`() {
        val reason = "wss://api/api/v1/namespaces/homer/pods/pod-1/exec?command=env&command=SECRET%3Dabc closed"

        val loss = ending(closeCode = 1006, closeReason = reason).toExecLoss(emptyMap())

        assertFalse(loss.closeReason.contains("command="), "the URL must not be recorded: ${loss.closeReason}")
        assertTrue(loss.closeReason.contains("[exec URL]"), "the URL is masked, not dropped: ${loss.closeReason}")
    }

    @Test
    fun `a long status message whose whitespace collapses under the cap is not marked as cut`() {
        // Far over the cap before one-lining, far under it after: only collapsed whitespace was cut.
        val message = (1..20).joinToString(" ".repeat(100)) { "abc" }

        val loss = ending(statusBytes = """{"status":"Failure","message":"$message"}""".toByteArray()).toExecLoss(emptyMap())

        val recorded = loss.status?.message.orEmpty()
        assertTrue(recorded.length < TERMINATION_MESSAGE_MAX_CHARS, "the one-lined text is well under the cap")
        assertFalse(recorded.endsWith("…"), "no cut happened, so none is marked: ${recorded.takeLast(12)}")
    }

    @Test
    fun `a status message past the cap is cut and marked`() {
        val message = "x".repeat(TERMINATION_MESSAGE_MAX_CHARS + 200)

        val loss = ending(statusBytes = """{"status":"Failure","message":"$message"}""".toByteArray()).toExecLoss(emptyMap())

        val recorded = loss.status?.message.orEmpty()
        assertEquals(TERMINATION_MESSAGE_MAX_CHARS, recorded.length)
        assertTrue(recorded.endsWith("…"), "the cut is marked: ${recorded.takeLast(8)}")
    }

    @Test
    fun `more causes than the record keeps are cut and marked`() {
        val causes = (1..12).joinToString(",") { """{"reason":"Cause$it","message":"m$it"}""" }

        val loss = ending(statusBytes = """{"status":"Failure","details":{"causes":[$causes]}}""".toByteArray()).toExecLoss(emptyMap())

        val recorded = loss.status?.causes.orEmpty()
        assertEquals(8, recorded.size)
        assertEquals("Cause1: m1", recorded.first())
        assertEquals("… (more causes cut)", recorded.last())
    }

    @Test
    fun `a status frame larger than the frame cap is kept only up to the cap`() {
        val probe = ExecEndingProbe()
        val causes = (1..40).joinToString(",") { """{"reason":"Cause$it","message":"${"m".repeat(512)}"}""" }
        val frame = """{"status":"Failure","details":{"causes":[$causes]}}""".toByteArray()
        assertTrue(frame.size > MAX_STATUS_FRAME_BYTES, "the fixture frame must exceed the cap")

        probe.statusChunk(frame, 0, frame.size)

        val ending = probe.snapshot()
        assertEquals(MAX_STATUS_FRAME_BYTES, ending.statusBytes?.size, "the kept copy stops at the cap")
        assertEquals(ExecLossKind.UNPARSABLE_STATUS, ending.classify(), "a frame cut mid-JSON no longer parses")
        assertNull(ending.toExecLoss(emptyMap()).status, "a frame the cap cut records no parsed status")
    }

    @Test
    fun `a status frame with no fields still parses, so it is not an unparsable status`() {
        val loss = ending(statusBytes = "{}".toByteArray()).toExecLoss(emptyMap())

        assertEquals(ExecLossKind.FAILURE_STATUS_NO_EXIT.wire, loss.kind)
        assertEquals(ExecLossStatus(), assertNotNull(loss.status))
    }

    private fun ending(
        closeCode: Int? = null,
        closeReason: String = "",
        statusBytes: ByteArray? = null,
        clientClosed: Boolean = false,
    ) = ExecEnding(
        closeCode = closeCode,
        closeReason = closeReason,
        statusBytes = statusBytes,
        channelOpenMs = 0,
        stdoutBytes = 0,
        stderrBytes = 0,
        stdinClosed = false,
        stdinClosedBeforeEndMs = null,
        clientClosed = clientClosed,
    )

    private class Clock {
        var now = 0L

        fun tick(ms: Long) {
            now += ms
        }
    }
}
