package homer.app.services.persistence

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory

private const val MAX_LOAD_ROWS = 10_000

private val claimValuesSerializer = MapSerializer(String.serializer(), SetSerializer(String.serializer()))

/**
 * Durable last-confirmed OIDC authority per principal: the claim values a login confirmed and when.
 * SQLite is the durable store — written at login, read once at boot — and the directory's in-memory
 * map serves the reads in between (ADR-0020, ADR-0120).
 */
class OidcAuthorityRepository(
    private val db: DatabaseService,
) {
    /**
     * Records or replaces [principal]'s confirmed [claimValues] at epoch-millis [confirmedAt]. A principal with no
     * row is refused once [maxPrincipals] live rows (confirmed after [liveCutoff]) exist — the count and the insert
     * share one transaction, so concurrent confirms cannot race past the cap. False at the cap.
     */
    suspend fun upsert(
        principal: String,
        claimValues: Map<String, Set<String>>,
        confirmedAt: Long,
        maxPrincipals: Int,
        liveCutoff: Long,
    ): Boolean {
        val encoded = columnJson.encodeToString(claimValuesSerializer, claimValues)
        return db.query {
            val updated =
                OidcPrincipalAuthority.update({ OidcPrincipalAuthority.principal eq principal }) {
                    it[OidcPrincipalAuthority.claimValues] = encoded
                    it[OidcPrincipalAuthority.confirmedAt] = confirmedAt
                }
            if (updated > 0) {
                return@query true
            }
            val live =
                OidcPrincipalAuthority
                    .select(OidcPrincipalAuthority.principal)
                    .where { OidcPrincipalAuthority.confirmedAt greater liveCutoff }
                    .count()
            if (live >= maxPrincipals.toLong()) {
                return@query false
            }
            OidcPrincipalAuthority.insert {
                it[OidcPrincipalAuthority.principal] = principal
                it[OidcPrincipalAuthority.claimValues] = encoded
                it[OidcPrincipalAuthority.confirmedAt] = confirmedAt
            }
            true
        }
    }

    /** Deletes [principal]'s row, if present. */
    suspend fun delete(principal: String) {
        db.query {
            OidcPrincipalAuthority.deleteWhere { OidcPrincipalAuthority.principal eq principal }
        }
    }

    /**
     * Deletes [principal]'s rows confirmed at or before [confirmedAt] and returns how many. The bound keeps a
     * confirmation a revocation overtook from taking a later one's row back.
     */
    suspend fun deleteConfirmedUpTo(
        principal: String,
        confirmedAt: Long,
    ): Int =
        db.query {
            OidcPrincipalAuthority.deleteWhere {
                (OidcPrincipalAuthority.principal eq principal) and
                    (OidcPrincipalAuthority.confirmedAt lessEq confirmedAt)
            }
        }

    /**
     * Rows confirmed strictly after [cutoff] (epoch millis), at most one past the directory's capacity.
     * A row whose `claim_values` cannot be decoded is skipped with a WARN naming only the principal.
     */
    suspend fun loadConfirmedSince(cutoff: Long): Map<String, Pair<Map<String, Set<String>>, Long>> =
        db.read {
            OidcPrincipalAuthority
                .select(OidcPrincipalAuthority.principal, OidcPrincipalAuthority.claimValues, OidcPrincipalAuthority.confirmedAt)
                .where { OidcPrincipalAuthority.confirmedAt greater cutoff }
                .limit(MAX_LOAD_ROWS + 1)
                .mapNotNull { it.toLoaded() }
                .toMap()
        }

    /**
     * Deletes rows confirmed at or before [cutoff] and returns how many. Both the `read { }` pre-check and the
     * delete seek `oidc_principal_authority_confirmed_at`; a tick with nothing due takes no write lock.
     */
    suspend fun deleteConfirmedBefore(cutoff: Long): Int {
        val due =
            db.read {
                OidcPrincipalAuthority
                    .select(OidcPrincipalAuthority.principal)
                    .where { OidcPrincipalAuthority.confirmedAt lessEq cutoff }
                    .limit(1)
                    .any()
            }
        if (!due) return 0
        return db.query {
            OidcPrincipalAuthority.deleteWhere { OidcPrincipalAuthority.confirmedAt lessEq cutoff }
        }
    }

    private fun ResultRow.toLoaded(): Pair<String, Pair<Map<String, Set<String>>, Long>>? {
        val principal = this[OidcPrincipalAuthority.principal]
        return try {
            val claims = columnJson.decodeFromString(claimValuesSerializer, this[OidcPrincipalAuthority.claimValues])
            principal to (claims to this[OidcPrincipalAuthority.confirmedAt])
        } catch (_: IllegalArgumentException) {
            logger.warn("Skipping malformed OIDC authority row for principal '{}'", principal)
            null
        }
    }

    private companion object {
        // Matches the directory's MAX_OIDC_PRINCIPALS; services cannot import the HTTP-layer auth package (ADR-0083).
        private val logger = LoggerFactory.getLogger(OidcAuthorityRepository::class.java)
    }
}
