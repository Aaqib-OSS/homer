package homer.app.auth.oidc

/** Bounds the ended set: each entry is a 64-char hex hash and a deadline, under 1 MiB in all. */
internal const val MAX_ENDED_SESSIONS = 4096

// Outlives a refresh call in flight at logout: the 5 s IdP timeout plus the 5 s single-flight tail.
internal const val ENDED_SESSION_FLOOR_MILLIS = 60_000L

/**
 * Refresh-token hashes of sessions a logout ended, each kept until its own deadline; at [capacity] the expired go
 * first, then the entry that expires soonest, so the longest-lived logouts stay remembered (ADR-0120, ADR-0047 rule 4).
 */
internal class OidcEndedSessions(
    private val capacity: Int = MAX_ENDED_SESSIONS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val expiresAt = HashMap<String, Long>()

    /**
     * Remembers [key] as ended until [untilMillis], and at least [ENDED_SESSION_FLOOR_MILLIS] from now; false when
     * it already was, so its token needs no second revocation.
     */
    fun end(
        key: String,
        untilMillis: Long,
    ): Boolean =
        synchronized(lock) {
            val now = nowMillis()
            if (liveLocked(key, now)) return false
            if (!expiresAt.containsKey(key) && expiresAt.size >= capacity) evictLocked(now)
            expiresAt[key] = maxOf(untilMillis, now + ENDED_SESSION_FLOOR_MILLIS)
            true
        }

    fun isEnded(key: String): Boolean = synchronized(lock) { liveLocked(key, nowMillis()) }

    internal fun size(): Int = synchronized(lock) { expiresAt.size }

    private fun liveLocked(
        key: String,
        now: Long,
    ): Boolean = (expiresAt[key] ?: return false) > now

    private fun evictLocked(now: Long) {
        expiresAt.values.removeIf { it <= now }
        if (expiresAt.size < capacity) return
        expiresAt.entries.minByOrNull { it.value }?.let { expiresAt.remove(it.key) }
    }
}
