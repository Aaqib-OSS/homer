package homer.app.runners.kubernetes

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** The exec ending [this] process carries, or null for a process Homer did not open over the Kubernetes client. */
internal fun Process.execEnding(): ExecEnding? = (this as? ObservedExecProcess)?.ending()

/**
 * A [Process] Homer opened over the Kubernetes exec websocket, with [probe] fed by the streams it hands out: bytes
 * are counted and never copied, stdin's close is timed, and a destroy is Homer closing the channel (ADR-0103).
 * The probe is a recorder only, so anything it throws is swallowed here and never reaches the exec.
 */
internal class ObservedExecProcess(
    private val remote: Process,
    private val probe: ExecEndingProbe,
) : Process() {
    override fun getOutputStream(): OutputStream = TimedStdin(remote.outputStream, probe)

    override fun getInputStream(): InputStream = CountingStream(remote.inputStream) { runCatching { probe.addStdoutBytes(it) } }

    override fun getErrorStream(): InputStream = CountingStream(remote.errorStream) { runCatching { probe.addStderrBytes(it) } }

    override fun waitFor(): Int = remote.waitFor()

    override fun waitFor(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = remote.waitFor(timeout, unit)

    override fun exitValue(): Int = remote.exitValue()

    override fun destroy() {
        runCatching { probe.markClientClosed() }
        remote.destroy()
    }

    override fun destroyForcibly(): Process {
        runCatching { probe.markClientClosed() }
        remote.destroyForcibly()
        return this
    }

    /** How the channel ended, read without waiting for anything. */
    fun ending(): ExecEnding = probe.snapshot()
}

/** [source]'s bytes handed to [count] as they are read; the content itself is never kept. */
private class CountingStream(
    source: InputStream,
    private val count: (Int) -> Unit,
) : FilterInputStream(source) {
    override fun read(): Int = super.read().also { if (it >= 0) count(1) }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int = super.read(b, off, len).also { if (it > 0) count(it) }
}

/** [source] with its close timed: the stdin close is the one the env-upload race turns on (ADR-0103). */
private class TimedStdin(
    source: OutputStream,
    private val probe: ExecEndingProbe,
) : FilterOutputStream(source) {
    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) = out.write(b, off, len)

    override fun close() {
        runCatching { probe.stdinClosed() }
        super.close()
    }
}
