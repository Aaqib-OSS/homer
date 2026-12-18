package homer.app.auth.oidc

import homer.app.models.Grant
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping

/** The result of the access gate and claim-to-authority mapping (ADR-0120). */
internal sealed interface OidcAuthority {
    data class Granted(
        val admin: Boolean,
        val grants: List<Grant>,
    ) : OidcAuthority

    data object NotAllowed : OidcAuthority

    data object NoMapping : OidcAuthority
}

/**
 * Reads claim values by a dot-separated object-key path from the JSON claim set.
 * Non-string, non-array and missing data yield an empty set; never throws.
 */
internal object OidcClaimPath {
    fun values(
        claims: Map<String, Any?>,
        path: String,
    ): Set<String> =
        try {
            walk(claims, path.split('.'))
        } catch (_: Exception) {
            emptySet()
        }

    private fun walk(
        claims: Map<String, Any?>,
        segments: List<String>,
    ): Set<String> {
        var current: Any? = claims
        for (segment in segments) {
            current = (current as? Map<*, *>)?.get(segment) ?: return emptySet()
        }
        return when (current) {
            is String -> setOf(current)
            is List<*> -> current.filterIsInstance<String>().toSet()
            else -> emptySet()
        }
    }
}

/**
 * Extracts, per configured claim path, only the values [access] or a mapping
 * mentions, so the result stays bounded by the config and fits a cookie.
 */
internal fun referencedClaimValues(
    claims: Map<String, Any?>,
    access: OidcAccessRule,
    mappings: List<OidcMapping>,
): Map<String, Set<String>> {
    val configured = mutableMapOf<String, MutableSet<String>>()
    configured.getOrPut(access.claim) { mutableSetOf() } += access.anyOf
    mappings.forEach { configured.getOrPut(it.claim) { mutableSetOf() } += it.value }
    return configured.mapValues { (path, mentioned) -> OidcClaimPath.values(claims, path).intersect(mentioned) }
}

/**
 * Evaluates the gate first, then the mappings: no gate value is [OidcAuthority.NotAllowed],
 * no matching mapping is [OidcAuthority.NoMapping], otherwise [OidcAuthority.Granted] with
 * the union of the matched mappings' grants (ADR-0120).
 */
internal fun evaluateAuthority(
    claimValues: Map<String, Set<String>>,
    access: OidcAccessRule,
    mappings: List<OidcMapping>,
): OidcAuthority {
    if (claimValues[access.claim].orEmpty().intersect(access.anyOf).isEmpty()) {
        return OidcAuthority.NotAllowed
    }
    val matched = mappings.filter { it.value in claimValues[it.claim].orEmpty() }
    if (matched.isEmpty()) return OidcAuthority.NoMapping
    return OidcAuthority.Granted(
        admin = matched.any { it.role == "admin" },
        grants = matched.flatMap { it.grants }.distinct(),
    )
}
