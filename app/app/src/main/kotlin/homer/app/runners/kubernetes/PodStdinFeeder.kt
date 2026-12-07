package homer.app.runners.kubernetes

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.OutputStream

/** Feeds one command's stdin, bounded: a pod that never drains it must not block the caller. */
internal class PodStdinFeeder(
    private val pumpJoinMs: Long,
) {
    /**
     * Feeds [stdIn] on its own job, so a container that never drains stdin cannot block the caller; a kill unblocks the
     * write. Failures are swallowed: a broken pipe on teardown or an early exit is not the command's fault.
     */
    fun feed(
        scope: CoroutineScope,
        remote: Process,
        stdIn: String,
    ): Job =
        scope.launch {
            runCatching {
                remote.outputStream.use { it.writeAndClose(stdIn) }
            }
        }

    /**
     * Waits for the stdin writer after the command exited, at most [pumpJoinMs]: a pod that never
     * drained its stdin, with a child still holding the exec open, would block the write, and this
     * wait, forever. Past the bound the stream is closed, failing the blocked write as a kill would.
     */
    suspend fun join(
        remote: Process,
        stdInJob: Job,
    ) {
        if (withTimeoutOrNull(pumpJoinMs) { stdInJob.join() } != null) return
        runCatching { remote.outputStream.close() }
        stdInJob.join()
    }

    private fun OutputStream.writeAndClose(s: String) {
        write(s.toByteArray(Charsets.UTF_8))
        flush()
    }
}
