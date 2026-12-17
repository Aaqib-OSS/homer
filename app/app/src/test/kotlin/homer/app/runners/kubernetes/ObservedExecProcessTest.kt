package homer.app.runners.kubernetes

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObservedExecProcessTest {
    @Test
    fun `the byte counts are what was read, and the content itself is never kept`() {
        val probe = ExecEndingProbe()
        val process = ObservedExecProcess(remote("hello stdout", "err!"), probe)

        assertEquals("hello stdout", String(process.inputStream.readBytes()))
        assertEquals("err!", String(process.errorStream.readBytes()))

        val ending = process.ending()
        assertEquals(12L, ending.stdoutBytes)
        assertEquals(4L, ending.stderrBytes)
        assertNull(ending.statusBytes, "output bytes are counted, not copied into the record")
    }

    @Test
    fun `closing stdin is recorded as Homer closing it`() {
        val process = ObservedExecProcess(remote(), ExecEndingProbe())

        process.outputStream.close()

        val ending = process.ending()
        assertTrue(ending.stdinClosed)
        assertFalse(ending.clientClosed, "closing stdin is not the channel ending")
    }

    @Test
    fun `destroying the process is Homer closing the channel`() {
        val remote = remote()
        val process = ObservedExecProcess(remote, ExecEndingProbe())

        process.destroyForcibly()

        assertEquals(ExecLossKind.CLIENT_CLOSED, process.ending().classify())
        verify(exactly = 1) { remote.destroyForcibly() }
    }

    @Test
    fun `destroy marks the same client close`() {
        val remote = remote()
        val process = ObservedExecProcess(remote, ExecEndingProbe())

        process.destroy()

        assertEquals(ExecLossKind.CLIENT_CLOSED, process.ending().classify())
        verify(exactly = 1) { remote.destroy() }
    }

    @Test
    fun `a probe that throws leaves the streams, the exit value and the destroy unchanged`() {
        var calls = 0
        val probe = ExecEndingProbe { if (calls++ == 0) 0L else throw IllegalStateException("clock gone") }
        val remote = remote()
        every { remote.waitFor(any(), any()) } returns true
        val process = ObservedExecProcess(remote, probe)

        process.destroyForcibly()

        assertEquals("hello stdout", String(process.inputStream.readBytes()))
        assertEquals(7, process.exitValue())
        assertTrue(process.waitFor(1, TimeUnit.SECONDS))
        verify(exactly = 1) { remote.destroyForcibly() }
    }

    @Test
    fun `a process Homer did not open carries no ending`() {
        assertNull(mockk<Process>(relaxed = true).execEnding())
    }

    private fun remote(
        stdout: String = "hello stdout",
        stderr: String = "err!",
    ): Process =
        mockk<Process>(relaxed = true).also {
            every { it.inputStream } returns ByteArrayInputStream(stdout.toByteArray())
            every { it.errorStream } returns ByteArrayInputStream(stderr.toByteArray())
            every { it.outputStream } returns ByteArrayOutputStream()
            every { it.exitValue() } returns 7
            every { it.destroyForcibly() } returns it
        }
}
