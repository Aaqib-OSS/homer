package homer.app

import homer.app.fixtures.TestFixtures
import homer.app.infra.PeriodicSweep
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.LangfuseConfig
import homer.app.models.OpenTelemetryExport
import homer.app.models.Server
import homer.app.runners.ActiveSessionsRegistry
import homer.app.runners.RunnerRegistry
import homer.app.services.ContinuationSweepService
import homer.app.services.CronSchedulerService
import homer.app.services.DispatchSweepService
import homer.app.services.MaintenanceModeService
import homer.app.services.WorkspacePurgeService
import homer.app.services.persistence.DatabaseService
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.koin.core.qualifier.named
import org.koin.ktor.ext.get
import org.slf4j.Logger
import java.io.File
import kotlin.system.measureTimeMillis
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The shutdown drain's wiring (`subscribeShutdownDrain`): `ApplicationStopping` must stop the background services,
 * drain the in-flight jobs and close the database last (ADR-0020, ADR-0066, ADR-0092). Drain timing lives in
 * `ShutdownDrainTest`; the unmocked maintenance case stays so a mock leak cannot mask the other verifications.
 */
@ExtendWith(ResetDrainingExtension::class)
class ShutdownWiringTest {
    @TempDir
    lateinit var agentsDir: File

    @TempDir
    lateinit var workspaceDir: File

    @AfterEach
    fun cleanup() {
        unmockkAll()
    }

    private fun config() =
        AppConfig(
            server = Server(apiAuth = AuthConfig.Unsecured),
            agentsSearchPath = agentsDir.absolutePath,
            workspaceRootPath = workspaceDir.absolutePath,
            databasePath = File(workspaceDir, "homer.db").absolutePath,
            langfuse =
                LangfuseConfig(
                    serverUrl = "http://localhost:9",
                    publicKey = "pk-test",
                    secretKey = "sk-test",
                ),
            openTelemetryExport = OpenTelemetryExport.LOG,
        )

    /**
     * Intercepts the constructors of every service the drain stops. MockK records calls only on a constructor mock
     * that exists when the object is built, so each is touched before boot; `callOriginal()` keeps `stop()` real,
     * as a stubbed one would leave its loop running and burn the drain window.
     */
    private fun interceptServiceConstructors() {
        mockkConstructor(RunnerRegistry::class)
        every { anyConstructed<RunnerRegistry>().stop() } answers { callOriginal() }
        mockkConstructor(CronSchedulerService::class)
        every { anyConstructed<CronSchedulerService>().stop() } answers { callOriginal() }
        mockkConstructor(MaintenanceModeService::class)
        every { anyConstructed<MaintenanceModeService>().isEnabled() } returns false
        mockkConstructor(WorkspacePurgeService::class)
        every { anyConstructed<WorkspacePurgeService>().stop() } answers { callOriginal() }
        mockkConstructor(DispatchSweepService::class)
        every { anyConstructed<DispatchSweepService>().stop() } answers { callOriginal() }
        mockkConstructor(ContinuationSweepService::class)
        every { anyConstructed<ContinuationSweepService>().stop() } answers { callOriginal() }
        mockkConstructor(ActiveSessionsRegistry::class)
        every { anyConstructed<ActiveSessionsRegistry>().closeAll() } answers { callOriginal() }
        mockkConstructor(DatabaseService::class)
        every { anyConstructed<DatabaseService>().stopMaintenance() } answers { callOriginal() }
        every { anyConstructed<DatabaseService>().close() } answers { callOriginal() }
    }

    @Test
    fun `the shutdown drain stops the maintenance mode service`() {
        mockkConstructor(MaintenanceModeService::class)
        every { anyConstructed<MaintenanceModeService>().isEnabled() } returns false

        testApplication {
            application { configureServer(config()) }
            // Leaving the block stops the engine, which fires ApplicationStopping — the drain.
        }

        verify(exactly = 1) { anyConstructed<MaintenanceModeService>().stop() }
    }

    @Test
    fun `the shutdown drain stops every background service, drains and closes the database last`() {
        interceptServiceConstructors()

        testApplication {
            application { configureServer(config()) }
            // Leaving the block stops the engine, which fires ApplicationStopping — the drain.
        }

        verify(exactly = 1) { anyConstructed<RunnerRegistry>().stop() }
        verify(exactly = 1) { anyConstructed<CronSchedulerService>().stop() }
        verify(exactly = 1) { anyConstructed<MaintenanceModeService>().stop() }
        verify(exactly = 1) { anyConstructed<WorkspacePurgeService>().stop() }
        verify(exactly = 1) { anyConstructed<DispatchSweepService>().stop() }
        verify(exactly = 1) { anyConstructed<ContinuationSweepService>().stop() }
        // The hourly loop is stopped before the drain, which would otherwise join it.
        verify(exactly = 1) { anyConstructed<DatabaseService>().stopMaintenance() }
        // closeAll() is the drain's observable end: it runs after the in-flight join.
        verify(exactly = 1) { anyConstructed<ActiveSessionsRegistry>().closeAll() }
        verify(exactly = 1) { anyConstructed<DatabaseService>().close() }

        verifyOrder {
            // Every sweep is cancelled before the drain opens (ADR-0102) ...
            anyConstructed<DatabaseService>().stopMaintenance()
            // The drain's end is `closeAll`: the claim-queue consumers keep claiming until it
            // runs, and only then are they stopped (ADR-0066, ADR-0102).
            anyConstructed<ActiveSessionsRegistry>().closeAll()
            anyConstructed<RunnerRegistry>().stop()
            // The database closes last, once in-flight writes have drained (ADR-0020).
            anyConstructed<DatabaseService>().close()
        }
    }

    /**
     * The four startup sweeps are children of the application scope and die with it, so no fifth sweep
     * added the same way can outlive the scope (ADR-0102). Each `start` is captured with `callOriginal()`,
     * which keeps the real loop: a sweep left running would burn the drain window.
     */
    @Test
    fun `the four startup sweeps are children of the application scope and are cancelled with it`() {
        val purgeScopes = mutableListOf<CoroutineScope>()
        val maintenanceScopes = mutableListOf<CoroutineScope>()
        val dispatchScopes = mutableListOf<CoroutineScope>()
        val continuationScopes = mutableListOf<CoroutineScope>()
        val sweepJobs = mutableListOf<Job>()

        mockkConstructor(WorkspacePurgeService::class)
        every { anyConstructed<WorkspacePurgeService>().start(capture(purgeScopes)) } answers {
            callOriginal().also { sweepJobs += it }
        }
        mockkConstructor(DatabaseService::class)
        every { anyConstructed<DatabaseService>().startMaintenance(capture(maintenanceScopes), any()) } answers {
            callOriginal().also { sweepJobs += it }
        }
        mockkConstructor(DispatchSweepService::class)
        every { anyConstructed<DispatchSweepService>().start(capture(dispatchScopes)) } answers {
            callOriginal().also { sweepJobs += it }
        }
        mockkConstructor(ContinuationSweepService::class)
        every { anyConstructed<ContinuationSweepService>().start(capture(continuationScopes)) } answers {
            callOriginal().also { sweepJobs += it }
        }

        testApplication {
            application {
                configureServer(config())
                val applicationScope = get<CoroutineScope>(qualifier = named("applicationScope"))

                listOf(purgeScopes, maintenanceScopes, dispatchScopes, continuationScopes).forEach { captured ->
                    assertEquals(1, captured.size, "each sweep is started exactly once")
                    assertSame(applicationScope, captured.single(), "a sweep was started on an inline scope")
                }
                assertEquals(4, sweepJobs.size, "four sweep jobs are launched at boot")

                val scopeJob = applicationScope.coroutineContext.job
                sweepJobs.forEach { job ->
                    assertSame(scopeJob, job.parent, "a sweep job has no application scope as its parent")
                    assertTrue(scopeJob.children.contains(job), "a sweep job is not a child of the application scope")
                }

                scopeJob.cancel()
                sweepJobs.forEach { assertTrue(it.isCancelled, "a sweep job outlived the application scope") }

                // Cancellation is not completion: the drain joins every non-excluded scope child, so a
                // sweep still running when it opens burns the whole window. ADR-0102.
                val joined = withTimeoutOrNull(1_000) { sweepJobs.joinAll() }
                assertTrue(joined != null, "a sweep job had not finished 1s after the application scope was cancelled")
            }
        }
    }

    /**
     * An `Error` from a sweep tick is terminal for that loop but must not cancel the scope the four sweeps
     * share, or the run jobs on it: with the application scope's `SupervisorJob`, a sibling loop and the
     * runner consumers keep running (ADR-0102).
     */
    @Test
    fun `a failing sweep tick leaves the application scope, its sweeps and the runner consumers running`() {
        testApplication {
            application {
                configureServer(config())
                val applicationScope = get<CoroutineScope>(qualifier = named("applicationScope"))
                val scopeJob = applicationScope.coroutineContext.job
                val consumerJobs = get<RunnerRegistry>().consumerJobs()
                assertTrue(consumerJobs.isNotEmpty(), "no runner consumer runs on the application scope")

                val failing = TestSweep(TestFixtures.mockLogger(), failure = Error("boom"))
                val sibling = TestSweep(TestFixtures.mockLogger())
                // The handler keeps the terminal Error out of the test runner's uncaught-exception report;
                // the loop is still a child of the scope's own job.
                val failingScope =
                    CoroutineScope(applicationScope.coroutineContext + CoroutineExceptionHandler { _, _ -> })
                val failingJob = failing.start(failingScope)
                assertSame(scopeJob, failingJob.parent, "the failing sweep is not a child of the application scope")
                sibling.start(applicationScope)

                val ticks =
                    withTimeoutOrNull(8_000) {
                        while (sibling.ticks < 2) delay(50)
                        sibling.ticks
                    }

                assertTrue(failingJob.isCancelled, "an Error thrown by a tick must end that sweep's loop")
                assertTrue((ticks ?: 0) >= 2, "the sibling sweep stopped ticking after another sweep's tick failed")
                assertTrue(scopeJob.isActive, "a failed sweep tick cancelled the application scope")
                consumerJobs.forEach { assertTrue(it.isActive, "a failed sweep tick cancelled a runner consumer") }

                // The drain joins every scope child it does not find in `excluded`, so this test's own loop
                // must not outlive it. ADR-0102.
                sibling.stop()
            }
        }
    }

    /** A sweep whose tick can be made to fail terminally; [ticks] counts the completed ones. */
    private class TestSweep(
        logger: Logger,
        private val failure: Throwable? = null,
    ) : PeriodicSweep(intervalSec = 1, logger = logger, failureMessage = "Test sweep failed: {}") {
        @Volatile
        var ticks = 0
            private set

        override suspend fun sweep() {
            failure?.let { throw it }
            ticks++
        }
    }

    @Test
    fun `the drain does not wait out its window for a stopped sweep`() {
        val config = config().let { it.copy(server = it.server.copy(shutdownDrainSec = 30)) }

        val elapsed =
            measureTimeMillis {
                testApplication {
                    application { configureServer(config) }
                    // Leaving the block stops the engine, which fires ApplicationStopping — the drain.
                }
            }

        assertTrue(
            elapsed < 10_000,
            "an idle drain must return well under its ${config.server.shutdownDrainSec}s window; took ${elapsed}ms",
        )
    }
}
