package homer.app.models

import kotlinx.serialization.Serializable

/**
 * Why one Kubernetes exec channel ended without an exit status, recorded on the run's `runner.termination`
 * and on the step's span; null on every other termination. Every text field is redacted and one-lined by
 * the runner before it is stored here (ADR-0103, ADR-0047 rule 7).
 */
@Serializable
data class ExecLoss(
    /** One of `no_status_close`, `unparsable_status`, `failure_status_no_exit`, `client_closed`. */
    val kind: String,
    /** The websocket close code, or null when the channel failed or was closed by Homer without one. */
    val closeCode: Int? = null,
    /** The close frame's reason, else the failure's class name; never the exec URL (ADR-0103). */
    val closeReason: String = "",
    /** The `v1.Status` frame the pod sent, when one arrived and parsed; null when none did. */
    val status: ExecLossStatus? = null,
    /** Milliseconds from the channel opening to its end. */
    val channelOpenMs: Long = 0,
    /** Bytes Homer read from the channel's stdout and stderr; the content itself is never kept. */
    val stdoutBytes: Long = 0,
    val stderrBytes: Long = 0,
    /** Whether Homer closed the channel's stdin itself. */
    val stdinClosed: Boolean = false,
    /** Milliseconds from that close to the channel's end; null when stdin was never closed. */
    val stdinClosedBeforeEndMs: Long? = null,
)

/** The `v1.Status` frame a lost exec channel carried: the pod's own answer, as far as it got. */
@Serializable
data class ExecLossStatus(
    val status: String = "",
    val reason: String = "",
    val message: String = "",
    /** Each `details.causes` entry's reason and message, at most eight; a cut is marked by the last one. */
    val causes: List<String> = emptyList(),
)
