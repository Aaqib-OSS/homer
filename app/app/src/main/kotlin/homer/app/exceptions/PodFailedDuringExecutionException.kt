package homer.app.exceptions

import homer.app.models.PodTermination

/**
 * A worker pod vanished or failed terminally mid-command, or the exec channel into it was lost.
 * A channel-lost [message] already opens with the lost-channel sentence, so it gets no prefix.
 * [stop] carries the termination and its summary; both are null for a lost channel.
 */
class PodFailedDuringExecutionException(
    val reason: String,
    message: String,
    val events: List<String>,
    cause: Throwable? = null,
    private val stop: PodStop? = null,
    channelLost: Boolean = false,
) : RuntimeException(
        when {
            stop?.summary != null -> "Kubernetes stopped the pod: ${stop.summary}"
            channelLost -> message
            else -> "Pod failed during execution ($reason): $message"
        },
        cause,
    ) {
    /** The termination Kubernetes reported for the pod, or null when the channel was lost instead. */
    val termination: PodTermination? get() = stop?.termination
}

/** A pod Kubernetes stopped mid-command: the reported [termination] and its one-line [summary]. */
data class PodStop(
    val termination: PodTermination,
    val summary: String?,
)
