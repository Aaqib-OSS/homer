package homer.app.executors

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.infra.SecretRedactor
import homer.app.models.ProcessStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * Unit tests for what a run's terminal exit tells its collaborators: the order, a failure's isolation
 * from the status, and the screened class-only log line (ADR-0023, ADR-0097, ADR-0047 rule 7).
 */
class ProcessTerminalCleanupTest {
    private val processId = 7
    private val questions = mockk<QuestionExpiry>(relaxed = true)
    private val runMessages = mockk<RunMessageExpiry>(relaxed = true)
    private val statusReads = mockk<RunRecords>(relaxed = true)
    private val process = mockk<Process>(relaxed = true)

    /** This test's own logger, so the line a failed hook writes can be read back whole. */
    private val captureLogger = LoggerFactory.getLogger("homer.test.terminal-cleanup.${UUID.randomUUID()}")

    private fun cleanup(onTerminal: suspend (Int, ProcessStatus) -> Unit = { _, _ -> }) =
        ProcessTerminalCleanup(
            questions = questions,
            runMessages = runMessages,
            statusReads = statusReads,
            onTerminal = onTerminal,
            logger = captureLogger,
        )

    @AfterEach
    fun teardown() = unmockkAll()

    @Test
    fun `release expires questions, closes the inbox and fires the continuation in that order`() =
        runTest {
            val order = mutableListOf<String>()
            coEvery { questions.expireForProcess(processId) } answers { order.add("questions") }
            coEvery { runMessages.closeForProcess(processId) } answers { order.add("messages") }
            coEvery { statusReads.getProcessStatus(processId) } returns ProcessStatus.FINISHED

            cleanup(onTerminal = { id, status -> order.add("terminal:$id:$status") }).release(processId, process)

            assertEquals(listOf("questions", "messages", "terminal:$processId:FINISHED"), order)
            coVerifyOrder {
                questions.expireForProcess(processId)
                runMessages.closeForProcess(processId)
                statusReads.getProcessStatus(processId)
            }
        }

    @Test
    fun `a failing inbox close is screened, and the continuation still fires`() =
        runTest {
            val secret = "inbox-secret-${UUID.randomUUID()}"
            every { process.failureReasonRedactor } returns
                SecretRedactor.from(mapOf("TOKEN" to secret), setOf("TOKEN"))
            coEvery { runMessages.closeForProcess(processId) } throws IllegalStateException("cannot close $secret")
            coEvery { statusReads.getProcessStatus(processId) } returns ProcessStatus.FINISHED
            var terminal: ProcessStatus? = null

            val (_, lines) =
                withCapturedErrors {
                    cleanup(onTerminal = { _, status -> terminal = status }).release(processId, process)
                }

            assertEquals(ProcessStatus.FINISHED, terminal)
            coVerify { questions.expireForProcess(processId) }
            assertScreenedLine(lines, "IllegalStateException", secret = secret)
        }

    @Test
    fun `a failing continuation is caught and screened, and the release returns`() =
        runTest {
            every { process.failureReasonRedactor } returns SecretRedactor.NONE
            coEvery { statusReads.getProcessStatus(processId) } returns ProcessStatus.KILLED
            var handed: ProcessStatus? = null

            val (_, lines) =
                withCapturedErrors {
                    cleanup(
                        onTerminal = { _, status ->
                            handed = status
                            throw IllegalStateException("continuation blew up")
                        },
                    ).release(processId, process)
                }

            assertEquals(ProcessStatus.KILLED, handed)
            coVerify { runMessages.closeForProcess(processId) }
            assertScreenedLine(lines, "IllegalStateException")
        }

    /** Runs [block] with [captureLogger] capturing, returning what it wrote: a mock logger never shows a stack trace. */
    private suspend fun <T> withCapturedErrors(block: suspend () -> T): Pair<T, List<ILoggingEvent>> {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        (captureLogger as LogbackLogger).addAppender(appender)
        try {
            return block() to appender.list.filter { it.level == Level.ERROR }
        } finally {
            captureLogger.detachAppender(appender)
            appender.stop()
        }
    }

    /** One ERROR line naming the failure's class, carrying no raw throwable and no unscreened secret. */
    private fun assertScreenedLine(
        lines: List<ILoggingEvent>,
        failureClass: String,
        secret: String? = null,
    ) {
        assertEquals(1, lines.size, "the branch logs one line: ${lines.map { it.formattedMessage }}")
        val line = lines.single()
        assertTrue(failureClass in line.formattedMessage, "the line must name the failure class: ${line.formattedMessage}")
        assertEquals(null, line.throwableProxy, "the raw throwable must not be attached to the log line")
        if (secret != null) {
            assertTrue(SecretRedactor.REDACTED in line.formattedMessage, "the line must show the mask: ${line.formattedMessage}")
            assertFalse(secret in line.formattedMessage, "the line leaked the secret: ${line.formattedMessage}")
        }
    }
}
