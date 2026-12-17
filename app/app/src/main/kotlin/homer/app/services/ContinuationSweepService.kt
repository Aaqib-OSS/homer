package homer.app.services

import homer.app.infra.PeriodicSweep
import homer.app.infra.coRunCatching
import org.slf4j.Logger

/**
 * Each tick expires PENDING continuations past their TTL, re-fires the due retries of continuations and
 * hooks, prunes their settled rows, reaps expired result tokens and prunes lapsed OIDC authority rows.
 * See ADR-0023, ADR-0025, ADR-0107, ADR-0120.
 */
internal class ContinuationSweepService(
    private val continuationService: ContinuationService,
    private val resultTokenService: ResultTokenService,
    private val hookService: HookService,
    private val oidcAuthorityPrune: suspend () -> Int,
    intervalSec: Int,
    private val logger: Logger,
) : PeriodicSweep(intervalSec, logger, "Continuation sweep failed: {}") {
    override suspend fun sweep() {
        continuationService.sweepExpired()
        // After expiry, so a continuation past its TTL lapses instead of
        // burning one more fire attempt on the way out.
        continuationService.sweepRetries()
        continuationService.pruneSettled()
        hookService.sweepRetries()
        hookService.pruneSettled()
        resultTokenService.sweepExpired()
        coRunCatching { oidcAuthorityPrune() }
            .onFailure { logger.warn("OIDC authority prune failed: {}", it.message) }
    }
}
