package homer.app.runners.kubernetes

import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Objects
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun `a bulk stdin write reaches the exec as one write, not one per byte (CWE-400)`() {
        val remoteStdin = CountingOutputStream()
        val process = ObservedExecProcess(remote(stdin = remoteStdin), ExecEndingProbe())
        val bulk = ByteArray(4096) { (it % 251).toByte() }

        process.outputStream.write(bulk)

        assertEquals(1, remoteStdin.calls)
        assertEquals(bulk.toList(), remoteStdin.received.toByteArray().toList())

        val ranged = CountingOutputStream()
        val rangedProcess = ObservedExecProcess(remote(stdin = ranged), ExecEndingProbe())

        rangedProcess.outputStream.write(bulk, 100, 512)

        assertEquals(1, ranged.calls)
        assertEquals(bulk.copyOfRange(100, 612).toList(), ranged.received.toByteArray().toList())
    }

    @Test
    fun `a stdin write with an invalid range throws and sends nothing to the exec`() {
        val remoteStdin = CountingOutputStream()
        val process = ObservedExecProcess(remote(stdin = remoteStdin), ExecEndingProbe())
        val bulk = ByteArray(64)

        assertFailsWith<IndexOutOfBoundsException> { process.outputStream.write(bulk, -1, 10) }
        assertFailsWith<IndexOutOfBoundsException> { process.outputStream.write(bulk, 32, 40) }

        assertEquals(0, remoteStdin.calls)
        assertEquals(0, remoteStdin.received.size())
    }

    @Test
    fun `stdin writes of any chunk sizes reach the exec in as many calls as writes (CWE-400)`() =
        runTest {
            checkAll(50, Arb.list(Arb.byteArray(Arb.int(1..8192), Arb.byte()), 0..8)) { chunks ->
                val remoteStdin = CountingOutputStream()
                val process = ObservedExecProcess(remote(stdin = remoteStdin), ExecEndingProbe())

                chunks.forEach { process.outputStream.write(it) }

                assertEquals(chunks.size, remoteStdin.calls)
                assertContentEquals(chunks.flatMap { it.toList() }.toByteArray(), remoteStdin.received.toByteArray())
            }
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
        stdin: OutputStream = ByteArrayOutputStream(),
    ): Process =
        mockk<Process>(relaxed = true).also {
            every { it.inputStream } returns ByteArrayInputStream(stdout.toByteArray())
            every { it.errorStream } returns ByteArrayInputStream(stderr.toByteArray())
            every { it.outputStream } returns stdin
            every { it.exitValue() } returns 7
            every { it.destroyForcibly() } returns it
        }

    private class CountingOutputStream : OutputStream() {
        val received = ByteArrayOutputStream()
        var calls = 0

        override fun write(b: Int) {
            calls++
            received.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            Objects.checkFromIndexSize(off, len, b.size)
            calls++
            received.write(b, off, len)
        }
    }
}
