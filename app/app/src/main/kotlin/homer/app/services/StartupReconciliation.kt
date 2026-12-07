package homer.app.services

import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** The tuning values of one [StartupReconciliation]: the clock the sweep's timestamps are read from. */
@OptIn(ExperimentalTime::class)
data class ReconciliationConfig(
    val clock: () -> Long = { Clock.System.now().epochSeconds },
)

/**
 * Boot-time reconciliation of state left by an unclean shutdown, run once before traffic in this order: the
 * interrupted-run sweep ([InterruptedRunReconciler]) first, then the fire queues recover — mid-fire rows fail and the
 * ones whose trigger already happened fire — and the sweep's hook rows fire before the PENDING replay. See ADR-0020.
 */
internal class StartupReconciliation(
    private val interruptedRuns: InterruptedRunReconciler,
    private val dispatchService: DispatchService,
    private val continuationService: ContinuationService,
    private val hookService: HookService,
    private val config: ReconciliationConfig = ReconciliationConfig(),
) {
    suspend fun reconcile() {
        val interruptedHooks = interruptedRuns.reconcile(config.clock())
        // Fail dispatches interrupted mid-fire (avoid duplicate runs), then fire any that were
        // answered before the crash but never started.
        dispatchService.failOrphanedDispatching()
        dispatchService.refirePendingAnswered()
        // Same crash-safety for continuations: fail any left mid-dispatch, then fire any whose
        // watched process reached a terminal state before this boot (the live hook never ran).
        continuationService.failOrphanedDispatching()
        continuationService.refirePendingTerminal()
        // Same for hooks: fail any left mid-fire, fire the rows the UNKNOWN writes recorded, then replay
        // what is still PENDING; the claim CAS stops a replay double-firing a live row. See ADR-0107.
        hookService.failOrphanedDispatching()
        hookService.onRowsRecorded(interruptedHooks)
        hookService.refirePending()
    }
}
