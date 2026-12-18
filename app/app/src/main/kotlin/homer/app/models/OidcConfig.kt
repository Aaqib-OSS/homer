package homer.app.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URISyntaxException

/**
 * The access gate: the caller must carry at least one of [anyOf] in [claim].
 * A cap on the number of rules, if wanted, belongs to the config-loading step.
 */
@Serializable
data class OidcAccessRule(
    val claim: String,
    val anyOf: List<String>,
) {
    init {
        requireClaimPath(claim, "OidcAccessRule")
        require(anyOf.isNotEmpty()) { "OidcAccessRule.anyOf must not be empty." }
        require(anyOf.all { it.isNotBlank() }) { "OidcAccessRule.anyOf must not contain a blank value." }
    }
}

/**
 * One claim value mapped to Homer authority: [role] `admin` and/or [grants].
 * A cap on the number of mappings, if wanted, belongs to the config-loading step.
 */
@Serializable
data class OidcMapping(
    val claim: String,
    val value: String,
    val role: String? = null,
    val grants: List<Grant> = emptyList(),
) {
    init {
        requireClaimPath(claim, "OidcMapping")
        require(value.isNotBlank()) { "OidcMapping.value must not be blank." }
        requireValidPrincipalRole(role, "OidcMapping")
        require(role == "admin" || grants.isNotEmpty()) {
            "OidcMapping must set role 'admin' or at least one grant."
        }
    }
}

@Serializable
enum class OidcClaimsSource {
    @SerialName("idToken")
    ID_TOKEN,

    @SerialName("accessToken")
    ACCESS_TOKEN,
}

/**
 * OIDC login flow settings, built from the `!<oidc>` config (ADR-0120).
 * Every validation rule lives here so the config model reuses the same checks.
 */
internal data class OidcSettings(
    val issuer: String,
    val clientId: String,
    val clientSecret: String,
    val redirectUri: String,
    val access: OidcAccessRule,
    val mappings: List<OidcMapping>,
    val sessionSecret: String,
    val sessionSecretPrevious: String? = null,
    val displayName: String = "Sign in with SSO",
    val scopes: List<String> = listOf("openid", "profile", "email"),
    val authParams: Map<String, String> = emptyMap(),
    val principalClaim: String = "sub",
    val claimsFrom: OidcClaimsSource = OidcClaimsSource.ID_TOKEN,
    val cookieName: String = "homer_oidc_session",
    val cookieSecure: Boolean = true,
    val cookieSameSite: SameSiteMode = SameSiteMode.LAX,
    val refreshIntervalSec: Int = 600,
    val refreshGraceSec: Int = 600,
    val sessionMaxAgeMin: Int = 720,
) {
    init {
        require(isAllowedIssuer(issuer)) { "OidcSettings.issuer must be https:// or loopback http://." }
        require(clientId.isNotBlank()) { "OidcSettings.clientId must not be blank." }
        require(clientSecret.isNotBlank()) { "OidcSettings.clientSecret must not be blank." }
        require(sessionSecret.isNotBlank()) { "OidcSettings.sessionSecret must not be blank." }
        require(displayName.isNotBlank()) { "OidcSettings.displayName must not be blank." }
        require(cookieName.isNotBlank()) { "OidcSettings.cookieName must not be blank." }
        require(principalClaim.isNotBlank()) { "OidcSettings.principalClaim must not be blank." }
        require(isAbsoluteHttpUrl(redirectUri)) { "OidcSettings.redirectUri must be an absolute http(s) URL." }
        require(mappings.isNotEmpty()) { "OidcSettings.mappings must not be empty." }
        require("openid" in scopes) { "OidcSettings.scopes must contain openid." }
        require(authParams.keys.none { it.lowercase() in RESERVED_AUTH_PARAMS }) {
            "OidcSettings.authParams must not override a reserved authorization parameter."
        }
        require(refreshIntervalSec >= 60) { "OidcSettings.refreshIntervalSec must be at least 60." }
        require(refreshGraceSec >= 0) { "OidcSettings.refreshGraceSec must not be negative." }
        require(sessionMaxAgeMin > 0) { "OidcSettings.sessionMaxAgeMin must be positive." }
        require(cookieSameSite != SameSiteMode.NONE || cookieSecure) {
            "OidcSettings.cookieSameSite=NONE requires cookieSecure=true (ADR-0028)."
        }
    }

    override fun toString(): String =
        "OidcSettings(issuer=$issuer, clientId=$clientId, clientSecret=${redactSecret(clientSecret)}, " +
            "redirectUri=$redirectUri, access=$access, mappings=$mappings, " +
            "sessionSecret=${redactSecret(sessionSecret)}, " +
            "sessionSecretPrevious=${redactSecret(sessionSecretPrevious)}, displayName=$displayName, " +
            "scopes=$scopes, authParams=$authParams, principalClaim=$principalClaim, claimsFrom=$claimsFrom, " +
            "cookieName=$cookieName, cookieSecure=$cookieSecure, cookieSameSite=$cookieSameSite, " +
            "refreshIntervalSec=$refreshIntervalSec, refreshGraceSec=$refreshGraceSec, " +
            "sessionMaxAgeMin=$sessionMaxAgeMin)"
}

/** The single configured OIDC scheme as runtime settings, or null when none is configured. */
internal fun AppConfig.oidcSettings(): OidcSettings? =
    flattenAuthSchemes(server.apiAuth).filterIsInstance<AuthConfig.Oidc>().singleOrNull()?.toSettings()

private val RESERVED_AUTH_PARAMS =
    setOf(
        "response_type",
        "client_id",
        "redirect_uri",
        "scope",
        "state",
        "nonce",
        "code_challenge",
        "code_challenge_method",
    )

private fun parseUri(value: String): URI? =
    try {
        URI(value)
    } catch (_: URISyntaxException) {
        null
    }

private fun isAllowedIssuer(value: String): Boolean = isHttpsWithHost(value) || isLoopbackHttpIssuer(value)

private fun isHttpsWithHost(value: String): Boolean {
    val uri = parseUri(value) ?: return false
    return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
}

/** Cleartext HTTP is allowed only for a loopback issuer (CWE-319). */
internal fun isLoopbackHttpIssuer(value: String): Boolean {
    val uri = parseUri(value) ?: return false
    return uri.scheme.equals("http", ignoreCase = true) && uri.host?.lowercase() in LOOPBACK_HOSTS
}

private fun isAbsoluteHttpUrl(value: String): Boolean {
    val uri = parseUri(value) ?: return false
    return uri.isAbsolute && !uri.host.isNullOrBlank() &&
        (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))
}

private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")

private fun requireClaimPath(
    path: String,
    who: String,
) {
    require(path.isNotBlank()) { "$who.claim must not be blank." }
    require(path.split('.').all { it.isNotBlank() }) { "$who.claim must not have a blank path segment." }
}
