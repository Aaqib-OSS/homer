package homer.app.infra

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounds the concurrent SSE / long-poll streams: `maxPerCaller` per caller and `maxTotal` server-wide, so
 * streams cannot exhaust server resources. The caller key is the authenticated principal, or the client host
 * when unsecured (ADR-0014). In-memory and single-node, like the streams themselves.
 */
class SseConnectionLimiter(
    private val maxPerCaller: Int = DEFAULT_MAX_PER_CALLER,
    private val maxTotal: Int = DEFAULT_MAX_TOTAL,
) {
    private val counts = ConcurrentHashMap<String, Int>()
    private val total = AtomicInteger()

    /** Takes one server-wide slot and increments the caller's count, or returns false (no change) at either cap. */
    fun tryAcquire(key: String): Boolean {
        if (!reserveGlobalSlot()) return false
        var acquired = false
        counts.compute(key) { _, held ->
            val current = held ?: 0
            if (current >= maxPerCaller) {
                held
            } else {
                acquired = true
                current + 1
            }
        }
        if (!acquired) total.decrementAndGet()
        return acquired
    }

    /** Frees the caller's slot and one server-wide slot, dropping the entry at zero; an unknown key frees none. */
    fun release(key: String) {
        var released = false
        counts.computeIfPresent(key) { _, held ->
            released = true
            (held - 1).takeIf { it > 0 }
        }
        if (released) total.decrementAndGet()
    }

    /** Reserves one server-wide slot, or returns false at [maxTotal] without changing the count. */
    private fun reserveGlobalSlot(): Boolean {
        while (true) {
            val current = total.get()
            if (current >= maxTotal) return false
            if (total.compareAndSet(current, current + 1)) return true
        }
    }

    companion object {
        const val DEFAULT_MAX_PER_CALLER = 100
        const val DEFAULT_MAX_TOTAL = 1000
    }
}
