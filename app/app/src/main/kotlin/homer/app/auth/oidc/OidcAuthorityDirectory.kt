package homer.app.auth.oidc

import homer.app.services.Authorizer
import homer.app.services.persistence.OidcAuthorityRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

internal const val MAX_OIDC_PRINCIPALS = 10_000

/**
 * Map from an OIDC principal to the claim values its login confirmed, written through to SQLite so it
 * survives a restart; grants are recomputed from the current settings on read, and entries lapse after
 * `sessionMaxAgeMin` (ADR-0120, ADR-0037).
 */
internal class OidcAuthorityDirectory(
    private val settings: () -> OidcSettings?,
    private val clock: Clock,
    private val repository: OidcAuthorityRepository,
) {
    private data class Entry(
        val claimValues: Map<String, Set<String>>,
        val confirmedAt: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val mutex = Mutex()

    /** Loads rows confirmed within `sessionMaxAgeMin`, skipping out-of-range, lapsed and over-capacity rows. */
    suspend fun load() {
        val current = settings() ?: return
        val now = clock.millis()
        repository.loadConfirmedSince(cutoffFor(current, now)).forEach { (principal, confirmed) ->
            val entry = loadableEntry(principal, confirmed, current, now) ?: return@forEach
            if (entries.size >= MAX_OIDC_PRINCIPALS) {
                logger.warn("OIDC authority directory full; skipping persisted principal '{}'", principal)
                return@forEach
            }
            entries[principal] = entry
        }
    }

    /** Confirms [principal] with [claimValues]; false when [settings] are absent, at capacity or the write fails. */
    suspend fun confirm(
        principal: String,
        claimValues: Map<String, Set<String>>,
    ): Boolean =
        withTimeoutOrNull(LOCK_WAIT_MS) {
            // Held across the write so capacity, memory and row stay atomic; the wait is bounded (ADR-0120).
            mutex.withLock { confirmLocked(principal, claimValues) }
        } ?: false

    suspend fun remove(principal: String) {
        val locked =
            withTimeoutOrNull(LOCK_WAIT_MS) {
                mutex.withLock { removeLocked(principal) }
                true
            }
        if (locked == null) entries.remove(principal)
    }

    /** Grants for [principal] under the current settings; null when absent, lapsed, denied or settings are absent. */
    fun grantsFor(principal: String): Authorizer.PrincipalGrants? {
        val current = settings() ?: return null
        val entry = entries[principal] ?: return null
        if (isLapsed(entry, current)) {
            entries.remove(principal, entry)
            return null
        }
        return when (val authority = evaluateAuthority(entry.claimValues, current.access, current.mappings)) {
            is OidcAuthority.Granted -> {
                Authorizer.PrincipalGrants(admin = authority.admin, grants = authority.grants)
            }

            OidcAuthority.NotAllowed,
            OidcAuthority.NoMapping,
            -> {
                null
            }
        }
    }

    private suspend fun confirmLocked(
        principal: String,
        claimValues: Map<String, Set<String>>,
    ): Boolean {
        val current = settings() ?: return false
        purgeLapsed(current)
        if (!entries.containsKey(principal) && entries.size >= MAX_OIDC_PRINCIPALS) return false
        val now = clock.millis()
        if (!writeConfirmed(principal, claimValues, now)) {
            logger.warn("OIDC authority write failed for principal '{}'; refusing confirmation", principal)
            return false
        }
        entries[principal] = Entry(claimValues, now)
        return true
    }

    private suspend fun writeConfirmed(
        principal: String,
        claimValues: Map<String, Set<String>>,
        confirmedAt: Long,
    ): Boolean =
        try {
            repository.upsert(principal, claimValues, confirmedAt)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private suspend fun removeLocked(principal: String) {
        try {
            repository.delete(principal)
        } finally {
            entries.remove(principal)
        }
    }

    private fun loadableEntry(
        principal: String,
        confirmed: Pair<Map<String, Set<String>>, Long>,
        current: OidcSettings,
        now: Long,
    ): Entry? {
        val (claims, confirmedAt) = confirmed
        if (confirmedAt <= 0 || confirmedAt > now) {
            logger.warn("Skipping OIDC authority row for principal '{}' with out-of-range confirmed_at", principal)
            return null
        }
        val entry = Entry(claims, confirmedAt)
        if (confirmedAt <= cutoffFor(current, now)) {
            logger.warn("Skipping lapsed OIDC authority row for principal '{}'", principal)
            return null
        }
        return entry
    }

    private fun purgeLapsed(current: OidcSettings) {
        val cutoff = cutoffFor(current, clock.millis())
        entries.entries.removeIf { it.value.confirmedAt <= cutoff }
    }

    private fun isLapsed(
        entry: Entry,
        current: OidcSettings,
    ): Boolean = entry.confirmedAt <= cutoffFor(current, clock.millis())

    private fun cutoffFor(
        current: OidcSettings,
        now: Long,
    ): Long = now - current.sessionMaxAgeMin.toLong() * MINUTE_MS

    private companion object {
        // Above the 5 s SQLite busy timeout, so a contended write can finish while the wait stays bounded.
        private const val LOCK_WAIT_MS = 15_000L
        private const val MINUTE_MS = 60_000L
        private val logger = LoggerFactory.getLogger(OidcAuthorityDirectory::class.java)
    }
}
