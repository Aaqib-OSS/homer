package homer.app.executors

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.exceptions.AnotherProcessStillActive
import homer.app.exceptions.ClaimQueueFullException
import homer.app.exceptions.MaxLockWaitersExceededException
import homer.app.exceptions.MaxParallelRunsExceededException
import homer.app.exceptions.MaxQueuedRunsExceededException
import homer.app.exceptions.RunInputsTooLargeException
import homer.app.exceptions.RunnerClaimTimeoutException
import homer.app.exceptions.UnresolvedLockKeyPlaceholderException
import homer.app.exceptions.WorkspacePendingDeleteException
import homer.app.fixtures.TestFixtures
import homer.app.fixtures.eventually
import homer.app.infra.SecretRedactor
import homer.app.infra.TelemetryService
import homer.app.models.Cooldown
import homer.app.models.ProcessStatus
import homer.app.models.RunnerFilter
import homer.app.services.ProcessManager
import homer.app.services.QuestionsService
import homer.app.services.persistence.encodedParamsBytes
import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import ch.qos.logback.classic.Level as LogbackLevel
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * Unit tests for ProcessExecutor
 * Tests process execution lifecycle, telemetry integration, and error handling
 */
class ProcessExecutorTest {
    private lateinit var processExecutor: ProcessExecutor
    private lateinit var mockProcessManager: ProcessManager
    private lateinit var mockQuestionsService: QuestionsService
    private lateinit var mockRunMessages: RunMessageExpiry
    private lateinit var mockTelemetryService: TelemetryService
    private lateinit var mockLogger: org.slf4j.Logger
    private lateinit var mockSpan: Span
    private lateinit var mockProcess: Process
    private lateinit var testScope: CoroutineScope

    private val testContext = Context.current()

    /** A cap the small maps these tests build never reach, so they exercise the paths under the bound. */
    private val defaultMaxInputBytes = 1L * 1024 * 1024

    /** The run's declared secret input and the value behind its `@SYSENV:` name: both are needles. */
    private val secretInputCanary = "secret-in-${UUID.randomUUID()}"

    private val sysEnvCanary = "sysenv-${UUID.randomUUID()}"

    private val canaries get() = listOf(secretInputCanary, sysEnvCanary)

    /** This test's own logger, so the failure lines an executor writes can be read back whole. */
    private val captureLogger = LoggerFactory.getLogger("homer.test.failure-screen.${UUID.randomUUID()}")

    /** The run's redactor over both canaries, as `Process.failureReasonRedactor` builds it. */
    private fun canaryRedactor(): SecretRedactor =
        SecretRedactor.from(
            mapOf("SECRET_IN" to secretInputCanary, "SYSENV_TOKEN" to sysEnvCanary),
            setOf("SECRET_IN", "SYSENV_TOKEN"),
        )

    @BeforeEach
    fun setup() {
        mockProcessManager = mockk(relaxed = true)
        mockQuestionsService = mockk(relaxed = true)
        mockRunMessages = mockk(relaxed = true)
        mockSpan = TestFixtures.mockSpan()
        mockTelemetryService = TestFixtures.mockTelemetryService(mockSpan)
        mockLogger = TestFixtures.mockLogger()
        mockProcess = mockk(relaxed = true)
        testScope = CoroutineScope(Dispatchers.Default + Job())

        // Setup default behavior
        every { mockProcess.name } returns "test-agent"
        every { mockProcess.queryParams } returns emptyMap()
        // Relaxed mocks answer an Int? property with 0, never null; pin the real default so
        // the NewRunRecord handed to obtainProcessId describes a rootless run.
        every { mockProcess.rootProcessId } returns null
        // The mock manager answers the input size with the encoder the row write uses, so a test
        // exercising the cap measures exactly what would be persisted.
        every { mockProcessManager.storedInputBytes(any()) } answers { encodedParamsBytes(firstArg()) }
        coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
        coEvery { mockProcessManager.setProcessStatus(any(), any()) } just Runs
        coEvery { mockProcessManager.compareAndSetStatus(any(), any(), any()) } returns true
        coEvery { mockProcessManager.assignJob(any(), any()) } just Runs
        coEvery { mockProcessManager.removeJob(any()) } just Runs

        processExecutor =
            ProcessExecutor(
                telemetryService = mockTelemetryService,
                processManager = mockProcessManager,
                runInputBytes = mockProcessManager,
                maxInputBytes = defaultMaxInputBytes,
                questionsService = mockQuestionsService,
                runMessages = mockRunMessages,
                coroutineScope = testScope,
                logger = mockLogger,
            )
    }

    @AfterEach
    fun teardown() {
        unmockkAll()
    }

    // ========== Process Creation Tests ==========

    @Test
    fun `execute should obtain process ID from ProcessManager`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 42
            coEvery { mockProcess.execute(any(), any()) } just Runs

            val result = processExecutor.execute(mockProcess, testContext)

            assertEquals(42, result.processId)
            coVerify { mockProcessManager.obtainProcessId(any()) }
        }

    @Test
    fun `execute should return ProcessCreationResult with process ID`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 123
            coEvery { mockProcess.execute(any(), any()) } just Runs

            val result = processExecutor.execute(mockProcess, testContext)

            assertEquals(123, result.processId)
        }

    // ========== Per-run input cap (CWE-770) ==========

    @Test
    fun `CWE-770 inputs over maxInputBytes are refused before any row is written`() =
        runBlocking {
            val secret = "s3cr3t-".repeat(64)
            every { mockProcess.queryParams } returns mapOf("TOKEN" to secret)
            val overCap = executorWithMaxInputBytes(64)

            val refused = assertFailsWith<RunInputsTooLargeException> { overCap.execute(mockProcess, testContext) }

            assertEquals(64, refused.maxBytes)
            assertEquals(encodedParamsBytes(mapOf("TOKEN" to secret)), refused.actualBytes)
            assertFalse(refused.message!!.contains(secret), refused.message)
            assertFalse(refused.message!!.contains("TOKEN"), refused.message)
            coVerify(exactly = 0) { mockProcessManager.obtainProcessId(any()) }
            coVerify(exactly = 0) { mockProcessManager.assignJob(any(), any()) }
        }

    @Test
    fun `a start exactly at maxInputBytes is accepted and one byte over is refused`() =
        runBlocking {
            val params = mapOf("KEY" to "a value")
            every { mockProcess.queryParams } returns params
            coEvery { mockProcess.execute(any(), any()) } just Runs
            val exact = encodedParamsBytes(params)

            assertEquals(1, executorWithMaxInputBytes(exact).execute(mockProcess, testContext).processId)
            assertFailsWith<RunInputsTooLargeException> {
                executorWithMaxInputBytes(exact - 1).execute(mockProcess, testContext)
            }
        }

    @Test
    fun `CWE-770 a start is refused exactly when the stored inputs exceed the cap`() =
        runTest {
            val cap = 256L
            val executor = executorWithMaxInputBytes(cap)
            val multiByte = Arb.element(listOf('a', 'b', 'é', 'ř', '中', '€').map { Codepoint(it.code) })
            val params =
                Arb.map(
                    Arb.string(0..12, multiByte),
                    Arb.string(0..120, multiByte),
                    minSize = 0,
                    maxSize = 4,
                )
            // Recorded once, reading the current inputs at call time: re-recording a stub per
            // checkAll iteration on the shared mock intermittently breaks MockK's recorder (W-025).
            var inputs: Map<String, String> = emptyMap()
            every { mockProcess.queryParams } answers { inputs }
            coEvery { mockProcess.execute(any(), any()) } just Runs

            checkAll(300, params) { generated ->
                inputs = generated

                val thrown = runCatching { executor.execute(mockProcess, testContext) }.exceptionOrNull()

                val stored = encodedParamsBytes(generated)
                assertEquals(
                    stored > cap,
                    thrown is RunInputsTooLargeException,
                    "stored $stored bytes against a $cap-byte cap: $inputs",
                )
            }
        }

    @Test
    fun `execute should log process creation`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.name } returns "my-agent"

            processExecutor.execute(mockProcess, testContext)

            verify { mockLogger.info(match { it.contains("Process created") }, 1, "my-agent") }
        }

    @Test
    fun `execute should pass agent name to obtainProcessId`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.name } returns "my-custom-agent"

            processExecutor.execute(mockProcess, testContext)

            coVerify { mockProcessManager.obtainProcessId(match { it.agentName == "my-custom-agent" }) }
        }

    @Test
    fun `execute should transition through CREATED and FINISHED statuses`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } coAnswers {
                delay(10)
            }

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Both statuses should have been set
            coVerify {
                mockProcessManager.compareAndSetStatus(
                    1,
                    setOf(ProcessStatus.CREATED),
                    ProcessStatus.CREATED,
                )
            }
            coVerify {
                mockProcessManager.compareAndSetStatus(
                    1,
                    any(),
                    ProcessStatus.FINISHED,
                )
            }
        }

    @Test
    fun `execute should log successful completion`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 5
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockLogger.info(match { it.contains("completed successfully") }, 5) }
        }

    // ========== Failure Handling Tests ==========

    @Test
    fun `execute should set status to FAILED when process execution throws exception`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("Test error")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerify {
                mockProcessManager.compareAndSetStatus(1, any(), ProcessStatus.FAILED)
            }
        }

    @Test
    fun `execute should log error when process execution fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 2
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            val exception = RuntimeException("Execution failed")
            coEvery { mockProcess.execute(any(), any()) } throws exception

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify {
                mockLogger.error(
                    match { it.contains("failed") },
                    2,
                    "Execution failed",
                    "RuntimeException",
                )
            }
        }

    @Test
    fun `execute should not throw exception when process fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("Test error")

            // Should not throw - exceptions are caught
            val result = processExecutor.execute(mockProcess, testContext)

            assertEquals(1, result.processId)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }
        }

    @Test
    fun `execute should pass process owner to obtainProcessId`() =
        runBlocking {
            coEvery {
                mockProcessManager.obtainProcessId(match { it.owner == "ci" })
            } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.owner } returns "ci"

            processExecutor.execute(mockProcess, testContext)

            coVerify {
                mockProcessManager.obtainProcessId(match { it.agentName == "test-agent" && it.owner == "ci" })
            }
        }

    @Test
    fun `execute hands the agent cooldown to obtainProcessId`() =
        runBlocking {
            // The bound is enforced inside obtainProcessId's transaction, atomic with the INSERT; if this wiring
            // is dropped the cooldown silently stops binding (ADR-0051).
            val cooldown = Cooldown(minInterval = "1m", key = "mr-{{MR}}")
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.cooldown } returns cooldown
            every { mockProcess.cooldownKey } returns "mr-1"

            processExecutor.execute(mockProcess, testContext)

            coVerify {
                mockProcessManager.obtainProcessId(
                    match {
                        it.cooldown == cooldown &&
                            // The rendered key rides with the window it scopes: dropping this wiring
                            // would count the window per agent again, silently. See ADR-0106.
                            it.cooldownKey == "mr-1"
                    },
                )
            }
        }

    @Test
    fun `execute stores the process parent id with the row`() =
        runBlocking {
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.parentProcessId } returns 7

            processExecutor.execute(mockProcess, testContext)

            coVerify {
                mockProcessManager.obtainProcessId(match { it.parentProcessId == 7 })
            }
        }

    @Test
    fun `execute stores the process root id and fromInputs tags with the row`() =
        runBlocking {
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.rootProcessId } returns 3
            every { mockProcess.fromInputTags } returns listOf("mr:15", "projectId:4711")

            processExecutor.execute(mockProcess, testContext)

            coVerify {
                mockProcessManager.obtainProcessId(
                    match { it.rootProcessId == 3 && it.tags == listOf("mr:15", "projectId:4711") },
                )
            }
        }

    // ========== Job Management Tests ==========

    @Test
    fun `execute should assign job to process`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } coAnswers {
                delay(50)
            }

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Job should be assigned immediately
            coVerify { mockProcessManager.assignJob(1, any()) }
        }

    @Test
    fun `execute should remove job after completion`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerify { mockProcessManager.removeJob(1) }
        }

    @Test
    fun `execute should remove job even when process fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("Test error")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerify { mockProcessManager.removeJob(1) }
        }

    // ========== Telemetry Tests ==========

    @Test
    fun `execute should create span with agent_execution name`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify(atLeast = 1) { mockTelemetryService.tracer }
        }

    @Test
    fun `execute should set process id attribute on span`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 42
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockSpan.setAttribute("process.id", 42L) }
        }

    @Test
    fun `execute should set WORKING status attribute on span`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockSpan.setAttribute("process.status", "CREATED") }
        }

    @Test
    fun `execute should set FINISHED status attribute on span when successful`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockSpan.setAttribute("process.status", "FINISHED") }
        }

    @Test
    fun `execute should set FAILED status attribute on span when process fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("Test error")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockSpan.setAttribute("process.status", "FAILED") }
        }

    @Test
    fun `execute should set OK status on span when successful`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockSpan.setStatus(StatusCode.OK) }
        }

    @Test
    fun `execute should set ERROR status on span when process fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("Test error")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify {
                mockSpan.setStatus(
                    StatusCode.ERROR,
                    match { it.contains("Agent execution failed") },
                )
            }
        }

    @Test
    fun `execute should record no exception event on the span when process fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            val exception = RuntimeException("Test error")
            coEvery { mockProcess.execute(any(), any()) } throws exception

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // The event would carry the raw message and stack trace beside the screened status. CWE-532.
            verify(exactly = 0) { mockSpan.recordException(any()) }
        }

    @Test
    fun `execute should end span after successful completion`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockSpan.end() }
        }

    @Test
    fun `execute should end span even when process fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("Test error")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            verify { mockSpan.end() }
        }

    @Test
    fun `execute should call process execute with correct parameters`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 123
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerify { mockProcess.execute(123, mockSpan) }
        }

    // ========== Concurrent Execution Tests ==========

    @Test
    fun `should handle multiple concurrent process executions`() =
        runBlocking {
            var processIdCounter = 0
            coEvery { mockProcessManager.obtainProcessId(any()) } answers { processIdCounter++ }
            coEvery { mockProcess.execute(any(), any()) } coAnswers {
                delay(50)
            }

            // Execute 5 processes concurrently
            val results =
                (1..5).map {
                    processExecutor.execute(mockProcess, testContext)
                }

            // All should have unique IDs
            val ids = results.map { it.processId }
            assertEquals(5, ids.toSet().size)

            // Wait for all to complete
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // All should have been executed
            coVerify(exactly = 5) { mockProcess.execute(any(), any()) }
        }

    @Test
    fun `should handle concurrent success and failure scenarios`() =
        runBlocking {
            var processIdCounter = 0
            coEvery { mockProcessManager.obtainProcessId(any()) } answers {
                processIdCounter++
            }

            // Create two different processes - one that succeeds, one that fails
            val successProcess = mockk<Process>(relaxed = true)
            val failProcess = mockk<Process>(relaxed = true)
            every { successProcess.name } returns "success-agent"
            every { failProcess.name } returns "fail-agent"

            coEvery { successProcess.execute(any(), any()) } coAnswers { delay(10) }
            coEvery { failProcess.execute(any(), any()) } throws RuntimeException("Test error")

            // Execute both types
            processExecutor.execute(successProcess, testContext)
            processExecutor.execute(failProcess, testContext)

            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Should have both FINISHED and FAILED statuses
            coVerify(atLeast = 1) {
                mockProcessManager.compareAndSetStatus(
                    any(),
                    any(),
                    ProcessStatus.FINISHED,
                )
            }
            coVerify(atLeast = 1) {
                mockProcessManager.compareAndSetStatus(
                    any(),
                    any(),
                    ProcessStatus.FAILED,
                )
            }
        }

    // ========== Integration Tests ==========

    @Test
    fun `full successful execution lifecycle should work correctly`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            val result = processExecutor.execute(mockProcess, testContext)

            assertEquals(1, result.processId)

            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // assignJob runs on the caller thread, racing the launched body on Dispatchers.Default, so it cannot join
            // the ordered block (it would flake under load); only verify that it happened.
            coVerify { mockProcessManager.assignJob(1, any()) }

            // Verify complete lifecycle (calls with a real happens-before chain only)
            coVerifyOrder {
                mockProcessManager.obtainProcessId(any())
                mockLogger.info(any<String>(), 1, any<String>())
                mockProcessManager.compareAndSetStatus(
                    1,
                    setOf(ProcessStatus.CREATED),
                    ProcessStatus.CREATED,
                )
                mockProcess.execute(1, any())
                mockProcessManager.compareAndSetStatus(
                    1,
                    any(),
                    ProcessStatus.FINISHED,
                )
                mockLogger.info(any<String>(), 1)
                mockSpan.end()
                mockProcessManager.removeJob(1)
            }
        }

    @Test
    fun `full failed execution lifecycle should work correctly`() =
        runBlocking {
            val exception = RuntimeException("Execution failed")
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 2
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            coEvery { mockProcess.execute(any(), any()) } throws exception

            val result = processExecutor.execute(mockProcess, testContext)

            assertEquals(2, result.processId)

            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // assignJob runs on the caller thread, racing the launched body on Dispatchers.Default, so it cannot join
            // the ordered block (it would flake under load); only verify that it happened.
            coVerify { mockProcessManager.assignJob(2, any()) }

            // Verify complete failure lifecycle (calls with a real happens-before chain only)
            coVerifyOrder {
                mockProcessManager.obtainProcessId(any())
                mockLogger.info(any<String>(), 2, any<String>())
                mockProcessManager.compareAndSetStatus(
                    2,
                    setOf(ProcessStatus.CREATED),
                    ProcessStatus.CREATED,
                )
                mockProcess.execute(2, any())
                mockProcessManager.compareAndSetStatus(2, any(), ProcessStatus.FAILED)
                mockLogger.error(any<String>(), 2, any<String>(), "RuntimeException")
                mockSpan.end()
                mockProcessManager.removeJob(2)
            }
        }

    // ========== Question Expiry Tests ==========

    @Test
    fun `execute should expire questions after successful completion`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerifyOrder {
                mockQuestionsService.expireForProcess(1)
                mockRunMessages.closeForProcess(1)
            }
            coVerify(exactly = 1) { mockRunMessages.closeForProcess(1) }
        }

    @Test
    fun `execute should expire questions when process fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 2
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("boom")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerifyOrder {
                mockQuestionsService.expireForProcess(2)
                mockRunMessages.closeForProcess(2)
            }
            coVerify(exactly = 1) { mockRunMessages.closeForProcess(2) }
        }

    @Test
    fun `execute should expire questions when process is killed`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 3
            coEvery { mockProcess.execute(any(), any()) } coAnswers {
                delay(50)
                throw kotlinx.coroutines.CancellationException("Killed !")
            }
            coEvery { mockProcessManager.getProcessStatus(3) } returns ProcessStatus.KILLED

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerifyOrder {
                mockQuestionsService.expireForProcess(3)
                mockRunMessages.closeForProcess(3)
            }
            coVerify(exactly = 1) { mockRunMessages.closeForProcess(3) }
        }

    @Test
    fun `execute should still release the job when closing the inbox fails`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 4
            coEvery { mockProcess.execute(any(), any()) } just Runs
            coEvery { mockRunMessages.closeForProcess(4) } throws RuntimeException("db down")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            coVerify { mockProcessManager.removeJob(4) }
        }

    // ========== purgeAt Tests ==========

    @Test
    fun `execute should set purgeAt on ProcessManager after successful completion`() =
        runBlocking {
            val fiveDaysInSeconds = 5 * 86400L
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.purgeAfterSeconds } returns fiveDaysInSeconds
            every { mockProcess.purgeRecordAfterSeconds } returns fiveDaysInSeconds
            // mockProcess is relaxed, so retainArtifacts would default to emptyList() and a match{} on the 4th
            // setPurgeAt arg would pass even if the wrong field were forwarded; pin it.
            every { mockProcess.retainArtifacts } returns listOf("decision.json")

            val beforeCall = System.currentTimeMillis() / 1000

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            val afterCall = System.currentTimeMillis() / 1000

            coVerify {
                mockProcessManager.setPurgeAt(
                    1,
                    match { purgeAt ->
                        purgeAt >= beforeCall + fiveDaysInSeconds && purgeAt <= afterCall + fiveDaysInSeconds
                    },
                    match { recordPurgeAt ->
                        recordPurgeAt >= beforeCall + fiveDaysInSeconds && recordPurgeAt <= afterCall + fiveDaysInSeconds
                    },
                    listOf("decision.json"),
                )
            }
        }

    @Test
    fun `execute schedules the record purge on its own, longer window`() =
        runBlocking {
            val fiveDaysInSeconds = 5 * 86400L
            val thirtyDaysInSeconds = 30L * 24 * 60 * 60
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            every { mockProcess.purgeAfterSeconds } returns fiveDaysInSeconds
            every { mockProcess.purgeRecordAfterSeconds } returns thirtyDaysInSeconds

            val beforeCall = System.currentTimeMillis() / 1000

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            val afterCall = System.currentTimeMillis() / 1000

            // The directory goes at 5d; the record — the thing a link in a ticket
            // resolves against — stays for 30.
            coVerify {
                mockProcessManager.setPurgeAt(
                    1,
                    match { purgeAt ->
                        purgeAt >= beforeCall + fiveDaysInSeconds && purgeAt <= afterCall + fiveDaysInSeconds
                    },
                    match { recordPurgeAt ->
                        recordPurgeAt >= beforeCall + thirtyDaysInSeconds && recordPurgeAt <= afterCall + thirtyDaysInSeconds
                    },
                )
            }
        }

    // ========== KILLED Status Preservation Tests ==========

    @Test
    fun `execute should preserve KILLED status when process is killed via API`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1

            // Simulate process being killed while running
            coEvery { mockProcess.execute(any(), any()) } coAnswers {
                delay(50)
                throw kotlinx.coroutines.CancellationException("Killed !")
            }

            // When getProcessStatus is called, return KILLED (status was set by killProcess)
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.KILLED

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Should NOT set status to FAILED
            coVerify(exactly = 0) {
                mockProcessManager.setProcessStatus(1, ProcessStatus.FAILED)
            }

            // Telemetry should show KILLED
            verify { mockSpan.setAttribute("process.status", "KILLED") }
        }

    @Test
    fun `execute should set FAILED status when process fails normally`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("Normal error")

            // Status is not KILLED
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.WORKING

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Should set status to FAILED
            coVerify {
                mockProcessManager.compareAndSetStatus(1, any(), ProcessStatus.FAILED)
            }

            // Telemetry should show FAILED
            verify { mockSpan.setAttribute("process.status", "FAILED") }
        }

    @Test
    fun `execute should preserve KILLED status from lock manager kill`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1

            // Simulate lock manager killing the process
            coEvery { mockProcess.execute(any(), any()) } coAnswers {
                delay(50)
                throw kotlinx.coroutines.CancellationException("The new process 2 takes precedence")
            }

            // When getProcessStatus is called, return KILLED (status was set by lock manager)
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.KILLED

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Should NOT overwrite KILLED status
            coVerify(exactly = 0) {
                mockProcessManager.setProcessStatus(1, ProcessStatus.FAILED)
            }

            // Telemetry should show KILLED
            verify { mockSpan.setAttribute("process.status", "KILLED") }
        }

    @Test
    fun `execute should preserve KILLED when kill races with successful completion (audit #9)`() =
        runBlocking {
            // Happy path: process.execute() returns normally. Concurrently, killProcess set
            // KILLED. The FINISHED write must be guarded so KILLED is preserved.
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            // Simulate concurrent kill: by the time CAS runs, status is already KILLED.
            coEvery {
                mockProcessManager.compareAndSetStatus(
                    1,
                    any(),
                    ProcessStatus.FINISHED,
                )
            } returns false
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.KILLED

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Must not bypass the guard with a plain setProcessStatus(FINISHED).
            coVerify(exactly = 0) {
                mockProcessManager.setProcessStatus(1, ProcessStatus.FINISHED)
            }
            // Telemetry reflects the actual final status.
            verify { mockSpan.setAttribute("process.status", "KILLED") }
        }

    @Test
    fun `execute should preserve KILLED when kill races with the failure path`() =
        runBlocking {
            // Failure path: process.execute() throws while a concurrent killProcess moves the record to KILLED;
            // the FAILED write must be guarded like the FINISHED write so KILLED is never overwritten.
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws RuntimeException("boom")

            var status = ProcessStatus.WORKING
            coEvery { mockProcessManager.getProcessStatus(1) } coAnswers { status }
            // The kill wins the mutex against the FAILED write attempt: the CAS
            // observes KILLED and refuses the transition.
            coEvery {
                mockProcessManager.compareAndSetStatus(1, any(), ProcessStatus.FAILED)
            } coAnswers {
                status = ProcessStatus.KILLED
                false
            }

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Must not bypass the guard with a plain setProcessStatus(FAILED).
            coVerify(exactly = 0) {
                mockProcessManager.setProcessStatus(1, ProcessStatus.FAILED)
            }
            // Telemetry reflects the actual final status.
            verify { mockSpan.setAttribute("process.status", "KILLED") }
        }

    @Test
    fun `execute should preserve a KILLED that landed before the job's first status write`() =
        runBlocking {
            // A caller can kill a run between obtainProcessId and the job's first status write; the CREATED
            // write must not overwrite that KILLED, which unguarded ended the run FAILED.
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            var status = ProcessStatus.KILLED
            coEvery { mockProcessManager.getProcessStatus(1) } coAnswers { status }
            coEvery { mockProcessManager.setProcessStatus(1, any()) } coAnswers { status = secondArg() }
            coEvery { mockProcessManager.compareAndSetStatus(1, any(), any()) } coAnswers {
                if (status in secondArg<Set<ProcessStatus>>()) {
                    status = thirdArg()
                    true
                } else {
                    false
                }
            }
            coEvery { mockProcess.execute(any(), any()) } throws CancellationException("killed")

            processExecutor.execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            assertEquals(ProcessStatus.KILLED, status)
        }

    @Test
    fun `execute should set FAILED for lock collision with consistent telemetry`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            val exception = homer.app.exceptions.AnotherProcessStillActive(999)
            coEvery { mockProcess.execute(any(), any()) } throws exception

            // Status is not KILLED (process never ran)
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.CREATED

            executeAndJoin()

            // Should set status to FAILED
            coVerify {
                mockProcessManager.compareAndSetStatus(1, any(), ProcessStatus.FAILED)
            }

            // Telemetry should ALSO be FAILED (fixes inconsistency), reported as a cancellation
            // because the run never started.
            verify { mockSpan.setAttribute("process.status", "FAILED") }
            verify { mockSpan.addEvent("process.status.failed") }
            verify { mockSpan.setStatus(StatusCode.ERROR, "Agent execution cancelled: ${exception.message}") }
            verify(exactly = 0) { mockSpan.recordException(any()) }
            verify { mockLogger.error("Process {} cancelled: {} ({})", 1, exception.message, "AnotherProcessStillActive") }
        }

    @Test
    fun `a REJECT parallel-run cap is reported as a cancellation, not as a run failure`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            val exception = MaxParallelRunsExceededException("demo", 3)
            coEvery { mockProcess.execute(any(), any()) } throws exception
            // Status is not KILLED (process never ran), matching the lock-collision fixture.
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.CREATED

            executeAndJoin()

            verify(exactly = 0) { mockSpan.recordException(any()) }
            verify { mockLogger.error("Process {} cancelled: {} ({})", 1, exception.message, "MaxParallelRunsExceededException") }
        }

    @Test
    fun `a mid-run failure is reported as a run failure on the span and in the log`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            val exception = IllegalStateException("boom")
            coEvery { mockProcess.execute(any(), any()) } throws exception
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FAILED

            executeAndJoin()

            verify { mockSpan.setAttribute("process.status", "FAILED") }
            verify { mockSpan.addEvent("process.status.failed") }
            verify { mockSpan.setStatus(StatusCode.ERROR, "Agent execution failed: boom") }
            verify(exactly = 0) { mockSpan.recordException(any()) }
            verify { mockLogger.error("Process {} failed: {} ({})", 1, "boom", "IllegalStateException") }
        }

    // ========== Pre-start failure reason (ADR-0020) ==========

    /**
     * Runs [processExecutor.execute] and joins the job it launched, so the failure path has
     * committed before the assertions: a fixed `delay` lets a mutated path land after them.
     */
    private suspend fun executeAndJoin(executor: ProcessExecutor = processExecutor) {
        val job = slot<Job>()
        coEvery { mockProcessManager.assignJob(any(), capture(job)) } just Runs
        executor.execute(mockProcess, testContext)
        job.captured.join()
    }

    /** The executor under test logging to [logger], for a test that reads back the lines it wrote. */
    private fun executorLoggingTo(logger: org.slf4j.Logger): ProcessExecutor =
        ProcessExecutor(
            telemetryService = mockTelemetryService,
            processManager = mockProcessManager,
            runInputBytes = mockProcessManager,
            maxInputBytes = defaultMaxInputBytes,
            questionsService = mockQuestionsService,
            runMessages = mockRunMessages,
            coroutineScope = testScope,
            logger = logger,
        )

    /**
     * Runs [block] with [captureLogger] capturing, returning what it wrote: a mock logger answers a
     * `verify` about arguments but never shows whether a stack trace rode along.
     */
    private suspend fun <T> withCapturedErrors(block: suspend () -> T): Pair<T, List<ILoggingEvent>> {
        val logback = captureLogger as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logback.addAppender(appender)
        try {
            return block() to appender.list.filter { it.level == LogbackLevel.ERROR }
        } finally {
            logback.detachAppender(appender)
            appender.stop()
        }
    }

    /**
     * Asserts the run's failure sinks hold no canary and no raw throwable: the span's status detail and
     * events, and the one log line the branch wrote.
     */
    private fun assertFailureSinksCanaryFree(
        statusPrefix: String,
        events: List<ILoggingEvent>,
    ) {
        verify {
            mockSpan.setStatus(
                StatusCode.ERROR,
                match { it.startsWith(statusPrefix) && SecretRedactor.REDACTED in it && canaries.none { c -> c in it } },
            )
        }
        verify(exactly = 0) { mockSpan.addEvent(match { event -> canaries.any { it in event } }) }
        verify(exactly = 0) { mockSpan.recordException(any()) }
        assertEquals(1, events.size, "the branch logs one line: ${events.map { it.formattedMessage }}")
        val line = events.single()
        assertTrue(SecretRedactor.REDACTED in line.formattedMessage, "the log line must show the mask: ${line.formattedMessage}")
        assertTrue(canaries.none { it in line.formattedMessage }, "the log line leaked a canary: ${line.formattedMessage}")
        assertEquals(null, line.throwableProxy, "the raw throwable must not be attached to the log line")
    }

    // ========== Failure-message redaction (CWE-532) ==========

    @Test
    fun `a cancelled run masks the secret input and the SYSENV value on its span and in its log`() =
        runBlocking {
            // The unresolved lock-key placeholder names are the run's own values here, so the message
            // this branch reports carries both canaries.
            every { mockProcess.failureReasonRedactor } returns canaryRedactor()
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.CREATED
            coEvery { mockProcess.execute(any(), any()) } throws UnresolvedLockKeyPlaceholderException(canaries)

            val (_, events) = withCapturedErrors { executeAndJoin(executorLoggingTo(captureLogger)) }

            assertFailureSinksCanaryFree("Agent execution cancelled: ", events)
            // The stored reason keeps its own screen (ADR-0098), unmoved by the two sinks above.
            coVerify {
                mockProcessManager.setFailureReason(
                    1,
                    match { SecretRedactor.REDACTED in it && canaries.none { c -> c in it } },
                    null,
                )
            }
        }

    @Test
    fun `a killed run masks the secret input and the SYSENV value on its span and in its log`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns canaryRedactor()
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.KILLED
            coEvery { mockProcess.execute(any(), any()) } throws
                IllegalStateException("killed while reading $secretInputCanary and $sysEnvCanary")

            val (_, events) = withCapturedErrors { executeAndJoin(executorLoggingTo(captureLogger)) }

            assertFailureSinksCanaryFree("Process killed: ", events)
        }

    @Test
    fun `a failed run masks the secret input and the SYSENV value on its span and in its log`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns canaryRedactor()
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FAILED
            coEvery { mockProcess.execute(any(), any()) } throws
                IllegalStateException("the step failed with $secretInputCanary and $sysEnvCanary")

            val (_, events) = withCapturedErrors { executeAndJoin(executorLoggingTo(captureLogger)) }

            assertFailureSinksCanaryFree("Agent execution failed: ", events)
        }

    @Test
    fun `a secret that sits only in a nested cause reaches no sink`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns canaryRedactor()
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FAILED
            coEvery { mockProcess.execute(any(), any()) } throws
                IllegalStateException(
                    "the step failed",
                    RuntimeException("inner: $secretInputCanary and $sysEnvCanary"),
                )

            val (_, events) = withCapturedErrors { executeAndJoin(executorLoggingTo(captureLogger)) }

            verify { mockSpan.setStatus(StatusCode.ERROR, "Agent execution failed: the step failed") }
            verify(exactly = 0) { mockSpan.recordException(any()) }
            val line = events.single().formattedMessage
            assertTrue(canaries.none { it in line }, "the log line leaked a nested cause's secret: $line")
            assertTrue("inner:" !in line, "the nested cause's own message must not be logged: $line")
        }

    @Test
    fun `a failed run's log names the exception class, never the null placeholder`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FAILED
            coEvery { mockProcess.execute(any(), any()) } throws IllegalStateException("the step failed")

            val (_, events) = withCapturedErrors { executeAndJoin(executorLoggingTo(captureLogger)) }

            assertTrue(
                events.single().formattedMessage.endsWith("(IllegalStateException)"),
                "the log line must name the exception's class: ${events.single().formattedMessage}",
            )
        }

    @Test
    fun `an inbox close failure masks the secret in its log line and logs no throwable`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns canaryRedactor()
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            coEvery { mockRunMessages.closeForProcess(1) } throws
                RuntimeException("close failed for $secretInputCanary and $sysEnvCanary")

            val (_, events) = withCapturedErrors { executeAndJoin(executorLoggingTo(captureLogger)) }

            assertEquals(1, events.size, "the branch logs one line: ${events.map { it.formattedMessage }}")
            val line = events.single()
            assertTrue(SecretRedactor.REDACTED in line.formattedMessage, "the log line must show the mask: ${line.formattedMessage}")
            assertTrue(canaries.none { it in line.formattedMessage }, "the log line leaked a canary: ${line.formattedMessage}")
            assertEquals(null, line.throwableProxy, "the raw throwable must not be attached to the log line")
        }

    @Test
    fun `a continuation hook failure masks the secret in its log line and logs no throwable`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns canaryRedactor()
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            val (_, events) =
                withCapturedErrors {
                    executeAndJoin(
                        executorWithOnTerminal(
                            captureLogger,
                            { _, _ -> throw RuntimeException("hook failed for $secretInputCanary and $sysEnvCanary") },
                        ),
                    )
                }

            assertEquals(1, events.size, "the branch logs one line: ${events.map { it.formattedMessage }}")
            val line = events.single()
            assertTrue(SecretRedactor.REDACTED in line.formattedMessage, "the log line must show the mask: ${line.formattedMessage}")
            assertTrue(canaries.none { it in line.formattedMessage }, "the log line leaked a canary: ${line.formattedMessage}")
            assertEquals(null, line.throwableProxy, "the raw throwable must not be attached to the log line")
        }

    /** Runs [e] through the failure path and returns what the executor stored as the reason. */
    private suspend fun storedReasonFor(
        e: Exception,
        redactor: SecretRedactor = SecretRedactor.NONE,
    ): String? {
        val reason = slot<String>()
        every { mockProcess.failureReasonRedactor } returns redactor
        coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
        coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FAILED
        coEvery { mockProcess.execute(any(), any()) } throws e
        coEvery { mockProcessManager.setFailureReason(1, capture(reason), any()) } returns true

        executeAndJoin()

        return if (reason.isCaptured) reason.captured else null
    }

    @Test
    fun `a SKIP_CURRENT lock skip is stored with the run that held the lock`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FAILED
            coEvery { mockProcess.execute(any(), any()) } throws AnotherProcessStillActive(999)
            coEvery { mockProcessManager.setFailureReason(1, any(), any()) } returns true

            executeAndJoin()

            coVerify { mockProcessManager.setFailureReason(1, match { it.contains("SKIP_CURRENT") }, 999) }
        }

    @Test
    fun `an unresolved lock key placeholder ends the run FAILED with the placeholder stored`() =
        runBlocking {
            val exception = UnresolvedLockKeyPlaceholderException(listOf("TICKET_ID"))
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } throws exception
            // Status is not KILLED: the run never started, and no other run's collision was
            // resolved here (no SKIP, no kill). See ADR-0047.
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.CREATED
            coEvery { mockProcessManager.setFailureReason(1, any(), any()) } returns true

            executeAndJoin()

            coVerify { mockProcessManager.compareAndSetStatus(1, any(), ProcessStatus.FAILED) }
            coVerify {
                mockProcessManager.setFailureReason(
                    1,
                    "Lock key placeholder {{TICKET_ID}} has no value (lockStrategy.key), so this run never started.",
                    null,
                )
            }
            // The never-ran branch: reported as a cancellation, without the failure stack trace.
            verify { mockSpan.setAttribute("process.status", "FAILED") }
            verify { mockLogger.error("Process {} cancelled: {} ({})", 1, exception.message, "UnresolvedLockKeyPlaceholderException") }
        }

    @Test
    fun `a lock key placeholder denial is stored redacted`() =
        runBlocking {
            // The run's own redactor screens the stored sentence, exactly as it does for the
            // other pre-start causes (ADR-0052/ADR-0098).
            val redactor = SecretRedactor.from(mapOf("SECRET_TOKEN" to "s3cr3t-value"), setOf("SECRET_TOKEN"))
            val reason = storedReasonFor(UnresolvedLockKeyPlaceholderException(listOf("TICKET_ID")), redactor)!!

            assertEquals(
                "Lock key placeholder {{TICKET_ID}} has no value (lockStrategy.key), so this run never started.",
                reason,
            )
            assertTrue(!reason.contains("s3cr3t-value"), "reason=$reason")
        }

    @Test
    fun `a workspace pending-delete refusal is stored`() =
        runBlocking {
            val reason = storedReasonFor(WorkspacePendingDeleteException(1))!!

            assertEquals(
                "Workspace directory was still being deleted for an evicted run, so this run never started.",
                reason,
            )
            coVerify { mockProcessManager.setFailureReason(1, reason, null) }
        }

    @Test
    fun `a claim timeout is stored with the alias-free filter and the public reason`() =
        runBlocking {
            val reason =
                storedReasonFor(
                    RunnerClaimTimeoutException(
                        60.seconds,
                        RunnerFilter.Alias("k8s-dev"),
                        "runner 'k8s-dev' was at its concurrency limit",
                        "every matching runner was at its concurrency limit",
                    ),
                )!!

            assertEquals(
                "No runner claimed this run within 60 s (pinned runner filter): " +
                    "every matching runner was at its concurrency limit.",
                reason,
            )
        }

    @Test
    fun `a REJECT parallel-run cap is stored`() =
        runBlocking {
            val reason = storedReasonFor(MaxParallelRunsExceededException("demo", 3))!!

            assertEquals(
                "Parallel-run cap (maxParallelRuns: 3, onMaxParallelRuns: REJECT): agent 'demo' was already " +
                    "at its limit, so this run never started.",
                reason,
            )
        }

    @Test
    fun `a full parallel-run wait queue is stored`() =
        runBlocking {
            val reason = storedReasonFor(MaxQueuedRunsExceededException("demo", 5))!!

            assertEquals(
                "Parallel-run wait queue full (maxQueuedRuns: 5): agent 'demo' already had that many runs " +
                    "waiting for a slot, so this run never started.",
                reason,
            )
        }

    @Test
    fun `a full lock-wait queue is stored, so the refusal arms no failure cooldown`() =
        runBlocking {
            val reason = storedReasonFor(MaxLockWaitersExceededException("demo", 5))!!

            assertEquals(
                "Lock wait queue full (maxParallelRuns: 5): agent 'demo' already had that many runs waiting " +
                    "for a lock, so this run never started.",
                reason,
            )
            // The stored reason keeps the row out of `cooldown.afterFailure`'s latest-failure lookup (ADR-0051):
            // a run refused before it started never ran, so it must not back the agent off.
            coVerify { mockProcessManager.setFailureReason(1, reason, null) }
        }

    @Test
    fun `a full claim queue is stored`() =
        runBlocking {
            val reason = storedReasonFor(ClaimQueueFullException(100))!!

            assertEquals(
                "Runner claim queue full (maxPendingRunnerClaims: 100): that many runs were already waiting " +
                    "to be claimed, so this run never started.",
                reason,
            )
        }

    @Test
    fun `a secret in a reason is redacted with the run's own redactor`() =
        runBlocking {
            val reason =
                storedReasonFor(
                    RunnerClaimTimeoutException(
                        60.seconds,
                        RunnerFilter.Tags(setOf("linux")),
                        "no registered runner matches those tags",
                        "runner matched s3cret-token",
                    ),
                    redactor = SecretRedactor.from(mapOf("TOKEN" to "s3cret-token"), setOf("TOKEN")),
                )

            assertEquals("No runner claimed this run within 60 s (tags [linux]): runner matched ***.", reason)
        }

    @Test
    fun `a failure that happened while the run was running stores no reason`() =
        runBlocking {
            val reason = storedReasonFor(IllegalStateException("boom"))

            assertEquals(null, reason)
            coVerify(exactly = 0) { mockProcessManager.setFailureReason(any(), any(), any()) }
        }

    @Test
    fun `a reason write that fails still leaves the run FAILED and the job released`() =
        runBlocking {
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FAILED
            coEvery { mockProcess.execute(any(), any()) } throws ClaimQueueFullException(100)
            coEvery { mockProcessManager.setFailureReason(any(), any(), any()) } throws RuntimeException("db down")

            executeAndJoin()

            // The failure path commits on the launched coroutine: retry the assertions to the
            // shared timeout rather than judge them on one attempt.
            eventually {
                coVerify { mockProcessManager.compareAndSetStatus(1, any(), ProcessStatus.FAILED) }
                verify { mockSpan.end() }
                coVerify { mockProcessManager.removeJob(1) }
                verify {
                    mockLogger.error(
                        match { it.contains("Storing the failure reason") },
                        1,
                        "db down",
                        any<Throwable>(),
                    )
                }
            }
        }

    // ========== onTerminal Callback Tests (ADR-0023) ==========

    private fun executorWithOnTerminal(
        logger: org.slf4j.Logger = mockLogger,
        onTerminal: suspend (Int, ProcessStatus) -> Unit = { _, _ -> },
    ): ProcessExecutor =
        ProcessExecutor(
            telemetryService = mockTelemetryService,
            processManager = mockProcessManager,
            runInputBytes = mockProcessManager,
            maxInputBytes = defaultMaxInputBytes,
            questionsService = mockQuestionsService,
            runMessages = mockRunMessages,
            coroutineScope = testScope,
            logger = logger,
            onTerminal = onTerminal,
        )

    /** The executor under a given per-run input cap, for the CWE-770 denial cases. */
    private fun executorWithMaxInputBytes(maxInputBytes: Long) =
        ProcessExecutor(
            telemetryService = mockTelemetryService,
            processManager = mockProcessManager,
            runInputBytes = mockProcessManager,
            maxInputBytes = maxInputBytes,
            questionsService = mockQuestionsService,
            runMessages = mockRunMessages,
            coroutineScope = testScope,
            logger = mockLogger,
        )

    @Test
    fun `execute should invoke onTerminal with the committed final status after a successful run`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FINISHED

            val seen = slot<Pair<Int, ProcessStatus>>()
            executorWithOnTerminal { id, status -> seen.captured = id to status }
                .execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            assertEquals(1 to ProcessStatus.FINISHED, seen.captured)
        }

    @Test
    fun `execute should still end span and remove job when onTerminal throws`() =
        runBlocking {
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.FINISHED
            // The hook's message goes through the run's screen like any failure sink's.
            every { mockProcess.failureReasonRedactor } returns SecretRedactor.NONE

            executorWithOnTerminal { _, _ -> throw RuntimeException("hook boom") }
                .execute(mockProcess, testContext)

            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            // Teardown must complete despite the hook failure.
            verify { mockSpan.end() }
            coVerify { mockProcessManager.removeJob(1) }
            // The committed terminal status is untouched: FINISHED was the only status write,
            // and no FAILED/KILLED override slipped in from the hook failure.
            coVerify {
                mockProcessManager.compareAndSetStatus(1, any(), ProcessStatus.FINISHED)
            }
            coVerify(exactly = 0) {
                mockProcessManager.setProcessStatus(1, ProcessStatus.FAILED)
            }
            // The log carries the screened message and the class name, never the throwable.
            verify { mockLogger.error(match { it.contains("Continuation hook") }, 1, "hook boom", "RuntimeException") }
        }

    @Test
    fun `execute should pass KILLED to onTerminal when a kill wins the CAS`() =
        runBlocking {
            // Happy path returns, but a concurrent kill has already committed KILLED, so the
            // FINISHED CAS fails. The hook must observe the actual final status, KILLED.
            coEvery { mockProcessManager.obtainProcessId(any()) } returns 1
            coEvery { mockProcess.execute(any(), any()) } just Runs
            coEvery {
                mockProcessManager.compareAndSetStatus(
                    1,
                    any(),
                    ProcessStatus.FINISHED,
                )
            } returns false
            coEvery { mockProcessManager.getProcessStatus(1) } returns ProcessStatus.KILLED

            val seen = slot<Pair<Int, ProcessStatus>>()
            executorWithOnTerminal { id, status -> seen.captured = id to status }
                .execute(mockProcess, testContext)
            testScope.coroutineContext[Job]!!
                .children
                .toList()
                .forEach { it.join() }

            assertEquals(1 to ProcessStatus.KILLED, seen.captured)
        }
}
