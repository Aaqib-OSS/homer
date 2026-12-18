package homer.app.auth.oidc

internal const val MAX_ENDED_SESSIONS = 256

// Outlives a refresh call in flight at logout: the 5 s IdP timeout plus the 5 s single-flight tail.
internal const val ENDED_SESSION_TTL_MILLIS = 60_000L

/**
 * Refresh-token hashes of sessions a logout ended, each kept [ttlMillis]; at [capacity] the expired go first,
 * then the oldest, so the newest logouts always stay remembered (ADR-0120, ADR-0047 rule 4).
 */
internal class OidcEndedSessions(
    private val capacity: Int = MAX_ENDED_SESSIONS,
    private val ttlMillis: Long = ENDED_SESSION_TTL_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val expiresAt = LinkedHashMap<String, Long>()

    /** Remembers [key] as ended; false when it already was, so its token needs no second revocation. */
    fun end(key: String): Boolean =
        synchronized(lock) {
            pruneLocked()
            if (expiresAt.containsKey(key)) return false
            if (expiresAt.size >= capacity) expiresAt.remove(expiresAt.keys.first())
            expiresAt[key] = nowMillis() + ttlMillis
            true
        }

    fun isEnded(key: String): Boolean =
        synchronized(lock) {
            pruneLocked()
            expiresAt.containsKey(key)
        }

    internal fun size(): Int = synchronized(lock) { expiresAt.size }

    private fun pruneLocked() {
        val now = nowMillis()
        val iterator = expiresAt.values.iterator()
        while (iterator.hasNext() && iterator.next() <= now) iterator.remove()
    }
}
