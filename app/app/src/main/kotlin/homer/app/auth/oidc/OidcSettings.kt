package homer.app.auth.oidc

import homer.app.models.SameSiteMode
import homer.app.models.redactSecret
import java.net.URI
import java.net.URISyntaxException

/**
 * OIDC login flow settings, built by tests in this step and from the `!<oidc>` config later (ADR-0120).
 * Every validation rule lives here so the config step reuses the same checks.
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

    /** Client settings; cleartext HTTP is allowed only for a loopback issuer (CWE-319). */
    internal fun toClientSettings(): OidcClientSettings =
        OidcClientSettings(
            issuer = issuer,
            clientId = clientId,
            clientSecret = clientSecret,
            redirectUri = redirectUri,
            scopes = scopes,
            authParams = authParams,
            claimsFrom = claimsFrom,
            allowInsecureHttp = isLoopbackHttpIssuer(issuer),
        )

    private companion object {
        val RESERVED_AUTH_PARAMS =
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

        fun parseUri(value: String): URI? =
            try {
                URI(value)
            } catch (_: URISyntaxException) {
                null
            }

        fun isAllowedIssuer(value: String): Boolean = isHttpsWithHost(value) || isLoopbackHttpIssuer(value)

        fun isHttpsWithHost(value: String): Boolean {
            val uri = parseUri(value) ?: return false
            return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
        }

        fun isLoopbackHttpIssuer(value: String): Boolean {
            val uri = parseUri(value) ?: return false
            return uri.scheme.equals("http", ignoreCase = true) && uri.host?.lowercase() in LOOPBACK_HOSTS
        }

        fun isAbsoluteHttpUrl(value: String): Boolean {
            val uri = parseUri(value) ?: return false
            return uri.isAbsolute && !uri.host.isNullOrBlank() &&
                (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))
        }

        val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")
    }
}
