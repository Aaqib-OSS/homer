package homer.app.infra

import homer.app.fixtures.TestFixtures
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.slf4j.Logger
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PeriodicSweepTest {
    private class CountingSweep(
        logger: Logger,
        private val failure: Throwable? = null,
        private val tickDurationMs: Long = 0,
    ) : PeriodicSweep(intervalSec = 2, logger = logger, failureMessage = "Test sweep failed: {}") {
        var ticks = 0

        override suspend fun sweep() {
            ticks++
            delay(tickDurationMs)
            failure?.let { throw it }
        }
    }

    /** A scope the test's scheduler drives, with the `SupervisorJob` the application scope carries (ADR-0102). */
    private fun TestScope.supervisedScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })

    @Test
    fun `sweeps once per interval from start and never again after stop`() =
        runTest {
            val sweep = CountingSweep(TestFixtures.mockLogger())
            sweep.start(backgroundScope)

            advanceTimeBy(1_999L)
            assertEquals(0, sweep.ticks)
            advanceTimeBy(2_002L)
            assertEquals(2, sweep.ticks)

            sweep.stop()
            advanceTimeBy(10_000L)
            assertEquals(2, sweep.ticks)
        }

    @Test
    fun `a failing tick is logged with the failure message and the loop carries on`() =
        runTest {
            val logger = TestFixtures.mockLogger()
            val boom = IllegalStateException("boom")
            val sweep = CountingSweep(logger, failure = boom)
            sweep.start(backgroundScope)

            advanceTimeBy(4_001L)

            assertEquals(2, sweep.ticks)
            verify(exactly = 2) { logger.error("Test sweep failed: {}", "boom", boom) }
        }

    @Test
    fun `a stop mid-tick ends the loop without logging the cancellation as a failed tick`() =
        runTest {
            val logger = TestFixtures.mockLogger()
            val sweep = CountingSweep(logger, tickDurationMs = 1_000L)
            sweep.start(backgroundScope)

            advanceTimeBy(2_500L)
            sweep.stop()
            advanceTimeBy(10_000L)

            assertEquals(1, sweep.ticks)
            verify(exactly = 0) { logger.error(any<String>(), any<Any>(), any<Any>()) }
        }

    @Test
    fun `a tick's own cancellation is logged as a failed tick and the loop carries on`() =
        runTest {
            val logger = TestFixtures.mockLogger()
            val sweep = CountingSweep(logger, failure = CancellationException("tick timed out"))
            sweep.start(backgroundScope)

            advanceTimeBy(4_001L)

            assertEquals(2, sweep.ticks)
        }

    @Test
    fun `stop before start is a no-op`() {
        CountingSweep(TestFixtures.mockLogger()).stop()
    }

    @Test
    fun `start returns the launched job as a child of the scope`() =
        runTest {
            val scope = supervisedScope()
            try {
                val scopeJob = scope.coroutineContext.job
                val job = CountingSweep(TestFixtures.mockLogger()).start(scope)

                assertSame(scopeJob, job.parent, "the sweep job's parent is not the scope's job")
                assertTrue(scopeJob.children.contains(job), "the sweep job is not a child of the scope")
            } finally {
                scope.coroutineContext.job.cancel()
            }
        }

    @Test
    fun `a tick that fails with an Error ends its own loop and leaves the sibling sweeping`() =
        runTest {
            val scope = supervisedScope()
            try {
                // An Error is not an Exception, so the loop's catch does not take it: the tick is terminal.
                val failing = CountingSweep(TestFixtures.mockLogger(), failure = Error("boom"))
                val sibling = CountingSweep(TestFixtures.mockLogger())

                val failingJob = failing.start(scope)
                sibling.start(scope)
                advanceTimeBy(4_001L)

                assertTrue(failingJob.isCancelled, "an Error thrown by a tick must end that loop")
                assertEquals(2, sibling.ticks, "the sibling loop keeps ticking")
                assertTrue(scope.coroutineContext.job.isActive, "the supervisor scope survives a failed child")
            } finally {
                scope.coroutineContext.job.cancel()
            }
        }
}
