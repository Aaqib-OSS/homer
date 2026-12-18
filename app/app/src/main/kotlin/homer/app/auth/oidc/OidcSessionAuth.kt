package homer.app.auth.oidc

import homer.app.auth.OIDC_PRINCIPAL_PREFIX
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.AuthenticationConfig
import io.ktor.server.auth.AuthenticationContext
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal const val OIDC_PROVIDER_NAME = "auth-oidc"

/** Time from an OIDC call's admission to its session's next check; a live stream ends then (ADR-0120). */
internal val OIDC_SESSION_TIME_LEFT: AttributeKey<Duration> = AttributeKey("OidcSessionTimeLeft")

internal sealed interface OidcSessionCheck {
    val payload: OidcSessionPayload?

    data class Valid(
        override val payload: OidcSessionPayload,
    ) : OidcSessionCheck

    data class DueForRenewal(
        override val payload: OidcSessionPayload,
    ) : OidcSessionCheck

    data class Invalid(
        override val payload: OidcSessionPayload? = null,
        val clearCookie: Boolean = false,
    ) : OidcSessionCheck
}

internal sealed interface OidcSessionResolution {
    /** [deadline] is the epoch second of the admitted session's next check, [oidcSessionDeadline]. */
    data class Admitted(
        val principal: String,
        val newCookie: String?,
        val deadline: Long,
    ) : OidcSessionResolution

    data class Refused(
        val clearCookie: Boolean,
    ) : OidcSessionResolution

    data object Busy : OidcSessionResolution
}

/** The verdict on an OIDC session cookie: valid, due for renewal, or invalid, past `sessionExp` or grace. */
internal fun openOidcSession(
    cookieValue: String?,
    codec: OidcCookieCodec,
    clock: Clock,
    refreshGraceSec: Int,
): OidcSessionCheck {
    if (cookieValue.isNullOrEmpty()) return OidcSessionCheck.Invalid()
    val payload = codec.open(cookieValue, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
    if (payload == null) return OidcSessionCheck.Invalid()
    return classifyOidcSession(payload, clock.instant().epochSecond, refreshGraceSec)
}

private fun classifyOidcSession(
    payload: OidcSessionPayload,
    now: Long,
    refreshGraceSec: Int,
): OidcSessionCheck {
    if (now >= payload.sessionExp) return OidcSessionCheck.Invalid(payload)
    val graceUntil = payload.graceUntil
    if (graceUntil != null && graceUntil > payload.renewAt + refreshGraceSec) {
        return OidcSessionCheck.Invalid(payload)
    }
    if (now < payload.renewAt) return OidcSessionCheck.Valid(payload)
    if (graceUntil != null && now >= graceUntil) return OidcSessionCheck.Invalid(payload, clearCookie = true)
    return OidcSessionCheck.DueForRenewal(payload)
}

/** The epoch second of the session's next check: `graceUntil` in grace, else `renewAt`, capped at `sessionExp`. */
internal fun oidcSessionDeadline(payload: OidcSessionPayload): Long = minOf(payload.graceUntil ?: payload.renewAt, payload.sessionExp)

internal suspend fun resolveOidcSession(
    wiring: OidcRouteWiring,
    cookieValue: String?,
): OidcSessionResolution {
    val check =
        openOidcSession(
            cookieValue = cookieValue,
            codec = wiring.codec,
            clock = wiring.clock,
            refreshGraceSec = wiring.settings.refreshGraceSec,
        )
    return when (check) {
        is OidcSessionCheck.Valid -> OidcSessionResolution.Admitted(check.payload.principal, null, oidcSessionDeadline(check.payload))
        is OidcSessionCheck.DueForRenewal -> renewOidcSession(wiring, check.payload)
        is OidcSessionCheck.Invalid -> OidcSessionResolution.Refused(clearCookie = check.clearCookie)
    }
}

private suspend fun renewOidcSession(
    wiring: OidcRouteWiring,
    payload: OidcSessionPayload,
): OidcSessionResolution =
    when (val outcome = wiring.renewer.renew(payload)) {
        is OidcRenewalOutcome.Admitted -> OidcSessionResolution.Admitted(payload.principal, outcome.cookie, outcome.deadline)
        OidcRenewalOutcome.Refused -> OidcSessionResolution.Refused(clearCookie = true)
        OidcRenewalOutcome.Busy -> OidcSessionResolution.Busy
    }

/**
 * Registers the `auth-oidc` provider: a valid encrypted session cookie authenticates as `oidc:<principal>`,
 * a due session renews through the shared renewer and re-sets the cookie, a refusal challenges 401 and
 * `OidcFailure.Busy` answers 503 (ADR-0120).
 */
internal fun AuthenticationConfig.oidcSessionProvider(wiring: OidcRouteWiring) {
    provider(OIDC_PROVIDER_NAME) {
        authenticate { context ->
            val call = context.call
            val raw = call.request.cookies[wiring.settings.cookieName]
            when (val resolution = resolveOidcSession(wiring, raw)) {
                is OidcSessionResolution.Admitted -> admit(context, call, wiring, resolution)
                is OidcSessionResolution.Refused -> refuse(context, call, wiring, raw == null, resolution.clearCookie)
                OidcSessionResolution.Busy -> throw OidcFailure.Busy()
            }
        }
    }
}

private fun admit(
    context: AuthenticationContext,
    call: ApplicationCall,
    wiring: OidcRouteWiring,
    resolution: OidcSessionResolution.Admitted,
) {
    resolution.newCookie?.let { writeSessionCookie(call, wiring.settings, it) }
    call.attributes.put(OIDC_SESSION_TIME_LEFT, (resolution.deadline * 1_000 - wiring.clock.millis()).milliseconds)
    context.principal(UserIdPrincipal("$OIDC_PRINCIPAL_PREFIX${resolution.principal}"))
}

private fun refuse(
    context: AuthenticationContext,
    call: ApplicationCall,
    wiring: OidcRouteWiring,
    missing: Boolean,
    clearCookie: Boolean,
) {
    if (clearCookie) clearSessionCookie(call, wiring.settings)
    val cause =
        if (missing) {
            AuthenticationFailedCause.NoCredentials
        } else {
            AuthenticationFailedCause.InvalidCredentials
        }
    context.challenge("OidcAuth", cause) { challenge, c ->
        c.respond(HttpStatusCode.Unauthorized)
        challenge.complete()
    }
}
