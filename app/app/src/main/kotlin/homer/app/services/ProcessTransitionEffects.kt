package homer.app.services

import homer.app.services.persistence.HookRecording
import homer.app.services.persistence.RecordedHooks

/**
 * What other services do around a [ProcessManager] transition: the hooks the transition records, the firing of the rows
 * it wrote, and the release of per-process state held outside the repository when capacity evicts a row. One port, so the
 * manager's constructor stays a list of collaborators. ADR-0107.
 */
interface ProcessTransitionEffects {
    /**
     * The hooks this transition records, resolved from the current catalog with no database read, so it
     * is safe inside the write transaction; null records none.
     */
    fun hookRecording(): HookRecording? = null

    /** Fires the hook rows a transition recorded, after its write committed, never inside it. */
    suspend fun onHooksRecorded(recorded: RecordedHooks) = Unit

    /** Releases the per-process state held elsewhere when capacity eviction drops the row. */
    suspend fun onProcessEvicted(processId: Int) = Unit

    companion object {
        /** A manager wired without a hook catalog or external per-process state: every effect is a no-op. */
        val NONE: ProcessTransitionEffects = object : ProcessTransitionEffects {}
    }
}
