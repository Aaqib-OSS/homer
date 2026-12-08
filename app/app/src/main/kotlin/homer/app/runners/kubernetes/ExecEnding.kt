package homer.app.runners.kubernetes

import homer.app.infra.SecretRedactor
import homer.app.models.ExecLoss
import homer.app.models.ExecLossStatus
import io.kubernetes.client.openapi.JSON
import io.kubernetes.client.openapi.models.V1Status
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/** Why an exec channel ended without an exit status: the endings client-java collapses into one `-1` (ADR-0103). */
internal enum class ExecLossKind(
    val wire: String,
) {
    /** No `v1.Status` frame arrived: the channel closed, or the websocket failed, first. */
    NO_STATUS_CLOSE("no_status_close"),

    /** A status frame arrived but does not parse as a `v1.Status`. */
    UNPARSABLE_STATUS("unparsable_status"),

    /** A status frame arrived and carried no exit code, so client-java read no exit from it. */
    FAILURE_STATUS_NO_EXIT("failure_status_no_exit"),

    /** Homer closed a channel that had not ended on its own: a destroy, not the pod's answer. */
    CLIENT_CLOSED("client_closed"),
}

/** The status channel of the Kubernetes stream protocol: the only frame client-java parses an exit code from. */
internal const val STATUS_CHANNEL = 3

/** The most of a status frame kept. The frame itself is parsed whole; only the copy kept for the record is capped. */
internal const val MAX_STATUS_FRAME_BYTES = 16 * 1024

/** The most `details.causes` entries recorded, and the marker that says the rest were cut. */
private const val MAX_CAUSES = 8
private const val CAUSE_CUT = "… (more causes cut)"
private const val CUT = "…"

/**
 * How one exec channel ended, filled by the websocket listener and the process's streams without ever waiting or
 * blocking. The first ending wins: a close, a status frame or a failure that already ended the channel is never
 * relabelled by Homer's own later destroy (ADR-0103).
 */
internal class ExecEndingProbe(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val openedAtMs = nowMs()
    private val stdout = AtomicLong()
    private val stderr = AtomicLong()
    private val statusFrame = ByteArrayOutputStream()
    private var endedAtMs: Long? = null
    private var closeCode: Int? = null
    private var closeReason: String? = null
    private var failureClass: String? = null
    private var statusArrived = false
    private var clientClosed = false
    private var stdinClosedAtMs: Long? = null

    /** The websocket closed with [code] and [reason]; [code] is null when the peer sent no close frame. */
    fun closed(
        code: Int?,
        reason: String?,
    ) {
        end {
            closeCode = code
            closeReason = reason.orEmpty()
        }
    }

    /** The websocket failed with [error], whose class stands in for the close reason when none arrived. */
    fun failed(error: Throwable) =
        end {
            failureClass = error.javaClass.simpleName
        }

    /** A status frame arrived: the pod sent its answer, whatever its bytes turn out to be. */
    fun statusFrameArrived() {
        synchronized(lock) { statusArrived = true }
    }

    /** One read of that frame's payload, kept up to [MAX_STATUS_FRAME_BYTES]. */
    fun statusChunk(
        chunk: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (length <= 0) return
        synchronized(lock) {
            statusArrived = true
            val room = MAX_STATUS_FRAME_BYTES - statusFrame.size()
            if (room > 0) statusFrame.write(chunk, offset, minOf(room, length))
        }
    }

    fun addStdoutBytes(count: Int) {
        stdout.addAndGet(count.toLong())
    }

    fun addStderrBytes(count: Int) {
        stderr.addAndGet(count.toLong())
    }

    /** Homer closed the channel's stdin, at the end of an env upload or a script's own input. */
    fun stdinClosed() {
        synchronized(lock) { if (stdinClosedAtMs == null) stdinClosedAtMs = nowMs() }
    }

    /** Homer destroyed the channel: an ending only when nothing else had already ended it. */
    fun markClientClosed() =
        end {
            clientClosed = true
        }

    /** The first ending wins; a later one is Homer's own cleanup of a channel that had already ended. */
    private fun end(record: () -> Unit) {
        synchronized(lock) {
            if (endedAtMs != null) return
            record()
            endedAtMs = nowMs()
        }
    }

    /** Everything recorded so far, as one immutable reading. */
    fun snapshot(): ExecEnding =
        synchronized(lock) {
            val end = endedAtMs ?: nowMs()
            val stdinAt = stdinClosedAtMs
            ExecEnding(
                closeCode = closeCode,
                closeReason = closeReason ?: failureClass.orEmpty(),
                statusBytes = if (statusArrived) statusFrame.toByteArray() else null,
                channelOpenMs = (end - openedAtMs).coerceAtLeast(0L),
                stdoutBytes = stdout.get(),
                stderrBytes = stderr.get(),
                stdinClosed = stdinAt != null,
                stdinClosedBeforeEndMs = stdinAt?.let { (end - it).coerceAtLeast(0L) },
                clientClosed = clientClosed,
            )
        }
}

/** One immutable reading of an [ExecEndingProbe]: what the channel did, and when, as the run records it. */
internal data class ExecEnding(
    val closeCode: Int?,
    val closeReason: String,
    val statusBytes: ByteArray?,
    val channelOpenMs: Long,
    val stdoutBytes: Long,
    val stderrBytes: Long,
    val stdinClosed: Boolean,
    val stdinClosedBeforeEndMs: Long?,
    val clientClosed: Boolean,
) {
    /** Which of the endings client-java collapsed into one `-1` this was (ADR-0103). */
    fun classify(): ExecLossKind =
        when {
            clientClosed -> ExecLossKind.CLIENT_CLOSED
            statusBytes == null -> ExecLossKind.NO_STATUS_CLOSE
            status() == null -> ExecLossKind.UNPARSABLE_STATUS
            else -> ExecLossKind.FAILURE_STATUS_NO_EXIT
        }

    /** [this] ending as the run keeps it: every text redacted against [env], one line, capped, cut marked. */
    fun toExecLoss(env: Map<String, String>): ExecLoss {
        val redactor = execUrlRedactor(env)
        val parsed = status()
        return ExecLoss(
            kind = classify().wire,
            closeCode = closeCode,
            closeReason = clean(closeReason, redactor),
            status =
                parsed?.let {
                    ExecLossStatus(
                        status = clean(it.status.orEmpty(), redactor),
                        reason = clean(it.reason.orEmpty(), redactor),
                        message = clean(it.message.orEmpty(), redactor),
                        causes = causes(it, redactor),
                    )
                },
            channelOpenMs = channelOpenMs,
            stdoutBytes = stdoutBytes,
            stderrBytes = stderrBytes,
            stdinClosed = stdinClosed,
            stdinClosedBeforeEndMs = stdinClosedBeforeEndMs,
        )
    }

    /** The frame parsed the way `Exec.parseExitCode` parses it; null when it does not parse as a `v1.Status`. */
    private fun status(): V1Status? =
        statusBytes?.let {
            runCatching {
                JSON.deserialize<V1Status>(String(it, StandardCharsets.UTF_8), V1Status::class.java)
            }.getOrNull()
        }

    private fun causes(
        status: V1Status,
        redactor: SecretRedactor,
    ): List<String> {
        val all = status.details?.causes.orEmpty()
        val kept = all.take(if (all.size > MAX_CAUSES) MAX_CAUSES - 1 else MAX_CAUSES)
        val lines = kept.map { clean("${it.reason.orEmpty()}: ${it.message.orEmpty()}", redactor) }
        return if (all.size > MAX_CAUSES) lines + CAUSE_CUT else lines
    }
}

/** [text] without its exec URL, with credential-length env values masked, one line, capped, its cut marked. */
private fun clean(
    text: String,
    redactor: SecretRedactor,
): String {
    val redacted = redactor.redact(withoutExecUrl(text))
    val line = redacted.toOneLine()
    // The marker says the cap cut content: the one-lined text must have filled it, not merely have
    // been longer before its whitespace collapsed.
    return if (redacted.length > TERMINATION_MESSAGE_MAX_CHARS && line.length >= TERMINATION_MESSAGE_MAX_CHARS) {
        line.dropLast(1) + CUT
    } else {
        line
    }
}
