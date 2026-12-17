package homer.app.services

import homer.app.di.oidcAuthorityPruneCallback
import homer.app.fixtures.TestFixtures
import homer.app.services.persistence.OidcAuthorityRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ContinuationSweepServiceTest {
    private val continuationService = mockk<ContinuationService>(relaxed = true)
    private val hookService = mockk<HookService>(relaxed = true)
    private val resultTokenService = mockk<ResultTokenService>(relaxed = true)
    private val logger = TestFixtures.mockLogger()

    @Test
    fun `each tick expires, retries and prunes continuations, retries and prunes hooks, then reaps tokens`() =
        runTest {
            var pruned = 0
            ContinuationSweepService(
                continuationService,
                resultTokenService,
                hookService,
                oidcAuthorityPrune = {
                    pruned++
                    0
                },
                intervalSec = 1,
                logger = logger,
            ).start(backgroundScope)

            advanceTimeBy(1_001L)

            coVerifyOrder {
                continuationService.sweepExpired()
                continuationService.sweepRetries()
                continuationService.pruneSettled()
                hookService.sweepRetries()
                hookService.pruneSettled()
                resultTokenService.sweepExpired()
            }
            assertEquals(1, pruned)
        }

    @Test
    fun `a throwing OIDC prune does not stop the earlier sweeps and is logged`() =
        runTest {
            ContinuationSweepService(
                continuationService,
                resultTokenService,
                hookService,
                oidcAuthorityPrune = { throw IllegalStateException("boom") },
                intervalSec = 1,
                logger = logger,
            ).start(backgroundScope)

            advanceTimeBy(1_001L)

            coVerify(exactly = 1) {
                continuationService.sweepExpired()
                resultTokenService.sweepExpired()
            }
            verify { logger.warn("OIDC authority prune failed: {}", "boom") }
        }

    @Test
    fun `the sweep's prune deletes rows lapsed past the session max age`() =
        runTest {
            val repository = mockk<OidcAuthorityRepository>(relaxed = true)
            coEvery { repository.deleteConfirmedBefore(any()) } returns 2
            val prune = oidcAuthorityPruneCallback(30, repository, nowMs = { 5_000_000L })

            assertEquals(2, prune())
            coVerify(exactly = 1) { repository.deleteConfirmedBefore(5_000_000L - 30L * 60_000L) }
        }

    @Test
    fun `with OIDC absent the sweep's prune deletes nothing`() =
        runTest {
            val repository = mockk<OidcAuthorityRepository>(relaxed = true)
            val prune = oidcAuthorityPruneCallback(null, repository, nowMs = { 5_000_000L })

            assertEquals(0, prune())
            coVerify(exactly = 0) { repository.deleteConfirmedBefore(any()) }
        }
}
