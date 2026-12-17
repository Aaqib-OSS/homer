package homer.app.runners.ssh

import homer.app.exceptions.RunnerTransferTooLargeException
import homer.app.runners.BoundedInputStream
import homer.app.runners.TransferTooLargeException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The cumulative bounds of one ssh sync-down — bytes actually copied, entries walked, directory nesting and the
 * wall clock of the whole download — one instance per `download`/`downloadDir` call. The per-round-trip transfer
 * deadline cannot bound a walk of many files; these can (CWE-400, CWE-770, ADR-0047 rule 4).
 */
internal class SftpDownloadBudget(
    private val maxBytes: Long,
    private val maxEntries: Int,
    private val maxDepth: Int,
    private val maxDuration: Duration,
    timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val start: TimeMark = timeSource.markNow()
    private var copied = 0L
    private var entries = 0

    /** Counts one walked remote entry, a file or a directory, refusing the walk past [maxEntries]. */
    fun countEntry(remote: String) {
        entries++
        if (entries > maxEntries) throw denied("$maxEntries entries", remote)
    }

    /** Refuses descending to [depth] below the download root, so remote nesting stays bounded (CWE-674). */
    fun checkDepth(
        depth: Int,
        remote: String,
    ) {
        if (depth >= maxDepth) throw denied("$maxDepth levels", remote)
    }

    /** Refuses a sync-down that outlived [maxDuration]; checked per entry, so no listing or copy outlives it. */
    fun checkDeadline(remote: String) {
        if (start.elapsedNow() > maxDuration) {
            throw IOException("SFTP sync-down exceeded the $maxDuration deadline at '${sanitized(remote)}'")
        }
    }

    /** Streams [input] into [out] under the bytes left, counting the bytes read rather than a declared size. */
    fun copy(
        input: InputStream,
        out: OutputStream,
        remote: String,
    ) {
        val before = copied
        try {
            copied += BoundedInputStream(input, maxBytes - copied).copyTo(out)
        } catch (_: TransferTooLargeException) {
            throw RunnerTransferTooLargeException(
                "SFTP sync-down exceeds the limit of $maxBytes bytes at '${sanitized(remote)}' (copied $before bytes)",
            )
        }
    }

    private fun denied(
        limit: String,
        remote: String,
    ) = RunnerTransferTooLargeException("SFTP sync-down exceeds the limit of $limit at '${sanitized(remote)}'")

    // A remote-supplied path is agent-written: strip ISO controls and truncate it before it reaches a log or an
    // error (ADR-0047 rule 7).
    private fun sanitized(remote: String): String = remote.filterNot { it.isISOControl() }.take(MAX_REMOTE_CHARS)

    private companion object {
        private const val MAX_REMOTE_CHARS = 256
    }
}
