package homer.app.auth.oidc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import java.security.MessageDigest
import java.util.HexFormat

internal const val MAX_RENEWAL_ENTRIES = 256
internal const val RENEWAL_TAIL_MILLIS = 5_000L

internal sealed interface RenewalFlightResult<out T> {
    data class Completed<T>(
        val value: T,
    ) : RenewalFlightResult<T>

    data object Busy : RenewalFlightResult<Nothing>
}

internal fun refreshTokenKey(refreshToken: String): String =
    HexFormat
        .of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(refreshToken.toByteArray(Charsets.UTF_8)))

/**
 * Coalesces concurrent renewal work per refresh-token hash: one in-flight call per key, finished results
 * kept for a short tail, and a bounded map that sheds as `Busy` instead of evicting (ADR-0120, ADR-0047
 * rules 4–5).
 */
internal class OidcRenewalSingleFlight<T>(
    private val maxEntries: Int = MAX_RENEWAL_ENTRIES,
    maxInFlight: Int = MAX_CONCURRENT_IDP_CALLS,
    private val tailMillis: Long = RENEWAL_TAIL_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val shouldCache: (T) -> Boolean = { true },
) {
    private class Entry<T> {
        val result = CompletableDeferred<RenewalFlightResult<T>>()
        var inFlight: Boolean = true
        var expiresAtMillis: Long = 0L
    }

    private class StartedEntry<T>(
        val entry: Entry<T>,
        val owned: Boolean,
    )

    private val lock = Any()
    private val entries = HashMap<String, Entry<T>>()
    private val permits = Semaphore(maxInFlight)

    suspend fun run(
        key: String,
        operation: suspend () -> T,
    ): RenewalFlightResult<T> {
        val started = startOrFind(key) ?: return RenewalFlightResult.Busy
        if (!started.owned) return started.entry.result.await()
        try {
            return executeOwned(key, started.entry, operation)
        } finally {
            permits.release()
        }
    }

    /** Drops [key]'s entry: callers already waiting on it keep their result, later callers start a new call. */
    fun forget(key: String) {
        synchronized(lock) {
            entries.remove(key)
        }
    }

    internal fun size(): Int =
        synchronized(lock) {
            pruneExpiredLocked()
            entries.size
        }

    private suspend fun executeOwned(
        key: String,
        entry: Entry<T>,
        operation: suspend () -> T,
    ): RenewalFlightResult<T> {
        try {
            val value = operation()
            val completed = RenewalFlightResult.Completed(value)
            finish(key, entry, cache = shouldCache(value))
            entry.result.complete(completed)
            return completed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            abandon(key, entry)
            entry.result.completeExceptionally(e)
            throw e
        } finally {
            // A leader that died mid-call (its cancellation included) must not hand its waiters that
            // cancellation: they get the retryable shed answer instead (ADR-0047 rule 5).
            if (!entry.result.isCompleted) {
                abandon(key, entry)
                entry.result.complete(RenewalFlightResult.Busy)
            }
        }
    }

    private fun startOrFind(key: String): StartedEntry<T>? =
        synchronized(lock) {
            pruneExpiredLocked()
            val current = entries[key]
            if (current != null) return StartedEntry(current, owned = false)
            if (entries.size >= maxEntries || !permits.tryAcquire()) return null
            val entry = Entry<T>()
            entries[key] = entry
            StartedEntry(entry, owned = true)
        }

    private fun finish(
        key: String,
        entry: Entry<T>,
        cache: Boolean,
    ) {
        synchronized(lock) {
            if (cache) {
                entry.inFlight = false
                entry.expiresAtMillis = nowMillis() + tailMillis
            } else {
                entries.remove(key, entry)
            }
        }
    }

    private fun abandon(
        key: String,
        entry: Entry<T>,
    ) {
        synchronized(lock) {
            entries.remove(key, entry)
        }
    }

    private fun pruneExpiredLocked() {
        val now = nowMillis()
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.inFlight && entry.expiresAtMillis <= now) iterator.remove()
        }
    }
}
