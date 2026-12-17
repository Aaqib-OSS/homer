package homer.app.services

import homer.app.exceptions.MaintenanceQueueFullException
import homer.app.exceptions.MaintenanceWaitTimeoutException
import homer.app.exceptions.ServerDrainingException
import homer.app.models.MaintenanceConfig
import homer.app.models.MaintenanceResponse
import homer.app.services.persistence.ServerMetaRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/** The permit a start holds from leaving the gate until its run exists; it caps a release drain at
 * `releaseConcurrency` starts at a time. Releasing twice is harmless. See ADR-0092. */
internal fun interface MaintenanceSlot {
    fun release()
}

/** The gate's injectable knobs: the scope its release drain runs on, its clock, and the shutdown
 * drain flag (`homer.app.isDraining`) as a lambda, keeping this Services type off the HTTP layer.
 * While the flag is set, a non-admitted start is refused, never parked. See ADR-0102. */
internal data class MaintenanceModeTuning(
    val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
    val now: () -> Long = { Instant.now().epochSecond },
    val isDraining: () -> Boolean = { false },
)

/** Admin maintenance mode: the admission gate every non-cron start passes while an operator
 * replaces Homer. Durable flag; held-back starts wait in a bounded FIFO queue released in order,
 * validated at dequeue not enqueue; an admitted start does not park. See [gated], ADR-0092, ADR-0102. */
internal class MaintenanceModeService(
    private val repository: ServerMetaRepository,
    private val config: MaintenanceConfig,
    initialEnabled: Boolean,
    private val logger: Logger,
    tuning: MaintenanceModeTuning = MaintenanceModeTuning(),
) {
    private val scope = tuning.scope
    private val now = tuning.now
    private val draining = tuning.isDraining

    /** A parked start: [released] is completed when its turn comes, [done] when it leaves the gate. */
    private class Waiter(
        val owner: String?,
        val released: CompletableDeferred<Unit> = CompletableDeferred(),
        val done: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val enabled = AtomicBoolean(initialEnabled)

    /** Epoch seconds the mode was turned on; null while off, and for a mode already on at boot. */
    private val since = AtomicReference<Long?>(null)

    private val lock = Any()
    private val queue = ArrayDeque<Waiter>()
    private val perPrincipal = HashMap<String, Int>()
    private val releaseSlots = Semaphore(config.releaseConcurrency)

    fun isEnabled(): Boolean = enabled.get()

    /** The shutdown drain flag, as [gated] and `AgentRunStarter` read it: while set, a non-admitted
     * start is refused and a server-derived start is admitted from its live parent. See ADR-0102. */
    fun isDraining(): Boolean = draining()

    fun queueDepth(): Int = synchronized(lock) { queue.size }

    /** The toggle endpoint's read model: the flag, when it was turned on, and the current depth. */
    fun snapshot(): MaintenanceResponse = MaintenanceResponse(enabled = enabled.get(), since = since.get(), queued = queueDepth())

    /** Persists and applies the flag. The write lands first: a failed write leaves the mode where
     * it was, so the stored state and the in-memory one never disagree. */
    suspend fun setEnabled(enabled: Boolean) {
        repository.writeMaintenanceMode(enabled)
        // The flag flips under the same lock [awaitRelease] enqueues under, so a start can
        // never slip into the queue after the release drain has already found it empty.
        synchronized(lock) {
            this.enabled.set(enabled)
            since.set(if (enabled) now() else null)
        }
        if (enabled) {
            logger.warn("Maintenance mode enabled: cron fires are skipped and new starts are queued")
        } else {
            logger.warn("Maintenance mode disabled: releasing {} queued start(s)", queueDepth())
            releaseQueuedStarts()
        }
    }

    /** Parks the caller while the mode is on, returning when it is off and the caller's turn in the
     * release drain's arrival order comes up; throws when the queue bound or wait runs out — the
     * start never runs and is never replayed. The returned slot must be released once its run exists. */
    suspend fun awaitRelease(owner: String?): MaintenanceSlot {
        if (!enabled.get()) return NO_SLOT
        val waiter = enqueue(owner) ?: return NO_SLOT
        logger.info("Maintenance mode is on: start queued (depth {})", queueDepth())
        var parked = true
        try {
            val released = withTimeoutOrNull(config.queueWaitSec.seconds) { waiter.released.await() }
            if (released == null) {
                remove(waiter)
                throw MaintenanceWaitTimeoutException(config.queueWaitSec.seconds)
            }
            parked = false
            return MaintenanceSlot { waiter.done.complete(Unit) }
        } finally {
            // A caller that left while parked (timeout, cancellation, stop()) pins no release slot and leaves
            // no phantom entry overstating `queued`; removing a waiter the drain already popped is a no-op.
            if (parked) {
                remove(waiter)
                waiter.done.complete(Unit)
            }
        }
    }

    /** Fails every parked start with the wait-timeout error and stops the release drain, so a
     * shutdown does not leave callers holding a request until the drain window expires. */
    fun stop() {
        val parked =
            synchronized(lock) {
                val all = queue.toList()
                queue.clear()
                perPrincipal.clear()
                all
            }
        parked.forEach { it.released.completeExceptionally(MaintenanceWaitTimeoutException(config.queueWaitSec.seconds)) }
        scope.cancel()
    }

    /** Adds [owner]'s start to the tail of the queue, or returns null when the mode just went off. */
    private fun enqueue(owner: String?): Waiter? {
        val waiter = Waiter(owner)
        try {
            synchronized(lock) {
                if (!enabled.get()) return null
                if (queue.size >= config.maxQueuedStarts) {
                    throw MaintenanceQueueFullException(config.maxQueuedStarts)
                }
                val held = perPrincipal[ownerKey(owner)] ?: 0
                if (held >= config.maxQueuedStartsPerPrincipal) {
                    throw MaintenanceQueueFullException(config.maxQueuedStartsPerPrincipal, perPrincipal = true)
                }
                queue.addLast(waiter)
                perPrincipal[ownerKey(owner)] = held + 1
            }
        } catch (e: MaintenanceQueueFullException) {
            // Logged outside the lock: the appenders are synchronous, and a shed flood must not
            // serialize arriving callers behind log I/O held under the queue lock.
            logger.warn(
                if (e.perPrincipal) {
                    "Maintenance start queue holds {} starts for this caller; shedding the start"
                } else {
                    "Maintenance start queue is full ({}); shedding the start"
                },
                e.bound,
            )
            throw e
        }
        return waiter
    }

    /** Drops a waiter whose caller left the gate (timeout or cancellation) before its turn came;
     *  a waiter the drain already popped is a no-op. */
    private fun remove(waiter: Waiter) {
        synchronized(lock) {
            if (queue.remove(waiter)) decrement(waiter.owner)
        }
    }

    /** Releases parked starts in arrival order, at most [MaintenanceConfig.releaseConcurrency] at a
     * time, stopping if the mode goes on again. Take the slot and the wake-up **in the loop**, not
     * by a coroutine per waiter — arrival order is the point; only a released run's wait runs off it. */
    private fun releaseQueuedStarts() {
        scope.launch {
            while (true) {
                val waiter = nextWaiter() ?: break
                releaseSlots.acquire()
                waiter.released.complete(Unit)
                scope.launch {
                    try {
                        // The slot is held until the released start's run exists, not merely until its
                        // caller wakes: that bounds the flood at the runners. See ADR-0092.
                        waiter.done.await()
                    } finally {
                        releaseSlots.release()
                    }
                }
            }
        }
    }

    /** Pops the oldest parked start, or null while the mode is on or the queue is empty. */
    private fun nextWaiter(): Waiter? =
        synchronized(lock) {
            if (enabled.get()) return null
            queue.removeFirstOrNull()?.also { decrement(it.owner) }
        }

    /** Caller holds [lock]. */
    private fun decrement(owner: String?) {
        val key = ownerKey(owner)
        val left = (perPrincipal[key] ?: 0) - 1
        if (left <= 0) perPrincipal.remove(key) else perPrincipal[key] = left
    }

    /** Callers with no principal (unsecured mode, system paths) share one per-principal bucket. */
    private fun ownerKey(owner: String?): String = owner ?: ""

    private companion object {
        /** The slot for a start the mode never parked: releasing it does nothing. */
        val NO_SLOT = MaintenanceSlot { }
    }
}

/** Park behind the gate, run [start] when the mode is off and this start's turn comes, release the
 * slot in `finally`; its preflight and input resolution belong inside [start], so a released start is
 * validated at dequeue. [admitted] work never queues; otherwise the drain sheds it. See ADR-0092, ADR-0102. */
internal suspend fun <T> MaintenanceModeService.gated(
    owner: String?,
    admitted: Boolean = false,
    start: suspend () -> T,
): T {
    if (admitted) return start()
    if (isDraining()) throw ServerDrainingException()
    val slot = awaitRelease(owner)
    try {
        return start()
    } finally {
        slot.release()
    }
}
