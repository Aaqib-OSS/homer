package homer.app.runners.kubernetes

import homer.app.exceptions.OutputCapExceededException
import homer.app.infra.KillCause
import homer.app.runners.exceedsOutputCap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/** Waits out one exec channel: the timeout, the output cap, and the final cap check. */
internal class PodExitWait(
    private val maxOutputBytes: Long,
) {
    /**
     * Waits until [remote] exits; throws on cancellation, on [timeout], or when the output passes the
     * cap, setting [kill]'s matching flag first.
     */
    suspend fun await(
        remote: Process,
        stdOut: Path,
        stdErr: Path,
        timeout: Duration,
        kill: KillCause,
    ) {
        val start = System.currentTimeMillis()
        var finished = false
        while (!finished && System.currentTimeMillis() - start < timeout.inWholeMilliseconds) {
            finished = poll(remote, stdOut, stdErr, timeout, kill)
        }
        if (!finished) {
            kill.byTimeout = true
            throw CancellationException("Timeout reached. $timeout.")
        }
    }

    /** One poll of [await]: whether [remote] exited, throwing on cancellation or a passed output cap. */
    private suspend fun poll(
        remote: Process,
        stdOut: Path,
        stdErr: Path,
        timeout: Duration,
        kill: KillCause,
    ): Boolean {
        val finished = remote.waitFor(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
        if (!currentCoroutineContext().isActive) {
            throw CancellationException("Command cancelled after $timeout")
        }
        if (!finished && exceedsOutputCap(stdOut, stdErr, maxOutputBytes)) {
            kill.byCap = true
            throw OutputCapExceededException("Output cap exceeded: $maxOutputBytes bytes.")
        }
        return finished
    }

    /**
     * Fails an exited command whose flushed output passed the cap, which a fast exit can do between the last poll and the
     * channel close. Inline, not via the pod-wide kill, as the command already exited.
     */
    suspend fun failIfOverCap(
        stdOut: Path,
        stdErr: Path,
    ) {
        if (exceedsOutputCap(stdOut, stdErr, maxOutputBytes)) {
            withContext(NonCancellable) {
                stdErr.toFile().appendText("\n[HOMER] Output cap exceeded ($maxOutputBytes bytes)\n")
            }
            throw OutputCapExceededException("Output cap exceeded: $maxOutputBytes bytes.")
        }
    }

    internal companion object {
        /** One poll of [await]: the smallest wait a re-exec's own bound must still fund. */
        internal const val POLL_INTERVAL_MS = 250L
    }
}
