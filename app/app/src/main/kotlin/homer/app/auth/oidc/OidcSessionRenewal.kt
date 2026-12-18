package homer.app.auth.oidc

import org.slf4j.LoggerFactory

internal sealed interface OidcRenewalOutcome {
    /** A re-sealed session [cookie], with the epoch second of its next check, [oidcSessionDeadline]. */
    data class Admitted(
        val cookie: String,
        val deadline: Long,
    ) : OidcRenewalOutcome

    data object Refused : OidcRenewalOutcome

    data object Busy : OidcRenewalOutcome
}

private val logger = LoggerFactory.getLogger("homer.app.auth.oidc.OidcSessionRenewal")

/**
 * Renews a due OIDC session: one refresh call per refresh token through [OidcRenewalSingleFlight], then
 * re-confirms authority and re-seals the cookie, or applies grace while the IdP is unreachable (ADR-0120).
 */
internal class OidcSessionRenewer(
    private val wiring: OidcRouteWiring,
    singleFlight: OidcRenewalSingleFlight<OidcRenewalOutcome>? = null,
    private val ended: OidcEndedSessions = OidcEndedSessions(nowMillis = { wiring.clock.millis() }),
) {
    private val singleFlight: OidcRenewalSingleFlight<OidcRenewalOutcome> =
        singleFlight
            ?: OidcRenewalSingleFlight(
                nowMillis = { wiring.clock.millis() },
                shouldCache = { it !is OidcRenewalOutcome.Busy },
            )

    /** Renews [payload]; a session a logout ended is refused, also when the logout overtook a shared call. */
    suspend fun renew(payload: OidcSessionPayload): OidcRenewalOutcome {
        val key = refreshTokenKey(payload.refreshToken)
        if (ended.isEnded(key)) return OidcRenewalOutcome.Refused
        val outcome =
            when (val result = singleFlight.run(key) { renewOnce(payload, key) }) {
                is RenewalFlightResult.Completed -> result.value
                RenewalFlightResult.Busy -> OidcRenewalOutcome.Busy
            }
        return if (outcome is OidcRenewalOutcome.Admitted && ended.isEnded(key)) OidcRenewalOutcome.Refused else outcome
    }

    /**
     * Ends the session of [refreshToken] at logout until [untilEpochSec], its cookie's `sessionExp`, and drops its
     * kept renewal result; false when a logout already ended it, so its token needs no second revocation.
     */
    fun end(
        refreshToken: String,
        untilEpochSec: Long,
    ): Boolean {
        val key = refreshTokenKey(refreshToken)
        val first = ended.end(key, untilEpochSec * 1_000)
        singleFlight.forget(key)
        return first
    }

    private suspend fun renewOnce(
        payload: OidcSessionPayload,
        key: String,
    ): OidcRenewalOutcome =
        try {
            val refreshed = wiring.client.refresh(payload.refreshToken, payload.sub)
            if (refreshed.sub != payload.sub) {
                denyAndRemove(payload.principal, "subject mismatch")
            } else {
                renewAuthority(payload, refreshed, key)
            }
        } catch (e: OidcFailure.Rejected) {
            refuseRejected(payload.principal, key, e)
        } catch (_: OidcFailure.Unavailable) {
            graceOrRefuse(payload)
        } catch (_: OidcFailure.Busy) {
            OidcRenewalOutcome.Busy
        }

    private suspend fun renewAuthority(
        payload: OidcSessionPayload,
        refreshed: OidcTokenResult,
        key: String,
    ): OidcRenewalOutcome {
        val settings = wiring.settings
        val claimValues = referencedClaimValues(refreshed.claims, settings.access, settings.mappings)
        return when (evaluateAuthority(claimValues, settings.access, settings.mappings)) {
            OidcAuthority.NotAllowed -> denyAndRemove(payload.principal, "access rule not satisfied")
            OidcAuthority.NoMapping -> denyAndRemove(payload.principal, "no mapping matched")
            is OidcAuthority.Granted -> confirmAndSeal(payload, refreshed, claimValues, key)
        }
    }

    private suspend fun confirmAndSeal(
        payload: OidcSessionPayload,
        refreshed: OidcTokenResult,
        claimValues: Map<String, Set<String>>,
        key: String,
    ): OidcRenewalOutcome {
        if (!wiring.directory.confirm(payload.principal, claimValues)) {
            logger.warn(
                "OIDC session renewal for principal {} refused: authority directory confirmation failed",
                payload.principal,
            )
            return OidcRenewalOutcome.Refused
        }
        val now = wiring.clock.instant().epochSecond
        val renewed =
            payload.copy(
                claimValues = claimValues,
                refreshToken = refreshed.refreshToken?.takeIf { it.isNotBlank() } ?: payload.refreshToken,
                renewAt = now + wiring.settings.refreshIntervalSec.toLong(),
                graceUntil = null,
            )
        if (ended.isEnded(key)) {
            if (renewed.refreshToken != payload.refreshToken) wiring.client.revoke(renewed.refreshToken)
            return refuseEnded(payload.principal)
        }
        return sealRenewal(renewed)
    }

    // Logout's own revocation can be what the IdP rejects: that refusal keeps the directory row (ADR-0120).
    private suspend fun refuseRejected(
        principal: String,
        key: String,
        rejection: OidcFailure.Rejected,
    ): OidcRenewalOutcome =
        if (ended.isEnded(key)) refuseEnded(principal) else denyAndRemove(principal, rejection.message ?: "refresh rejected")

    private fun refuseEnded(principal: String): OidcRenewalOutcome {
        logger.info("OIDC session renewal for principal {} refused: the session was logged out", principal)
        return OidcRenewalOutcome.Refused
    }

    private suspend fun denyAndRemove(
        principal: String,
        reason: String,
    ): OidcRenewalOutcome {
        logger.info("OIDC session renewal denied for principal {}: {}", principal, reason)
        wiring.directory.remove(principal)
        return OidcRenewalOutcome.Refused
    }

    private fun graceOrRefuse(payload: OidcSessionPayload): OidcRenewalOutcome {
        val graceUntil = payload.renewAt + wiring.settings.refreshGraceSec
        if (wiring.clock.instant().epochSecond >= graceUntil) {
            logger.info("OIDC session renewal denied for principal {}: grace window expired", payload.principal)
            return OidcRenewalOutcome.Refused
        }
        return sealRenewal(payload.copy(graceUntil = graceUntil))
    }

    private fun sealRenewal(payload: OidcSessionPayload): OidcRenewalOutcome {
        val sealed = sealSessionCookie(wiring, payload, action = "renewal")
        if (sealed == null) {
            logger.warn("OIDC session renewal for principal {} refused: session cookie too large", payload.principal)
            return OidcRenewalOutcome.Refused
        }
        return OidcRenewalOutcome.Admitted(sealed, oidcSessionDeadline(payload))
    }
}
