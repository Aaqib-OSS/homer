package homer.app.models

import homer.app.EnvConstants

/**
 * Which replay a [ReplayStartRequest] is: retry and resume differ only in their span name, trace tag,
 * source attribute key and the resume's two env entries. See ADR-0044.
 */
sealed interface ReplayMode {
    /** The root span's `REQUEST_SOURCE` attribute and its `langfuse.trace.tags` entry. */
    val tag: String

    /** The name of the root span the replay starts under. */
    val spanName: String

    /** The span attribute naming the replayed run. */
    val ofProcessIdAttribute: String

    /** Env entries the replay adds on top of the source run's stored inputs. */
    val extraEnv: Map<String, String>

    data object Retry : ReplayMode {
        override val tag = "retry"
        override val spanName = "agent_retry_request"
        override val ofProcessIdAttribute = "retry.of_process_id"
        override val extraEnv = emptyMap<String, String>()
    }

    /** A resume of [threadId]: its thread plus the recover marker. A stored `HMR_LG_RESUME` still wins. ADR-0044. */
    data class Resume(
        val threadId: String,
    ) : ReplayMode {
        override val tag = "resume"
        override val spanName = "agent_resume_request"
        override val ofProcessIdAttribute = "resume.of_process_id"
        override val extraEnv = mapOf(EnvConstants.LG_THREAD to threadId, EnvConstants.LG_RECOVER to "1")
    }
}

/**
 * A retry or resume of [sourceProcess]: its stored inputs replayed for [agent] as a new run of the
 * same flow. [resolveInputs] and [resolveRootProcessId] run inside the maintenance gate, at dequeue,
 * never at enqueue. ADR-0092.
 */
data class ReplayStartRequest(
    val agent: Agent,
    val sourceProcess: ProcessInfo,
    val mode: ReplayMode,
    val owner: String?,
    // The flow root the replaying caller may see; null when it is hidden. CWE-200, ADR-0058.
    val resolveRootProcessId: suspend () -> Int?,
    val resolveInputs: suspend () -> Map<String, String>,
)

/** A debug start: [agent] with the request's env already merged in, running only [commandIndex]. */
data class DebugStartRequest(
    val agent: Agent,
    val commandIndex: Int,
    val owner: String?,
    val resolveInputs: suspend () -> Map<String, String>,
)
