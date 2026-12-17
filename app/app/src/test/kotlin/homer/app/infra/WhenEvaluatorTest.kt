package homer.app.infra

import homer.app.models.CommandResult
import homer.app.models.ExecLoss
import homer.app.models.When
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WhenEvaluatorTest {
    private val artifacts: Path = Files.createTempDirectory("when-eval-test")
    private val fileOperations = LocalFileOperations()

    private fun result(
        exit: Int,
        out: Path,
        err: Path,
    ) = CommandResult(exitCode = exit, stdOut = out, stdErr = err)

    @Test
    fun `null clause returns Run without invoking shell`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r = evaluator.evaluate(null, emptyMap(), 0)
            assertEquals(WhenEvaluator.Result.Run, r)
            coVerify(exactly = 0) { shell.cmd(any(), any()) }
        }

    @Test
    fun `all short-circuits on first false`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            // 3 expressions, second exits 1 → Skip after second; third never invoked.
            val exitCodes = listOf(0, 1, 0)
            var calls = 0
            coEvery {
                shell.cmd(any(), any())
            } answers {
                val out = secondArg<ExecOutput>().stdOut
                val err = secondArg<ExecOutput>().stdErr
                result(exitCodes[calls++], out, err)
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r =
                evaluator.evaluate(
                    When(When.Operator.ALL, listOf("e1", "e2", "e3")),
                    emptyMap(),
                    0,
                )

            assertTrue(r is WhenEvaluator.Result.Skip)
            assertEquals(2, calls)
            coVerify(exactly = 2) { shell.cmd(match { it.interruptGrace == null }, match { it.stdOutFilter == null }) }
        }

    @Test
    fun `all names the false expression by its one-based position`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            val exitCodes = listOf(0, 1)
            var calls = 0
            coEvery {
                shell.cmd(any(), any())
            } answers {
                result(exitCodes[calls++], secondArg<ExecOutput>().stdOut, secondArg<ExecOutput>().stdErr)
            }

            val r = WhenEvaluator(shell, artifacts, fileOperations).evaluate(When(When.Operator.ALL, listOf("e1", "e2")), emptyMap(), 0)

            assertEquals(WhenEvaluator.Result.Skip("when.all expression #2 false: e2"), r)
        }

    @Test
    fun `eval error keeps only the last 200 characters of a long stderr`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            val stderr = "a".repeat(50) + "b".repeat(200)
            coEvery {
                shell.cmd(any(), any())
            } answers {
                val err = secondArg<ExecOutput>().stdErr
                err.writeText(stderr)
                result(2, secondArg<ExecOutput>().stdOut, err)
            }

            val r = WhenEvaluator(shell, artifacts, fileOperations).evaluate(When(When.Operator.ALL, listOf("e1")), emptyMap(), 0)

            assertTrue(r is WhenEvaluator.Result.EvalError)
            assertEquals("b".repeat(200), r.stderrSummary)
        }

    @Test
    fun `an stderr file past the summary cap reads as an empty summary`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            coEvery {
                shell.cmd(any(), any())
            } answers {
                val err = secondArg<ExecOutput>().stdErr
                err.writeText("s".repeat(64 * 1024 + 1))
                result(2, secondArg<ExecOutput>().stdOut, err)
            }

            val r = WhenEvaluator(shell, artifacts, fileOperations).evaluate(When(When.Operator.ALL, listOf("e1")), emptyMap(), 0)

            assertTrue(r is WhenEvaluator.Result.EvalError)
            assertEquals("", r.stderrSummary)
        }

    @Test
    fun `an stderr file exactly at the summary cap is not refused, and keeps its own tail`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            coEvery {
                shell.cmd(any(), any())
            } answers {
                val err = secondArg<ExecOutput>().stdErr
                err.writeText("x".repeat(64 * 1024))
                result(2, secondArg<ExecOutput>().stdOut, err)
            }

            val r = WhenEvaluator(shell, artifacts, fileOperations).evaluate(When(When.Operator.ALL, listOf("e1")), emptyMap(), 0)

            assertTrue(r is WhenEvaluator.Result.EvalError)
            assertEquals("x".repeat(200), r.stderrSummary)
        }

    @Test
    fun `a symlinked stderr reads as an empty summary, never its target`() =
        runTest {
            val target = Files.createTempFile("when-eval-target", ".txt")
            Files.writeString(target, "syntax error from the link target")
            val shell = mockk<ShellExecutor>()
            coEvery {
                shell.cmd(any(), any())
            } answers {
                val err = secondArg<ExecOutput>().stdErr
                Files.deleteIfExists(err)
                Files.createSymbolicLink(err, target)
                result(2, secondArg<ExecOutput>().stdOut, err)
            }

            val r = WhenEvaluator(shell, artifacts, fileOperations).evaluate(When(When.Operator.ALL, listOf("e1")), emptyMap(), 0)

            assertTrue(r is WhenEvaluator.Result.EvalError)
            assertEquals("", r.stderrSummary)
        }

    @Test
    fun `any short-circuits on first true`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            val exitCodes = listOf(1, 0, 1)
            var calls = 0
            coEvery {
                shell.cmd(any(), any())
            } answers {
                val out = secondArg<ExecOutput>().stdOut
                val err = secondArg<ExecOutput>().stdErr
                result(exitCodes[calls++], out, err)
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r =
                evaluator.evaluate(
                    When(When.Operator.ANY, listOf("e1", "e2", "e3")),
                    emptyMap(),
                    0,
                )

            assertEquals(WhenEvaluator.Result.Run, r)
            assertEquals(2, calls)
        }

    @Test
    fun `all returns Run when every expression true`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            coEvery {
                shell.cmd(any(), any())
            } answers {
                result(0, secondArg<ExecOutput>().stdOut, secondArg<ExecOutput>().stdErr)
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r =
                evaluator.evaluate(
                    When(When.Operator.ALL, listOf("e1", "e2")),
                    emptyMap(),
                    1,
                )
            assertEquals(WhenEvaluator.Result.Run, r)
        }

    @Test
    fun `any returns Skip when no expression true`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            coEvery {
                shell.cmd(any(), any())
            } answers {
                result(1, secondArg<ExecOutput>().stdOut, secondArg<ExecOutput>().stdErr)
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r =
                evaluator.evaluate(
                    When(When.Operator.ANY, listOf("e1", "e2")),
                    emptyMap(),
                    1,
                )
            assertTrue(r is WhenEvaluator.Result.Skip)
        }

    @Test
    fun `eval error (exit 2) returns EvalError not Skip`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            coEvery {
                shell.cmd(any(), any())
            } answers {
                val err = secondArg<ExecOutput>().stdErr
                err.writeText("bash: e1: syntax error")
                result(2, secondArg<ExecOutput>().stdOut, err)
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r =
                evaluator.evaluate(
                    When(When.Operator.ALL, listOf("e1", "e2")),
                    emptyMap(),
                    0,
                )

            assertTrue(r is WhenEvaluator.Result.EvalError)
            assertEquals("e1", r.expression)
            assertEquals(2, r.exitCode)
            assertTrue(r.stderrSummary.contains("syntax error"))
        }

    @Test
    fun `shell timeout returns EvalError when the coroutine is still active`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            coEvery { shell.cmd(any(), any()) } throws
                CancellationException("Timeout reached. 5s.")

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r =
                evaluator.evaluate(
                    When(When.Operator.ALL, listOf("e1")),
                    emptyMap(),
                    0,
                )

            assertTrue(r is WhenEvaluator.Result.EvalError, "expected EvalError, got: $r")
            assertEquals("e1", r.expression)
            assertEquals(-1, r.exitCode)
            assertTrue(
                r.stderrSummary.contains("timed out"),
                "expected timeout summary, got: ${r.stderrSummary}",
            )
        }

    @Test
    fun `shell timeout short-circuits later expressions`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            coEvery { shell.cmd(any(), any()) } throws
                CancellationException("Timeout reached. 5s.")

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            val r =
                evaluator.evaluate(
                    When(When.Operator.ALL, listOf("e1", "e2", "e3")),
                    emptyMap(),
                    0,
                )

            assertTrue(r is WhenEvaluator.Result.EvalError)
            coVerify(exactly = 1) { shell.cmd(any(), any()) }
        }

    @Test
    fun `a genuine caller cancellation propagates instead of becoming EvalError`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            lateinit var job: Job
            var caught: Throwable? = null
            coEvery { shell.cmd(any(), any()) } coAnswers {
                // The run is being killed: the caller's coroutine is no longer active.
                job.cancel()
                throw CancellationException("Command cancelled while waiting for completion")
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            job =
                launch {
                    try {
                        evaluator.evaluate(When(When.Operator.ALL, listOf("e1")), emptyMap(), 0)
                    } catch (e: Throwable) {
                        caught = e
                    }
                }
            job.join()

            assertTrue(
                caught is CancellationException,
                "expected the CancellationException to propagate, got: $caught",
            )
        }

    @Test
    fun `env is passed through unchanged`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            val request = slot<ExecRequest>()
            coEvery {
                shell.cmd(capture(request), any())
            } answers {
                result(0, secondArg<ExecOutput>().stdOut, secondArg<ExecOutput>().stdErr)
            }

            val env = mapOf("FOO" to "bar", "BAZ" to "qux")
            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            evaluator.evaluate(When(When.Operator.ALL, listOf("e")), env, 0)

            assertEquals(env, request.captured.env)
        }

    @Test
    fun `artifacts paths follow when_idx_i naming`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            val outputs = mutableListOf<ExecOutput>()
            coEvery {
                shell.cmd(any(), capture(outputs))
            } answers {
                result(0, secondArg<ExecOutput>().stdOut, secondArg<ExecOutput>().stdErr)
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations)
            evaluator.evaluate(When(When.Operator.ALL, listOf("a", "b")), emptyMap(), 3)

            assertEquals(artifacts.resolve("when_3_0.out"), outputs[0].stdOut)
            assertEquals(artifacts.resolve("when_3_0.err"), outputs[0].stdErr)
            assertEquals(artifacts.resolve("when_3_1.out"), outputs[1].stdOut)
            assertEquals(artifacts.resolve("when_3_1.err"), outputs[1].stdErr)
        }

    @Test
    fun `the predicate's exec reports a lost channel to the sink the caller handed the evaluator`() =
        runTest {
            val shell = mockk<ShellExecutor>()
            val recorded = mutableListOf<ExecLoss>()
            val sink = ExecLossSink { recorded += it }
            coEvery { shell.cmd(any(), any()) } answers {
                secondArg<ExecOutput>().execLoss.record(lostExecLoss())
                result(2, secondArg<ExecOutput>().stdOut, secondArg<ExecOutput>().stdErr)
            }

            val evaluator = WhenEvaluator(shell, artifacts, fileOperations, execLoss = sink)
            val r = evaluator.evaluate(When(When.Operator.ALL, listOf("e")), emptyMap(), 0)

            assertTrue(r is WhenEvaluator.Result.EvalError)
            assertEquals(1, recorded.size)
        }
}

/** A loss like the runner's own, only for asserting the sink wiring. */
private fun lostExecLoss() = ExecLoss(kind = "no_status_close")
