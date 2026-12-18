package homer.app.auth.oidc

import homer.app.models.OidcSettings
import homer.app.services.Authorizer
import homer.app.services.persistence.OidcAuthorityRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    // When each principal's last completed revocation was stamped, read and written under [mutex] only;
    // never cleared, so it keeps fencing confirms a revocation overtook.
    private val revokedAt = ConcurrentHashMap<String, Long>()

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

    /**
     * Confirms [principal] with [claimValues]; false when [settings] are absent, at capacity, the write fails or a
     * concurrent revocation supersedes the confirmation.
     */
    suspend fun confirm(
        principal: String,
        claimValues: Map<String, Set<String>>,
    ): Boolean {
        val current = settings() ?: return false
        val now = clock.millis()
        // The table write enforces the capacity cap inside its own transaction, so no lock is held across it
        // (SQLite rule 3); memory mirrors only what the table accepted.
        if (!writeConfirmed(principal, claimValues, now, current)) {
            logger.warn("OIDC authority write failed for principal '{}'; refusing confirmation", principal)
            return false
        }
        val granted =
            mutex.withLock {
                purgeLapsed(current)
                // A revocation must not be re-granted from memory (CWE-613): a stamp at or after `now`
                // means the revoke's delete could have taken the row this confirm just wrote.
                if ((revokedAt[principal] ?: Long.MIN_VALUE) >= now) {
                    logger.warn("OIDC authority confirmation for principal '{}' was superseded by a revocation", principal)
                    false
                } else {
                    entries[principal] = Entry(claimValues, now)
                    true
                }
            }
        if (!granted) {
            // The upsert can have landed after the revoke's delete; take the row back so no restart
            // restores the grant memory just refused (CWE-613).
            deleteSupersededRows(principal, now)
        }
        return granted
    }

    /** Revokes [principal]: drops the memory entry and deletes the persisted row; false when the delete failed. */
    suspend fun remove(principal: String): Boolean {
        mutex.withLock { entries.remove(principal) }
        // The delete takes no directory lock (SQLite rule 3); the stamp recorded once it commits fences any
        // confirm still in flight, so memory never grants a row this revocation removed (CWE-613).
        val deleted =
            try {
                repository.delete(principal)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        val stamped = clock.millis()
        mutex.withLock {
            revokedAt[principal] = stamped
            // Anything still resident was put before this stamp, so the delete may have taken its row:
            // drop it, and a row that survives restores the entry at the next restart.
            entries.entries.removeIf { it.key == principal && it.value.confirmedAt <= stamped }
        }
        // A confirm still in flight lands its row after the delete above; take anything it left at or
        // before the stamp back, so no restart restores the revoked grant (CWE-613).
        deleteSupersededRows(principal, stamped)
        if (!deleted) {
            logger.warn(
                "OIDC authority revoke for principal '{}' did not persist; the row restores the grant at the next restart",
                principal,
            )
        }
        return deleted
    }

    /** Deletes the persisted rows lapsed past `sessionMaxAgeMin` and returns how many; 0 when [settings] are absent. */
    suspend fun pruneLapsed(): Int {
        val current = settings() ?: return 0
        return repository.deleteConfirmedBefore(cutoffFor(current, clock.millis()))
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

    private suspend fun writeConfirmed(
        principal: String,
        claimValues: Map<String, Set<String>>,
        confirmedAt: Long,
        current: OidcSettings,
    ): Boolean =
        try {
            repository.upsert(principal, claimValues, confirmedAt, MAX_OIDC_PRINCIPALS, cutoffFor(current, confirmedAt))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    /**
     * Deletes [principal]'s rows confirmed at or before [confirmedAt] — the ones a revocation overtook. Runs
     * outside the mutex (SQLite rule 3); a failure only warns, since memory already refuses the grant and the
     * sweep or the next revoke deletes the row.
     */
    private suspend fun deleteSupersededRows(
        principal: String,
        confirmedAt: Long,
    ) {
        try {
            repository.deleteConfirmedUpTo(principal, confirmedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            logger.warn(
                "OIDC authority cleanup for principal '{}' failed; a superseded row may restore the grant at the next restart",
                principal,
            )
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
        private const val MINUTE_MS = 60_000L
        private val logger = LoggerFactory.getLogger(OidcAuthorityDirectory::class.java)
    }
}
