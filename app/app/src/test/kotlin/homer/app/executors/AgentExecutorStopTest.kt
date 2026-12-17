package homer.app.executors

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.EnvConstants
import homer.app.config.ExecutionConfig
import homer.app.exceptions.CommandExecutionException
import homer.app.exceptions.OutputCapExceededException
import homer.app.fixtures.TestFixtures
import homer.app.infra.ExecOutput
import homer.app.infra.SecretRedactor
import homer.app.models.Agent
import homer.app.models.Command
import homer.app.models.CostSource
import homer.app.models.LlmAccounting
import homer.app.models.OnTimeout
import homer.app.models.RunStop
import homer.app.models.StopReason
import homer.app.models.StopStepsOutcome
import homer.app.models.When
import homer.app.runners.RunDeadline
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import ch.qos.logback.classic.Logger as LogbackLogger

/** Where the deadline tests' clock starts, in epoch seconds. */
private const val NOW = 1_800_000_000L

/** [AgentExecutor] tests for graceful stop and run deadlines (ADR-0108). */
class AgentExecutorStopTest : AgentExecutorTestBase() {
    /** The deadline tests' clock in epoch milliseconds: it stands at [NOW] until a step moves it. */
    private val clockMs = AtomicLong(NOW * 1_000)

    /** An executor of [agent] that reads the run deadline off [clockMs]. */
    private fun clockedExecutor(agent: Agent) = executor(agent, config = ExecutionConfig(nowMs = clockMs::get))

    /** Moves [clockMs] to [epochSec], as a step that runs that long would. */
    private fun outliveUntil(epochSec: Long) = clockMs.set(epochSec * 1_000)

    /** One step that times out into a graceful stop, plus the given `onStop:` steps. */
    private fun stoppableAgent(onStop: List<Command> = emptyList()) =
        Agent(
            name = "stoppable",
            commands =
                listOf(
                    Command.Cmd(cmd = listOf("run"), label = "Run tests", timeout = 60, onTimeout = OnTimeout.STOP),
                ),
            onStop = onStop,
        )

    private fun saveReport() = Command.Cmd(cmd = listOf("save"), label = "Save report", timeout = 30)

    @Test
    fun `a step that times out with onTimeout stop runs the onStop steps and records the stop`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                if (contexts.size == 1) throw CancellationException("Timeout reached. 60s.")
                // The stop step runs a second, so its `end` lands after the stop record's `at`.
                outliveUntil(NOW + 1)
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            // The timed-out step, then the one stop step — and no third regular step.
            assertEquals(listOf(false, true), contexts.map { it.onStop })
            assertEquals(30.seconds, contexts[1].interruptGrace)
            assertEquals(
                RunStop(
                    reason = StopReason.STEP_TIMEOUT,
                    stepIndex = 0,
                    stepLabel = "Run tests",
                    at = NOW,
                    stopSteps = StopStepsOutcome.FINISHED,
                ),
                stops.single(),
            )
            assertEquals("step_timeout", executionInfos.first().stoppedBy)
            assertTrue(executionInfos.last().onStop)
            assertEquals(null, executionInfos.last().stoppedBy)
            // The stop is stamped when it was detected, not after the stop steps ran: the
            // record's timeline must not place them before the stop itself.
            assertEquals(NOW + 1, executionInfos.last().end, "stop.at must be read before the stop steps run")
            // The stop phase's first step sets the current command as any phase's first step does.
            coVerify { mockProcessManager.setCurrentCommand(testProcessId, "Save report", any()) }
        }

    @Test
    fun `a stop step records the index it is numbered by, after the agent's commands`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            coEvery { mockExecutor.execute(any(), any(), any()) } coAnswers {
                if (secondArg<ExecutionContext>().onStop) {
                    TestFixtures.mockCommandResult(exitCode = 0)
                } else {
                    throw CancellationException("Timeout reached. 60s.")
                }
            }

            assertThrows<CancellationException> { executor(agent).execute() }

            // The agent's one command is 0, its stop step 1: the streams' `cmd` names those
            // indices, not the rows' positions.
            assertEquals(listOf(0, 1), executionInfos.map { it.commandIndex })
        }

    @Test
    fun `a when-skipped stop step records a skip row carrying onStop and its index`() =
        runTest {
            // The regular step times out into the stop phase; the stop step's own `when:` predicate
            // evaluates false, so it is skipped — its row still names the stop step's index and onStop.
            val agent =
                stoppableAgent(
                    listOf(saveReport().copy(whenClause = When(When.Operator.ALL, listOf("false-expr")))),
                )
            coEvery { mockExecutor.execute(any(), any(), any()) } coAnswers {
                throw CancellationException("Timeout reached. 60s.")
            }
            coEvery { mockShell.cmd(any(), any()) } answers {
                TestFixtures.mockCommandResult(
                    exitCode = 1,
                    stdOut = secondArg<ExecOutput>().stdOut,
                    stdErr = secondArg<ExecOutput>().stdErr,
                )
            }

            assertThrows<CancellationException> { executor(agent).execute() }

            val skippedStop = executionInfos.last()
            assertTrue(skippedStop.skipped)
            assertTrue(skippedStop.onStop)
            // The agent's one command is 0, its stop step 1.
            assertEquals(1, skippedStop.commandIndex)
            assertTrue(
                skippedStop.errMsg!!.contains("when.all"),
                "expected the skip reason to reach the row, got: ${skippedStop.errMsg}",
            )
        }

    @Test
    fun `the stop steps receive the HMR_STOP context and no other step does`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            coEvery { mockExecutor.execute(any(), any(), any()) } coAnswers {
                if (secondArg<ExecutionContext>().onStop) {
                    TestFixtures.mockCommandResult(exitCode = 0)
                } else {
                    throw CancellationException("Timeout reached. 60s.")
                }
            }

            assertThrows<CancellationException> { executor(agent).execute() }

            verify(exactly = 1) {
                mockWorkspace.appendToEnv(
                    match {
                        it[EnvConstants.STOP_REASON] == "step_timeout" &&
                            it[EnvConstants.STOP_STEP_INDEX] == "0" &&
                            it[EnvConstants.STOP_STEP_LABEL] == "Run tests" &&
                            !it.containsKey(EnvConstants.STOP_DEADLINE)
                    },
                )
            }
        }

    @Test
    fun `an interrupted LLM step still records the accounting its executor left behind`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            val accounting = LlmAccounting(sessionId = "s1", costUsd = 0.2, source = CostSource.CLI)
            coEvery { mockExecutor.execute(any(), any(), any()) } coAnswers {
                val context = secondArg<ExecutionContext>()
                if (context.onStop) {
                    TestFixtures.mockCommandResult(exitCode = 0)
                } else {
                    context.facts.interruptedAccounting = accounting
                    context.facts.cliSessionId = "s1"
                    throw CancellationException("Timeout reached. 60s.")
                }
            }
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs

            assertThrows<CancellationException> { executor(agent).execute() }

            assertEquals(accounting, executionInfos.first().llmAccounting)
            // The interrupted step's CLI session id rides to the stop steps as HMR_STOP_SESSION_ID.
            verify {
                mockWorkspace.appendToEnv(match { it[EnvConstants.STOP_SESSION_ID] == "s1" })
            }
        }

    @Test
    fun `the first failing stop step ends the rest and records the stop as failed`() =
        runTest {
            val agent =
                stoppableAgent(
                    listOf(
                        Command.Cmd(cmd = listOf("a"), label = "First stop step", timeout = 30),
                        Command.Cmd(cmd = listOf("b"), label = "Second stop step", timeout = 30),
                    ),
                )
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                when (contexts.size) {
                    1 -> throw CancellationException("Timeout reached. 60s.")
                    2 -> throw CommandExecutionException(message = "Execution failed", exitCode = 1, command = "a")
                    else -> TestFixtures.mockCommandResult(exitCode = 0)
                }
            }

            assertThrows<CancellationException> { executor(agent).execute() }

            // The interrupted step and the first stop step; the second stop step never ran.
            assertEquals(listOf(false, true), contexts.map { it.onStop })
            assertEquals(StopStepsOutcome.FAILED, stops.single().stopSteps)
        }

    @Test
    fun `a failing stop step is logged with its secret masked`() =
        runTest {
            val secret = "stop-secret-${UUID.randomUUID()}"
            val workspace =
                TestFixtures.mockWorkspace(
                    TestFixtures.mockWorkspaceConfig(
                        env = mapOf("SECRET_IN" to secret),
                        secretEnvNames = setOf("SECRET_IN"),
                    ),
                )
            coEvery { mockExecutor.execute(any(), any(), any()) } coAnswers {
                if (secondArg<ExecutionContext>().onStop) {
                    throw CommandExecutionException(message = "stop step failed with $secret", exitCode = 1, command = "save")
                }
                throw CancellationException("Timeout reached. 60s.")
            }
            val logback = LoggerFactory.getLogger(AgentExecutor::class.java) as LogbackLogger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logback.addAppender(appender)
            try {
                assertThrows<CancellationException> { executor(stoppableAgent(listOf(saveReport())), workspace = workspace).execute() }

                val line = appender.list.single { "stop step" in it.formattedMessage }
                assertTrue(SecretRedactor.REDACTED in line.formattedMessage, "the log must show the mask: ${line.formattedMessage}")
                assertTrue(secret !in line.formattedMessage, "the stop-step log line leaked the secret: ${line.formattedMessage}")
            } finally {
                logback.detachAppender(appender)
                appender.stop()
            }
        }

    @Test
    fun `an agent with no onStop steps records the stop with no stop steps`() =
        runTest {
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs
            coEvery { mockExecutor.execute(any(), any(), any()) } throws CancellationException("Timeout reached. 60s.")

            assertThrows<CancellationException> { executor(stoppableAgent()).execute() }

            assertEquals(StopStepsOutcome.NONE, stops.single().stopSteps)
            assertEquals(StopReason.STEP_TIMEOUT, stops.single().reason)
        }

    @Test
    fun `an output-cap trip on an onTimeout stop step is an ordinary failure, not a stop`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                throw OutputCapExceededException("Output exceeded the cap")
            }

            assertThrows<OutputCapExceededException> { executor(agent).execute() }

            // The cap is an ordinary failure even on a step declaring `onTimeout: stop`: the step
            // ran, no stop step followed it and no stop was recorded.
            assertEquals(listOf(false), contexts.map { it.onStop })
            coVerify(exactly = 0) { mockProcessManager.setStop(any(), any()) }
            verify(exactly = 0) { mockWorkspace.appendToEnv(match { it.containsKey(EnvConstants.STOP_REASON) }) }
        }

    @Test
    fun `a timeout of a step that did not opt in stops nothing and records no stop`() =
        runTest {
            val agent =
                Agent(
                    name = "plain",
                    commands = listOf(Command.Cmd(cmd = listOf("run"), label = "Run tests", timeout = 60)),
                    onStop = listOf(saveReport()),
                )
            coEvery { mockExecutor.execute(any(), any(), any()) } throws CancellationException("Timeout reached. 60s.")

            assertThrows<CancellationException> { executor(agent).execute() }

            coVerify(exactly = 1) { mockExecutor.execute(any(), any(), any()) }
            coVerify(exactly = 0) { mockProcessManager.setStop(any(), any()) }
            // The stop context is not leaked into a run that never stopped.
            verify(exactly = 0) { mockWorkspace.appendToEnv(match { it.containsKey(EnvConstants.STOP_REASON) }) }
        }

    @Test
    fun `an ordinary step failure records no stop`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            coEvery { mockExecutor.execute(any(), any(), any()) } throws
                CommandExecutionException(message = "Execution failed", exitCode = 1, command = "run")

            assertThrows<CommandExecutionException> { executor(agent).execute() }

            coVerify(exactly = 1) { mockExecutor.execute(any(), any(), any()) }
            coVerify(exactly = 0) { mockProcessManager.setStop(any(), any()) }
        }

    @Test
    fun `a soft run deadline stops the run and names run_deadline`() =
        runTest {
            val soft = NOW + 1
            val hard = soft + 3600
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = soft, hardEpochSec = hard)
            val agent = stoppableAgent(listOf(saveReport()))
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                if (contexts.size == 1) {
                    outliveUntil(soft)
                    throw CancellationException("Timeout reached. 1s.")
                }
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            assertEquals(StopReason.RUN_DEADLINE, stops.single().reason)
            assertEquals(0, stops.single().stepIndex)
            verify {
                mockWorkspace.appendToEnv(
                    match {
                        it[EnvConstants.STOP_REASON] == "run_deadline" && it[EnvConstants.STOP_DEADLINE] == hard.toString()
                    },
                )
            }
        }

    @Test
    fun `a stop between steps names the step that completed after the deadline passed`() =
        runTest {
            val soft = NOW + 1
            val hard = soft + 3600
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = soft, hardEpochSec = hard)
            val agent =
                Agent(
                    name = "stoppable",
                    commands =
                        listOf(
                            Command.Cmd(cmd = listOf("run"), label = "Run tests", timeout = 60),
                            Command.Cmd(cmd = listOf("next"), label = "Next step", timeout = 60),
                        ),
                    onStop = listOf(saveReport()),
                )
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                // The executor caps the step's timeout but does not wrap it in withTimeout, so a
                // command can finish after the cap has passed.
                if (contexts.size == 1) outliveUntil(soft)
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            // The stop names the step whose turn came last — the one that ran to success, not the
            // one the deadline pre-empted — and its own row was never interrupted.
            assertEquals(StopReason.RUN_DEADLINE, stops.single().reason)
            assertEquals(0, stops.single().stepIndex)
            assertEquals("Run tests", stops.single().stepLabel)
            assertEquals(false, executionInfos.first().skipped)
            assertEquals(null, executionInfos.first().stoppedBy)
            verify {
                mockWorkspace.appendToEnv(
                    match {
                        it[EnvConstants.STOP_STEP_INDEX] == "0" && it[EnvConstants.STOP_STEP_LABEL] == "Run tests"
                    },
                )
            }
        }

    @Test
    fun `a stop between steps names a when-skipped step too, and its row carries no stoppedBy`() =
        runTest {
            val soft = NOW + 1
            val hard = soft + 3600
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = soft, hardEpochSec = hard)
            val agent =
                Agent(
                    name = "stoppable",
                    commands =
                        listOf(
                            Command.Cmd(
                                cmd = listOf("run"),
                                label = "Run tests",
                                timeout = 60,
                                whenClause = When(When.Operator.ALL, listOf("false-expr")),
                            ),
                            Command.Cmd(cmd = listOf("next"), label = "Next step", timeout = 60),
                        ),
                    onStop = listOf(saveReport()),
                )
            // The `when:` predicate evaluates false through the shell — and the evaluation itself
            // outlives the soft deadline, which is read again before the next step starts.
            coEvery { mockShell.cmd(any(), any()) } answers {
                outliveUntil(soft)
                TestFixtures.mockCommandResult(
                    exitCode = 1,
                    stdOut = secondArg<ExecOutput>().stdOut,
                    stdErr = secondArg<ExecOutput>().stdErr,
                )
            }
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            // The record names the step whose turn came last — the one `when:` skipped. It never
            // started, so its row is a plain skip and carries no stoppedBy; the next step never ran.
            assertEquals(StopReason.RUN_DEADLINE, stops.single().reason)
            assertEquals(0, stops.single().stepIndex)
            assertEquals("Run tests", stops.single().stepLabel)
            assertEquals(true, executionInfos.first().skipped)
            assertEquals(null, executionInfos.first().stoppedBy)
            verify {
                mockWorkspace.appendToEnv(
                    match {
                        it[EnvConstants.STOP_STEP_INDEX] == "0" && it[EnvConstants.STOP_STEP_LABEL] == "Run tests"
                    },
                )
            }
            coVerify(exactly = 1) { mockExecutor.execute(any(), any(), any()) }
        }

    @Test
    fun `a soft run deadline that passes before the first step starts no stop phase`() =
        runTest {
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = NOW - 1, hardEpochSec = Long.MAX_VALUE)
            val agent = stoppableAgent(listOf(saveReport()))

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            // Nothing was interrupted, so there is nothing to stop: no command ran and no stop was recorded.
            coVerify(exactly = 0) { mockExecutor.execute(any(), any(), any()) }
            coVerify(exactly = 0) { mockProcessManager.setStop(any(), any()) }
        }

    @Test
    fun `a stop step's timeout is capped ten seconds under the hard deadline`() =
        runTest {
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = NOW + 250, hardEpochSec = NOW + 300)
            // A declared timeout well past the hard deadline, so only the cap can produce the value seen.
            val agent = stoppableAgent(listOf(Command.Cmd(cmd = listOf("save"), label = "Save report", timeout = 600)))
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                if (contexts.size == 1) throw CancellationException("Timeout reached. 60s.")
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            // The hard deadline is the backend's hard kill, so the stop step must finish ten
            // seconds before it: 300 s away, less the margin.
            assertEquals(290L, contexts[1].timeoutOverrideSeconds)
        }

    @Test
    fun `a stop step's timeout is capped at 300 seconds even with no near deadline`() =
        runTest {
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = NOW + 3600, hardEpochSec = NOW + 7200)
            // A declared timeout well past the 300 s cap, so only the cap can produce the value seen.
            val agent = stoppableAgent(listOf(Command.Cmd(cmd = listOf("save"), label = "Save report", timeout = 600)))
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                if (contexts.size == 1) throw CancellationException("Timeout reached. 60s.")
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            // Neither the soft nor the hard deadline binds here: the stop step's own 300 s cap does.
            assertEquals(300L, contexts[1].timeoutOverrideSeconds)
        }

    @Test
    fun `a stop step's timeout is capped at 300 seconds when the run has no deadline at all`() =
        runTest {
            // No `runDeadline` stub: the base's default is null, so no deadline remainder exists and
            // the stop step's own 300 s cap is the only bound — it applies with or without a deadline.
            val agent = stoppableAgent(listOf(Command.Cmd(cmd = listOf("save"), label = "Save report", timeout = 600)))
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                if (contexts.size == 1) throw CancellationException("Timeout reached. 60s.")
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            assertThrows<CancellationException> { clockedExecutor(agent).execute() }

            assertEquals(300L, contexts[1].timeoutOverrideSeconds)
        }

    @Test
    fun `a regular step's timeout is capped at the soft run deadline and still granted the interrupt grace`() =
        runTest {
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = NOW + 30, hardEpochSec = NOW + 7230)
            // No onTimeout: stop — only the published deadline puts a grace on a plain step.
            val agent = Agent(name = "stoppable", commands = listOf(Command.Cmd(cmd = listOf("run"), label = "Run tests", timeout = 60)))
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            clockedExecutor(agent).execute()

            assertEquals(30L, contexts.single().timeoutOverrideSeconds, "the declared 60 s is cut at the soft deadline")
            assertEquals(
                30.seconds,
                contexts.single().interruptGrace,
                "a step under a published deadline runs under a grace without opting in",
            )
        }

    @Test
    fun `a regular step's timeout is capped ten seconds under the hard deadline`() =
        runTest {
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = NOW + 3600, hardEpochSec = NOW + 40)
            val agent = Agent(name = "stoppable", commands = listOf(Command.Cmd(cmd = listOf("run"), label = "Run tests", timeout = 60)))
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            clockedExecutor(agent).execute()

            assertEquals(30L, contexts.single().timeoutOverrideSeconds, "the declared 60 s is cut ten seconds under the hard deadline")
        }

    @Test
    fun `a deadline remainder under a second is floored at one second`() =
        runTest {
            // hard - 10 is where the clock stands, so the raw cap is 0.
            every { mockSession.runDeadline } returns RunDeadline(softEpochSec = NOW + 3600, hardEpochSec = NOW + 10)
            val agent = Agent(name = "stoppable", commands = listOf(Command.Cmd(cmd = listOf("run"), label = "Run tests", timeout = 60)))
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            clockedExecutor(agent).execute()

            val capped = contexts.single().timeoutOverrideSeconds!!
            assertEquals(1L, capped, "a sub-second remainder must be floored at one second, not pass a zero timeout")
        }

    @Test
    fun `a stop step that times out ends the stop without a second stop sequence`() =
        runTest {
            val agent =
                stoppableAgent(
                    listOf(
                        Command.Cmd(cmd = listOf("a"), label = "First stop step", timeout = 30),
                        Command.Cmd(cmd = listOf("b"), label = "Second stop step", timeout = 30),
                    ),
                )
            val contexts = mutableListOf<ExecutionContext>()
            coEvery { mockExecutor.execute(any(), capture(contexts), any()) } coAnswers {
                // The interrupted step and the first stop step both time out; the second stop step
                // must never start, and the timeout of a stop step is not a second stop trigger.
                if (contexts.size <= 2) throw CancellationException("Timeout reached. 30s.")
                TestFixtures.mockCommandResult(exitCode = 0)
            }
            val stops = mutableListOf<RunStop>()
            coEvery { mockProcessManager.setStop(any(), capture(stops)) } just Runs

            assertThrows<CancellationException> { executor(agent).execute() }

            assertEquals(listOf(false, true), contexts.map { it.onStop })
            assertEquals(StopStepsOutcome.FAILED, stops.single().stopSteps)
            coVerify(exactly = 1) { mockProcessManager.setStop(any(), any()) }
        }

    @Test
    fun `a kill during the run runs no stop steps`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            val started = CompletableDeferred<Unit>()
            coEvery { mockExecutor.execute(any(), any(), any()) } coAnswers {
                started.complete(Unit)
                delay(Long.MAX_VALUE)
                TestFixtures.mockCommandResult(exitCode = 0)
            }

            val job = launch { runCatching { executor(agent).execute() } }
            started.await()
            job.cancelAndJoin()

            // A kill is not a stop: the interrupted step's CancellationException reaches the catch
            // with the run's own job already cancelled, so no stop phase runs.
            coVerify(exactly = 0) { mockProcessManager.setStop(any(), any()) }
            coVerify(exactly = 1) { mockExecutor.execute(any(), any(), any()) }
        }

    @Test
    fun `a kill during the stop steps leaves no stop record`() =
        runTest {
            val agent = stoppableAgent(listOf(saveReport()))
            val inStopStep = CompletableDeferred<Unit>()
            coEvery { mockExecutor.execute(any(), any(), any()) } coAnswers {
                if (secondArg<ExecutionContext>().onStop) {
                    inStopStep.complete(Unit)
                    delay(Long.MAX_VALUE)
                    TestFixtures.mockCommandResult(exitCode = 0)
                }
                throw CancellationException("Timeout reached. 60s.")
            }

            val job = launch { runCatching { executor(agent).execute() } }
            inStopStep.await()
            job.cancelAndJoin()

            // The stop phase was left by the kill, so the run records nothing about a stop it
            // never finished — same as any other kill.
            coVerify(exactly = 0) { mockProcessManager.setStop(any(), any()) }
        }
}
