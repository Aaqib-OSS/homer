package homer.app.auth.oidc

import homer.app.auth.OIDC_PRINCIPAL_PREFIX
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.AuthenticationConfig
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.response.respond
import java.time.Clock

internal const val OIDC_PROVIDER_NAME = "auth-oidc"

/** The one verdict on an OIDC session cookie: valid before both `renewAt` and `sessionExp`, else null. */
internal fun openOidcSession(
    cookieValue: String?,
    codec: OidcCookieCodec,
    clock: Clock,
): OidcSessionPayload? {
    if (cookieValue.isNullOrEmpty()) {
        return null
    }
    val payload = codec.open(cookieValue, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
    if (payload == null) {
        return null
    }
    val now = clock.instant().epochSecond
    return if (now < payload.sessionExp && now < payload.renewAt) payload else null
}

/**
 * Registers the `auth-oidc` provider: a valid encrypted session cookie authenticates as `oidc:<principal>`
 * and seeds the directory when the principal has no entry; anything else challenges 401 (ADR-0120).
 */
internal fun AuthenticationConfig.oidcSessionProvider(
    settings: OidcSettings,
    codec: OidcCookieCodec,
    directory: OidcAuthorityDirectory,
    clock: Clock,
) {
    provider(OIDC_PROVIDER_NAME) {
        authenticate { context ->
            val call = context.call
            val raw = call.request.cookies[settings.cookieName]
            val payload = openOidcSession(raw, codec, clock)
            if (payload == null) {
                val cause =
                    if (raw == null) {
                        AuthenticationFailedCause.NoCredentials
                    } else {
                        AuthenticationFailedCause.InvalidCredentials
                    }
                context.challenge("OidcAuth", cause) { challenge, c ->
                    c.respond(HttpStatusCode.Unauthorized)
                    challenge.complete()
                }
                return@authenticate
            }
            directory.seedIfAbsent(payload.principal, payload.claimValues)
            context.principal(UserIdPrincipal("$OIDC_PRINCIPAL_PREFIX${payload.principal}"))
        }
    }
}
