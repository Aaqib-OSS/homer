package homer.app.auth.oidc

import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.openid.connect.sdk.Nonce
import homer.app.exceptions.ValidationException
import homer.app.infra.matchesTokenConstantTime
import homer.app.models.ErrorResponse
import homer.app.models.OidcSettings
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.time.Clock

private val logger = LoggerFactory.getLogger("homer.app.auth.oidc.OidcLoginRoutes")

private const val OIDC_AUTH_PATH = "/api/v1/auth/oidc"
private const val STATE_TTL_SEC = 600L
private const val MAX_RETURN_TO_CHARS = 2048
private const val MAX_PRINCIPAL_CHARS = 256

/** The OIDC flow's collaborators; the client is started once on the application scope (`Application.configureServer`). */
internal class OidcRouteWiring(
    val settings: OidcSettings,
    val codec: OidcCookieCodec,
    val client: OidcProviderClient,
    val directory: OidcAuthorityDirectory,
    val clock: Clock,
) {
    internal val renewer: OidcSessionRenewer by lazy { OidcSessionRenewer(this) }
}

internal fun oidcStateCookieName(settings: OidcSettings): String = "${settings.cookieName}_state"

/**
 * `GET /api/v1/auth/oidc/login`: validate `returnTo`, mint state/nonce/PKCE, seal the state cookie, redirect to the IdP.
 * [allowedOrigins] is the configured `corsAllowedOrigins` already reduced to [normalizedReturnOrigins]'s form.
 */
internal suspend fun handleOidcLogin(
    call: ApplicationCall,
    wiring: OidcRouteWiring,
    allowedOrigins: List<String>,
) {
    val returnTo = requireReturnTo(call.request.queryParameters["returnTo"], allowedOrigins)
    val state = State().value
    val nonce = Nonce().value
    val verifier = CodeVerifier().value
    val authorizationUri = buildAuthorizationUri(call, wiring, state, nonce, verifier) ?: return
    val payload =
        OidcStatePayload(
            state = state,
            nonce = nonce,
            codeVerifier = verifier,
            returnTo = returnTo,
            exp = wiring.clock.instant().epochSecond + STATE_TTL_SEC,
        )
    writeStateCookie(call, wiring, wiring.codec.seal(payload, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
    call.respondRedirect(authorizationUri)
}

/**
 * `GET /api/v1/auth/oidc/callback`: validate state, exchange the code, map authority and issue the session cookie.
 * [allowedOrigins] is the configured `corsAllowedOrigins` already reduced to [normalizedReturnOrigins]'s form.
 */
internal suspend fun handleOidcCallback(
    call: ApplicationCall,
    wiring: OidcRouteWiring,
    allowedOrigins: List<String>,
) {
    clearStateCookie(call, wiring.settings)
    val state = readStatePayload(call, wiring)
    val returnTo = requireReturnTo(state.returnTo, allowedOrigins)
    if (call.request.queryParameters["error"] != null) {
        redirectLoginFailed(call, returnTo)
        return
    }
    val result = exchangeCode(call.request.queryParameters["code"], state, wiring)
    if (result == null) {
        redirectLoginFailed(call, returnTo)
        return
    }
    completeLogin(call, wiring, result, returnTo)
}

private suspend fun buildAuthorizationUri(
    call: ApplicationCall,
    wiring: OidcRouteWiring,
    state: String,
    nonce: String,
    verifier: String,
): String? =
    try {
        wiring.client.authorizationUri(state, nonce, verifier).toString()
    } catch (_: OidcFailure) {
        call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse(msg = "OIDC provider is not ready"))
        null
    }

private fun readStatePayload(
    call: ApplicationCall,
    wiring: OidcRouteWiring,
): OidcStatePayload {
    val raw = call.request.cookies[oidcStateCookieName(wiring.settings)]
    if (raw == null) {
        throw ValidationException("Invalid OIDC state")
    }
    val payload = wiring.codec.open(raw, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
    if (payload == null) {
        throw ValidationException("Invalid OIDC state")
    }
    if (wiring.clock.instant().epochSecond >= payload.exp) {
        throw ValidationException("Expired OIDC state")
    }
    val presented = call.request.queryParameters["state"]
    if (presented == null || !matchesTokenConstantTime(payload.state, presented)) {
        throw ValidationException("OIDC state mismatch")
    }
    return payload
}

private suspend fun exchangeCode(
    code: String?,
    state: OidcStatePayload,
    wiring: OidcRouteWiring,
): OidcTokenResult? {
    if (code.isNullOrBlank()) return null
    return try {
        wiring.client.exchangeCode(code, state.codeVerifier, state.nonce)
    } catch (e: OidcFailure) {
        // The reason is one of the client's fixed strings, never a code or token (ADR-0047 rule 7).
        logger.warn("OIDC code exchange failed: {}", e.message)
        null
    }
}

private suspend fun completeLogin(
    call: ApplicationCall,
    wiring: OidcRouteWiring,
    result: OidcTokenResult,
    returnTo: String,
) {
    val settings = wiring.settings
    val refreshToken = result.refreshToken?.takeIf { it.isNotBlank() }
    if (refreshToken == null) {
        logger.warn("IdP issued no refresh token; add offline_access to scopes or the provider's authParams")
        redirectLoginFailed(call, returnTo)
        return
    }
    val principal = principalFrom(result, settings)
    if (principal == null) {
        logger.warn("OIDC principal claim '{}' is missing or invalid; refusing login", settings.principalClaim)
        redirectLoginFailed(call, returnTo)
        return
    }
    val claimValues = referencedClaimValues(result.claims, settings.access, settings.mappings)
    val authority = evaluateAuthority(claimValues, settings.access, settings.mappings)
    if (authority !is OidcAuthority.Granted) {
        logAccessDenied(principal, authority)
        redirectAccessDenied(call, returnTo)
        return
    }
    val now = wiring.clock.instant().epochSecond
    val payload =
        OidcSessionPayload(
            principal = principal,
            sub = result.sub,
            claimValues = claimValues,
            refreshToken = refreshToken,
            renewAt = now + settings.refreshIntervalSec.toLong(),
            sessionExp = now + settings.sessionMaxAgeMin.toLong() * 60L,
        )
    val sealed = sealSessionCookie(wiring, payload)
    if (sealed == null || !wiring.directory.confirm(principal, claimValues)) {
        if (sealed != null) {
            logger.warn("OIDC authority directory is at capacity ({} principals); refusing login", MAX_OIDC_PRINCIPALS)
        }
        redirectLoginFailed(call, returnTo)
        return
    }
    writeSessionCookie(call, settings, sealed)
    call.respondRedirect(resultRedirect(returnTo, "login", "ok"))
}

private fun principalFrom(
    result: OidcTokenResult,
    settings: OidcSettings,
): String? {
    val principal = OidcClaimPath.values(result.claims, settings.principalClaim).singleOrNull() ?: return null
    val valid =
        principal.isNotBlank() &&
            principal.length <= MAX_PRINCIPAL_CHARS &&
            ':' !in principal &&
            principal.none { it.isISOControl() } &&
            principal == principal.trim()
    return principal.takeIf { valid }
}

internal fun sealSessionCookie(
    wiring: OidcRouteWiring,
    payload: OidcSessionPayload,
    action: String = "login",
): String? =
    try {
        wiring.codec.seal(payload, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
    } catch (e: OidcCookieTooLargeException) {
        logger.warn("OIDC session cookie is too large ({} bytes); refusing {}", e.size, action)
        null
    }

private fun logAccessDenied(
    principal: String,
    authority: OidcAuthority,
) {
    val failed =
        when (authority) {
            OidcAuthority.NotAllowed -> "access rule not satisfied"
            OidcAuthority.NoMapping -> "no mapping matched"
            is OidcAuthority.Granted -> return
        }
    logger.info("OIDC login denied for principal {}: {}", principal, failed)
}

private suspend fun redirectLoginFailed(
    call: ApplicationCall,
    returnTo: String,
) {
    call.respondRedirect(resultRedirect(returnTo, "error", "login_failed"))
}

private suspend fun redirectAccessDenied(
    call: ApplicationCall,
    returnTo: String,
) {
    call.respondRedirect(resultRedirect(returnTo, "error", "access_denied"))
}

internal fun resultRedirect(
    returnTo: String,
    name: String,
    value: String,
): String {
    val hash = returnTo.indexOf('#')
    val base = if (hash >= 0) returnTo.substring(0, hash) else returnTo
    val fragment = if (hash >= 0) returnTo.substring(hash) else ""
    val separator = if ('?' in base) "&" else "?"
    return base + separator + name + "=" + URLEncoder.encode(value, Charsets.UTF_8) + fragment
}

private fun requireReturnTo(
    raw: String?,
    allowedOrigins: List<String>,
): String {
    val candidate =
        raw?.takeIf { it.isNotBlank() && it.length <= MAX_RETURN_TO_CHARS }
            ?: throw ValidationException("Invalid returnTo")
    val uri = parseUri(candidate) ?: throw ValidationException("Invalid returnTo")
    val origin = originOf(uri) ?: throw ValidationException("Invalid returnTo")
    if (uri.rawUserInfo != null || origin !in allowedOrigins) throw ValidationException("Invalid returnTo")
    return candidate
}

/**
 * The configured `corsAllowedOrigins`, boot-validated by `isCorsOrigin`, reduced to [originOf]'s matching form
 * (the boot check keeps an explicit default port, this elides it) — one parser on both sides of the comparison.
 */
internal fun normalizedReturnOrigins(origins: List<String>): List<String> = origins.mapNotNull(::normalizeOrigin)

private fun originOf(uri: URI): String? {
    if (!uri.isAbsolute || uri.host.isNullOrBlank()) return null
    val scheme = uri.scheme.lowercase()
    val defaultPort =
        when (scheme) {
            "http" -> 80
            "https" -> 443
            else -> return null
        }
    val host = uri.host.lowercase()
    return if (uri.port == -1 || uri.port == defaultPort) "$scheme://$host" else "$scheme://$host:${uri.port}"
}

private fun normalizeOrigin(origin: String): String? =
    parseUri(origin)?.let { uri ->
        if (uri.rawUserInfo != null) null else originOf(uri)
    }

private fun parseUri(value: String): URI? =
    try {
        URI(value)
    } catch (_: URISyntaxException) {
        null
    }

private fun writeStateCookie(
    call: ApplicationCall,
    wiring: OidcRouteWiring,
    token: String,
) {
    val settings = wiring.settings
    call.response.cookies.append(
        name = oidcStateCookieName(settings),
        value = token,
        encoding = CookieEncoding.RAW,
        maxAge = STATE_TTL_SEC,
        path = OIDC_AUTH_PATH,
        secure = settings.cookieSecure,
        httpOnly = true,
        extensions = mapOf("SameSite" to "Lax"),
    )
}

private fun clearStateCookie(
    call: ApplicationCall,
    settings: OidcSettings,
) {
    call.response.cookies.append(
        name = oidcStateCookieName(settings),
        value = "",
        encoding = CookieEncoding.RAW,
        maxAge = 0,
        path = OIDC_AUTH_PATH,
        secure = settings.cookieSecure,
        httpOnly = true,
        extensions = mapOf("SameSite" to "Lax"),
    )
}

/**
 * Ends the OIDC session on logout: whenever the cookie opens, past `renewAt` or `sessionExp` included, marks it ended
 * and revokes its refresh token without renewing, once per token while remembered; then clears the cookie (ADR-0120).
 */
internal suspend fun endOidcSession(
    call: ApplicationCall,
    wiring: OidcRouteWiring,
) {
    val payload =
        call.request.cookies[wiring.settings.cookieName]?.let {
            wiring.codec.open(it, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        }
    if (payload != null && wiring.renewer.end(payload.refreshToken, untilEpochSec = payload.sessionExp)) {
        wiring.client.revoke(payload.refreshToken)
    }
    clearSessionCookie(call, wiring.settings)
}

internal fun writeSessionCookie(
    call: ApplicationCall,
    settings: OidcSettings,
    token: String,
) {
    call.response.cookies.append(
        name = settings.cookieName,
        value = token,
        encoding = CookieEncoding.RAW,
        maxAge = settings.sessionMaxAgeMin.toLong() * 60L,
        path = "/",
        secure = settings.cookieSecure,
        httpOnly = true,
        extensions = mapOf("SameSite" to settings.cookieSameSite.cookieValue),
    )
}

internal fun clearSessionCookie(
    call: ApplicationCall,
    settings: OidcSettings,
) {
    call.response.cookies.append(
        name = settings.cookieName,
        value = "",
        encoding = CookieEncoding.RAW,
        maxAge = 0,
        path = "/",
        secure = settings.cookieSecure,
        httpOnly = true,
        extensions = mapOf("SameSite" to settings.cookieSameSite.cookieValue),
    )
}
