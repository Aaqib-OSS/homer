package homer.app.infra

import java.util.concurrent.ConcurrentHashMap

/**
 * Bounds the concurrent SSE / long-poll streams one caller may hold open, so streams cannot exhaust server
 * resources. The caller key is the authenticated principal, or the client host when unsecured (ADR-0014).
 * In-memory and single-node, like the streams themselves.
 */
class SseConnectionLimiter(
    private val maxPerCaller: Int = DEFAULT_MAX_PER_CALLER,
) {
    private val counts = ConcurrentHashMap<String, Int>()

    /** Increments the caller's count if it is under the cap; returns false (no change) at the cap. */
    fun tryAcquire(key: String): Boolean {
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
        return acquired
    }

    /** Decrements the caller's count, dropping the entry at zero in the same per-key update. */
    fun release(key: String) {
        counts.computeIfPresent(key) { _, held -> (held - 1).takeIf { it > 0 } }
    }

    companion object {
        const val DEFAULT_MAX_PER_CALLER = 100
    }
}
