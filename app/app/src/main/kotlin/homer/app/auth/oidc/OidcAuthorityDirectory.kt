package homer.app.auth.oidc

import homer.app.services.Authorizer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

internal const val MAX_OIDC_PRINCIPALS = 10_000

/**
 * In-memory map from an OIDC principal to the claim values its login confirmed; grants are recomputed
 * from the current settings on read, and entries lapse after `sessionMaxAgeMin` (ADR-0120, ADR-0037).
 * In memory until the persistence step lands (ADR-0120 amendment, 2026-12-17); its loss fails closed.
 */
internal class OidcAuthorityDirectory(
    private val settings: () -> OidcSettings?,
    private val clock: Clock,
) {
    private data class Entry(
        val claimValues: Map<String, Set<String>>,
        val confirmedAt: Instant,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val lock = Any()

    /** Confirms [principal] with [claimValues]; false when [settings] are absent or the directory is at capacity. */
    fun confirm(
        principal: String,
        claimValues: Map<String, Set<String>>,
    ): Boolean =
        synchronized(lock) {
            val current = settings() ?: return false
            purgeLapsed(current)
            if (!entries.containsKey(principal) && entries.size >= MAX_OIDC_PRINCIPALS) return false
            entries[principal] = Entry(claimValues, clock.instant())
            true
        }

    fun remove(principal: String) {
        entries.remove(principal)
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

    /**
     * Seeds an absent principal from a valid session cookie without refreshing an existing entry; respects capacity.
     * No sweep here: this runs per authenticated request, so lapsed-entry removal stays on [confirm] and [grantsFor].
     */
    internal fun seedIfAbsent(
        principal: String,
        claimValues: Map<String, Set<String>>,
    ) {
        synchronized(lock) {
            if (settings() == null || entries.containsKey(principal) || entries.size >= MAX_OIDC_PRINCIPALS) return
            entries[principal] = Entry(claimValues, clock.instant())
        }
    }

    private fun purgeLapsed(current: OidcSettings) {
        val cutoff = clock.instant().minus(Duration.ofMinutes(current.sessionMaxAgeMin.toLong()))
        entries.entries.removeIf { !it.value.confirmedAt.isAfter(cutoff) }
    }

    private fun isLapsed(
        entry: Entry,
        current: OidcSettings,
    ): Boolean {
        val cutoff = clock.instant().minus(Duration.ofMinutes(current.sessionMaxAgeMin.toLong()))
        return !entry.confirmedAt.isAfter(cutoff)
    }
}
