package homer.app.runners.kubernetes

import homer.app.exceptions.CommandExecutionException
import homer.app.exceptions.OutputCapExceededException
import homer.app.exceptions.PodFailedDuringExecutionException
import homer.app.fixtures.waitUnfinished
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.OutputLineFilter
import homer.app.models.PodTermination
import homer.app.runners.RemoteShell
import io.kubernetes.client.openapi.ApiException
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.openapi.models.CoreV1Event
import io.kubernetes.client.openapi.models.CoreV1EventList
import io.kubernetes.client.openapi.models.V1ContainerState
import io.kubernetes.client.openapi.models.V1ContainerStateTerminated
import io.kubernetes.client.openapi.models.V1ContainerStatus
import io.kubernetes.client.openapi.models.V1Pod
import io.kubernetes.client.openapi.models.V1PodStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val RUN_LIMIT_SECONDS = 86_400L

class KubernetesShellExecutorTest {
    @Test
    fun `cmd launches the command through the sourced env file and returns exit code`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = mockk<CoreV1Api>(relaxed = true)
        var capturedArgv: List<String> = emptyList()
        val proc = fakeProcess(stdout = "hello\n", stderr = "", exit = 0)
        val client =
            envFileExecsAnswered { _, _, argv, _ ->
                capturedArgv = argv
                proc
            }

        val executor = shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)
        val result =
            executor.cmd(
                ExecRequest(command = listOf("echo", "hello"), timeout = 10.seconds, env = mapOf("FOO" to "bar")),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )

        assertEquals(0, result.exitCode)
        assertEquals(listOf("sh", "-c", ". \"\$0\" && exec \"\$@\""), capturedArgv.take(3))
        assertTrue(capturedArgv[3].matches(ENV_FILE), "the launcher's \$0 is the env file: $capturedArgv")
        assertEquals(listOf("echo", "hello"), capturedArgv.drop(4))
    }

    @Test
    fun `cmd pumps stdout and stderr to files`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = mockk<CoreV1Api>(relaxed = true)
        val proc = fakeProcess(stdout = "hi\n", stderr = "warn\n", exit = 0)
        val client = KubernetesExecClient { _, _, _, _ -> proc }
        val executor = shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        val out = tmp.resolve("out")
        val err = tmp.resolve("err")
        executor.cmd(ExecRequest(command = listOf("echo"), timeout = 10.seconds), ExecOutput(stdOut = out, stdErr = err))

        assertEquals("hi\n", out.readText())
        assertEquals("warn\n", err.readText())
    }

    @Test
    fun `stdOutFilter drops stdout lines and leaves stderr alone`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = mockk<CoreV1Api>(relaxed = true)
        val proc = fakeProcess(stdout = "keep 1\ndrop me\nkeep 2\n", stderr = "drop err\n", exit = 0)
        val client = KubernetesExecClient { _, _, _, _ -> proc }
        val executor = shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        val out = tmp.resolve("out")
        val err = tmp.resolve("err")
        executor.cmd(
            ExecRequest(command = listOf("claude"), timeout = 10.seconds),
            ExecOutput(
                stdOut = out,
                stdErr = err,
                stdOutFilter = OutputLineFilter { !it.contains("drop") },
            ),
        )

        assertEquals("keep 1\nkeep 2\n", out.readText())
        assertEquals("drop err\n", err.readText())
    }

    @Test
    fun `cmd kills pod processes and appends TTL message on timeout`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = mockk<CoreV1Api>(relaxed = true)
        val neverFinishes =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
                every { exitValue() } returns 137
                every { destroyForcibly() } returns this
            }
        val killProc = fakeProcess(stdout = "", stderr = "", exit = 0)
        var calls = 0
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                calls++
                if (argv.take(3) == listOf("sh", "-c", "kill -KILL -1")) killProc else neverFinishes
            }

        val executor = shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)
        val err = tmp.resolve("err")
        // Timeout must propagate so callers fail fast.
        var thrown: Throwable? = null
        try {
            executor.cmd(
                ExecRequest(command = listOf("sleep", "1000"), timeout = 1.seconds),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = err),
            )
        } catch (e: Throwable) {
            thrown = e
        }

        assert(thrown is kotlinx.coroutines.CancellationException) {
            "expected CancellationException, got $thrown"
        }
        val errText = err.readText()
        assert(errText.contains("[HOMER] Command killed due to TTL timeout")) { "expected TTL marker in: $errText" }
        assertEquals(2, calls)
    }

    @Test
    fun `cmd raises PodFailedDuringExecutionException when exit code unavailable`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = mockk<CoreV1Api>(relaxed = true)
        every { api.readNamespacedPodStatus(any(), any()) } returns
            mockk(relaxed = true) {
                every { execute() } returns
                    io.kubernetes.client.openapi.models
                        .V1Pod()
            }
        every { api.listNamespacedEvent(any()) } returns
            mockk(relaxed = true) {
                every { fieldSelector(any()) } returns this
                every { execute() } returns
                    io.kubernetes.client.openapi.models
                        .CoreV1EventList()
            }
        val proc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws IllegalThreadStateException("channel closed")
            }
        val client = KubernetesExecClient { _, _, _, _ -> proc }

        val executor = shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        assertThrows<PodFailedDuringExecutionException> {
            executor.cmd(
                ExecRequest(command = listOf("true"), timeout = 10.seconds),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        }
        verify { api.readNamespacedPodStatus(any(), any()) }
    }

    @Test
    fun `cmd should throw OutputCapExceededException when stdout exceeds maxOutputBytes (audit P1 #17)`(
        @TempDir tmp: Path,
    ) = runTest {
        val stdOut = tmp.resolve("cmd_0.out")
        val stdErr = tmp.resolve("cmd_0.err")
        val cap = 1024L

        val neverFinishes =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                // On each waitFor call, write past the cap into stdOut so the
                // cap check fires deterministically on the very next check.
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    stdOut.toFile().writeBytes(ByteArray((cap * 2).toInt()) { 'A'.code.toByte() })
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
            }
        val killProc = fakeProcess(stdout = "", stderr = "", exit = 0)
        var calls = 0
        val api = mockk<CoreV1Api>(relaxed = true)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                calls++
                if (argv.take(3) == listOf("sh", "-c", "kill -KILL -1")) killProc else neverFinishes
            }

        val executor = shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS, maxOutputBytes = cap)

        assertFailsWith<OutputCapExceededException> {
            executor.cmd(
                ExecRequest(command = listOf("does-not-matter"), timeout = 5.seconds),
                ExecOutput(stdOut = stdOut, stdErr = stdErr),
            )
        }

        val stderrContent = stdErr.toFile().readText()
        assertTrue(
            stderrContent.contains("[HOMER] Output cap exceeded"),
            "expected stderr to contain '[HOMER] Output cap exceeded' marker; got: $stderrContent",
        )
    }

    @Test
    fun `the cap marker survives stderr the pod flushes after the kill`(
        @TempDir tmp: Path,
    ) = runTest {
        val stdOut = tmp.resolve("cmd_0.out")
        val stdErr = tmp.resolve("cmd_0.err")
        val cap = 1024L
        val killed = CountDownLatch(1)
        // Delivers its bytes only once the exec is destroyed, and late, so the pump writes them
        // after the cap trip: the marker must land after them, not under them.
        val lateStderr =
            object : InputStream() {
                private var sent = false

                override fun read(): Int = throw UnsupportedOperationException()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (sent) return -1
                    killed.await(5, TimeUnit.SECONDS)
                    Thread.sleep(50)
                    val tail = "late pod stderr\n".toByteArray()
                    tail.copyInto(b, off)
                    sent = true
                    return tail.size
                }
            }
        val overflowing =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns lateStderr
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    stdOut.toFile().writeBytes(ByteArray((cap * 2).toInt()) { 'A'.code.toByte() })
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
                every { destroyForcibly() } answers {
                    killed.countDown()
                    self as Process
                }
            }
        val killProc = fakeProcess(stdout = "", stderr = "", exit = 0)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                if (argv.take(3) == listOf("sh", "-c", "kill -KILL -1")) killProc else overflowing
            }
        val executor =
            shellExecutor(
                client,
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                maxOutputBytes = cap,
            )

        assertFailsWith<OutputCapExceededException> {
            executor.cmd(ExecRequest(command = listOf("x"), timeout = 5.seconds), ExecOutput(stdOut = stdOut, stdErr = stdErr))
        }

        val stderrContent = stdErr.readText()
        assertTrue(
            stderrContent.startsWith("late pod stderr\n") && stderrContent.endsWith("[HOMER] Output cap exceeded ($cap bytes)\n"),
            "expected the pod's late stderr followed by the cap marker; got: $stderrContent",
        )
    }

    @Test
    fun `a pump the kill does not unblock is abandoned past its bound and cannot overwrite the marker`(
        @TempDir tmp: Path,
    ) = runTest {
        val stdOut = tmp.resolve("cmd_0.out")
        val stdErr = tmp.resolve("cmd_0.err")
        val cap = 1024L
        val closed = CountDownLatch(1)
        // A wedged exec stream: destroyForcibly does not unblock it, only closing it does, and then
        // it still hands over bytes, as a blocked read whose buffer filled would.
        val wedgedStderr =
            object : InputStream() {
                private var sent = false

                override fun read(): Int = throw UnsupportedOperationException()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (sent) return -1
                    closed.await()
                    val tail = "late pod stderr\n".toByteArray()
                    tail.copyInto(b, off)
                    sent = true
                    return tail.size
                }

                override fun close() = closed.countDown()
            }
        val overflowing =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns wedgedStderr
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    stdOut.toFile().writeBytes(ByteArray((cap * 2).toInt()) { 'A'.code.toByte() })
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
            }
        val killProc = fakeProcess(stdout = "", stderr = "", exit = 0)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                if (argv.take(3) == listOf("sh", "-c", "kill -KILL -1")) killProc else overflowing
            }
        val executor =
            shellExecutor(
                client,
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                maxOutputBytes = cap,
                pumpJoinMs = 200,
            )

        val started = System.nanoTime()
        assertFailsWith<OutputCapExceededException> {
            executor.cmd(ExecRequest(command = listOf("x"), timeout = 5.seconds), ExecOutput(stdOut = stdOut, stdErr = stdErr))
        }
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertTrue(tookMs < 4_000, "abort waited $tookMs ms on a wedged pump; the join must be bounded")
        assertEquals("\n[HOMER] Output cap exceeded ($cap bytes)\n", stdErr.readText())
    }

    @Test
    fun `an exited command whose exec stream stays open returns within the pump bound`(
        @TempDir tmp: Path,
    ) = runTest {
        // A background child in the pod keeps the stream open past the command's exit.
        val held = blockingUntilClosed()
        val exited =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns held.stream
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        val executor =
            shellExecutor(
                { _, _, _, _ -> exited },
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                pumpJoinMs = 200,
            )

        val started = System.nanoTime()
        val result =
            executor.cmd(
                ExecRequest(command = listOf("x"), timeout = 5.seconds),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(0, result.exitCode)
        assertTrue(tookMs < 4_000, "cmd waited $tookMs ms on a held exec stream; the join must be bounded")
        assertTrue(held.closed, "the abandoned pump must close the exec stream")
    }

    @Test
    fun `the stdout tail a late-closing exec stream delivers is in the result when cmd returns`(
        @TempDir tmp: Path,
    ) = runTest {
        // The pod keeps stdout open past the exit and delivers its last line only then, while stderr
        // closed with the command: only joining the stdout pump gets that line into the result file.
        val exited = CountDownLatch(1)
        val lateClosing = lateClosingProcess(exited, lateStdout = "last stdout line\n")
        val executor =
            shellExecutor(
                { _, _, _, _ -> lateClosing },
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                pumpJoinMs = 2_000,
            )

        val out = tmp.resolve("out")
        val err = tmp.resolve("err")
        val result = executor.cmd(ExecRequest(command = listOf("x"), timeout = 5.seconds), ExecOutput(stdOut = out, stdErr = err))

        assertEquals(0, result.exitCode)
        assertTrue(out.readText().endsWith("last stdout line\n"), "lost the stdout tail: '${out.readText()}'")
        assertEquals("early stderr\n", err.readText())
    }

    @Test
    fun `the stderr tail a late-closing exec stream delivers is in the result when cmd returns`(
        @TempDir tmp: Path,
    ) = runTest {
        // The same, with stderr the stream the pod holds open: joining the stdout pump alone is not enough.
        val exited = CountDownLatch(1)
        val lateClosing = lateClosingProcess(exited, lateStderr = "last stderr line\n")
        val executor =
            shellExecutor(
                { _, _, _, _ -> lateClosing },
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                pumpJoinMs = 2_000,
            )

        val out = tmp.resolve("out")
        val err = tmp.resolve("err")
        val result = executor.cmd(ExecRequest(command = listOf("x"), timeout = 5.seconds), ExecOutput(stdOut = out, stdErr = err))

        assertEquals(0, result.exitCode)
        assertEquals("early stdout\n", out.readText())
        assertTrue(err.readText().endsWith("last stderr line\n"), "lost the stderr tail: '${err.readText()}'")
    }

    @Test
    fun `an exited command whose pod never drained its stdin returns within the bound`(
        @TempDir tmp: Path,
    ) = runTest {
        val closed = CountDownLatch(1)
        // The pod never reads its stdin and a child holds the exec open: every write blocks until close.
        val undrainedStdin =
            object : OutputStream() {
                override fun write(b: Int) {
                    closed.await()
                    throw java.io.IOException("stream closed")
                }

                override fun close() = closed.countDown()
            }
        val exited =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns undrainedStdin
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        val executor =
            shellExecutor(
                { _, _, _, _ -> exited },
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                pumpJoinMs = 200,
            )

        val started = System.nanoTime()
        val result =
            executor.cmd(
                ExecRequest(command = listOf("x"), timeout = 5.seconds, stdIn = "x".repeat(1_000_000)),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertEquals(0, result.exitCode)
        assertTrue(tookMs < 4_000, "cmd waited $tookMs ms on an undrained stdin; the stdin join must be bounded")
        assertEquals(0L, closed.count, "the stdin stream must be closed past the bound")
    }

    @Test
    fun `a pump that cannot write closes the exec stream and fails the step`(
        @TempDir tmp: Path,
    ) = runTest {
        // The pod command only exits once its stderr is drained or closed, as one blocked on a full pipe would.
        val stderrPipe = blockingUntilClosed()
        val blockedOnStderr =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns stderrPipe.stream
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    if (!stderrPipe.closed) waitUnfinished(firstArg(), secondArg())
                    stderrPipe.closed
                }
                every { exitValue() } returns 0
            }
        val executor =
            shellExecutor(
                { _, _, _, _ -> blockedOnStderr },
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
            )

        // The pump cannot open its file: the directory does not exist.
        val thrown =
            assertFailsWith<CommandExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("x"), timeout = 3.seconds),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("missing-dir/err")),
                )
            }

        assertTrue(stderrPipe.closed, "the failed pump must close the exec stream so the command can finish")
        assertTrue(thrown.message.orEmpty().contains("stderr"), "the failure must name the lost stream: ${thrown.message}")
    }

    @Test
    fun `a stdout pump failure fails the step even when the command exits 0 with a few bytes`(
        @TempDir tmp: Path,
    ) = runTest {
        // The output fits the exec buffer, so the command exits 0 with its stdout lost: the
        // step must not report that exit code as success (ADR-0063).
        val proc = fakeProcess(stdout = "hi\n", stderr = "", exit = 0)
        val executor =
            shellExecutor(
                { _, _, _, _ -> proc },
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
            )

        val thrown =
            assertFailsWith<CommandExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("x"), timeout = 5.seconds, env = mapOf("SECRET" to "s3cr3t")),
                    ExecOutput(stdOut = tmp.resolve("missing-dir/out"), stdErr = tmp.resolve("err")),
                )
            }

        val reason = thrown.message.orEmpty()
        assertTrue(reason.contains("stdout"), "the failure must name the lost stream: $reason")
        assertFalse(reason.contains("hi"), "the failure must not carry the pod's output: $reason")
        assertFalse(reason.contains("s3cr3t"), "the failure must not carry an env value: $reason")
        assertEquals(-1, thrown.exitCode, "a step that failed without the command's exit contributing records the sentinel")
        assertEquals("x", thrown.command, "the step error names the step's executable, not the env launcher")
    }

    /** An exec stream that blocks every read until it is closed, then ends. */
    private class BlockingStream {
        private val released = CountDownLatch(1)

        val closed get() = released.count == 0L

        val stream =
            object : InputStream() {
                override fun read(): Int {
                    released.await()
                    return -1
                }

                override fun close() = released.countDown()
            }
    }

    /**
     * An exec stream whose [tail] and EOF arrive once [gate] opens — i.e. after the command exited —
     * and late enough that the pump has to be joined for the tail to be written before it is read.
     */
    private class LateTailStream(
        private val gate: CountDownLatch,
        private val tail: String,
    ) : InputStream() {
        private var sent = false

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (sent) return -1
            gate.await(5, TimeUnit.SECONDS)
            Thread.sleep(100)
            val bytes = tail.toByteArray()
            bytes.copyInto(b, off)
            sent = true
            return bytes.size
        }
    }

    /**
     * An exiting process whose [lateStdout] or [lateStderr] stream stays open past the exit and
     * delivers that tail once [exited] opens; the other stream closed with the command.
     */
    private fun lateClosingProcess(
        exited: CountDownLatch,
        lateStdout: String? = null,
        lateStderr: String? = null,
    ): Process {
        fun stream(
            late: String?,
            early: String,
        ) = if (late == null) ByteArrayInputStream(early.toByteArray()) else LateTailStream(exited, late)
        return mockk(relaxed = true) {
            every { inputStream } returns stream(lateStdout, "early stdout\n")
            every { errorStream } returns stream(lateStderr, "early stderr\n")
            every { outputStream } returns ByteArrayOutputStream()
            every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                exited.countDown()
                true
            }
            every { exitValue() } returns 0
        }
    }

    private fun blockingUntilClosed() = BlockingStream()

    @Test
    fun `cmd raises ExecChannelLost on the client no-exit-status sentinel`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = runningPodApi()
        // client-java's ExecProcess returns -1975219 from exitValue() after a websocket failure
        // (e.g. the 101 upgrade was refused).
        val proc = fakeProcess(stdout = "", stderr = "", exit = EXEC_NO_EXIT_STATUS_SENTINEL)
        val client = KubernetesExecClient { _, _, _, _ -> proc }
        val seen = mutableListOf<PodTermination>()

        val executor =
            shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS, onTermination = {
                seen +=
                    it
            })

        val thrown =
            assertThrows<PodFailedDuringExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("true"), timeout = 10.seconds),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
                )
            }
        assertEquals(EXEC_CHANNEL_LOST, thrown.reason)
        assertTrue(
            thrown.message.orEmpty().contains("exec channel to pod pod-1 was lost while the pod was running"),
            "the step error must name the loss: ${thrown.message}",
        )
        assertTrue(
            thrown.message.orEmpty().contains("ended without an exit status"),
            "the step error must say the channel ended without a status: ${thrown.message}",
        )
        assertEquals(1, seen.size)
        assertEquals(EXEC_CHANNEL_LOST, seen.single().reason)
        // Composed once: the step error is the same self-describing sentence the termination keeps,
        // not a prefixed repeat of it.
        assertEquals(seen.single().message, thrown.message)
    }

    @Test
    fun `a close without a status on a running pod reports the cause`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = runningPodApi("BackOff: restarting the container")
        val closed =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws IllegalThreadStateException("channel closed")
            }
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                KubernetesExecClient { _, _, _, _ -> closed },
                api,
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                onTermination = { seen += it },
            )

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason)
        assertTrue(
            thrown.message.orEmpty().contains("IllegalThreadStateException: channel closed"),
            "the step error must carry the websocket cause: ${thrown.message}",
        )
        assertTrue(thrown.message.orEmpty().contains("BackOff: restarting the container"), "and the last pod event: ${thrown.message}")
        assertEquals(EXEC_CHANNEL_LOST, seen.single().reason)
    }

    @Test
    fun `a lost channel kills the leftover command before the step fails`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val proc = fakeProcess(stdout = "", stderr = "", exit = EXEC_NO_EXIT_STATUS_SENTINEL)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                proc
            }
        var killedBeforeFailing = false
        val executor =
            shellExecutor(
                client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                onTermination = { killedBeforeFailing = started.any { it == KILL_ARGV } },
            )

        assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertTrue(killedBeforeFailing, "the leftover command must be killed before the step fails: $started")
        verify { proc.destroyForcibly() }
    }

    @Test
    fun `exit value -1 fails as ExecChannelLost`(
        @TempDir tmp: Path,
    ) = runTest {
        val proc = fakeProcess(stdout = "", stderr = "", exit = EXEC_ENDED_WITHOUT_EXIT_CODE)
        val client = KubernetesExecClient { _, _, _, _ -> proc }
        val executor = shellExecutor(client, runningPodApi(), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason)
    }

    @Test
    fun `exit value -1 kills the leftover command`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val proc = fakeProcess(stdout = "", stderr = "", exit = EXEC_ENDED_WITHOUT_EXIT_CODE)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                proc
            }
        val executor = shellExecutor(client, runningPodApi(), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertTrue(started.any { it == KILL_ARGV }, "the leftover command must be killed: $started")
    }

    @Test
    fun `a failing kill still fails the step as a lost channel`(
        @TempDir tmp: Path,
    ) = runTest {
        val proc = fakeProcess(stdout = "", stderr = "", exit = EXEC_NO_EXIT_STATUS_SENTINEL)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                if (argv == KILL_ARGV) throw IllegalStateException("exec refused")
                proc
            }
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(client, runningPodApi(), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS, onTermination = {
                seen +=
                    it
            })

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason)
        assertEquals(EXEC_CHANNEL_LOST, seen.single().reason)
    }

    @Test
    fun `a secret env value in the cause text is redacted`(
        @TempDir tmp: Path,
    ) = runTest {
        val secret = "supersecretvalue"
        val closed =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws IllegalThreadStateException("stream reset after TOKEN=$secret")
            }
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                envFileExecsAnswered { _, _, _, _ -> closed },
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                onTermination = { seen += it },
            )

        val thrown =
            assertFailsWith<PodFailedDuringExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("true"), timeout = 10.seconds, env = mapOf("TOKEN" to secret, "SHORT" to "abc")),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
                )
            }

        assertFalse(thrown.message.orEmpty().contains(secret), "the secret must not reach the step error: ${thrown.message}")
        assertTrue(thrown.message.orEmpty().contains("***"), "the secret must be masked: ${thrown.message}")
        assertFalse(seen.single().message.contains(secret), "the secret must not reach the termination: ${seen.single().message}")
        assertTrue(seen.single().message.contains("***"), "the secret must be masked there too: ${seen.single().message}")
    }

    @Test
    fun `a query-encoded secret in the cause text is redacted`(
        @TempDir tmp: Path,
    ) = runTest {
        // A cause can quote the argv query-encoded, so a secret holding a reserved character
        // never appears raw there — its encoded form must be masked too.
        val secret = "a/b+c=d&e"
        val encoded = "a%2Fb%2Bc%3Dd%26e"
        val closed =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws IllegalThreadStateException("stream reset after TOKEN=$encoded")
            }
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                envFileExecsAnswered { _, _, _, _ -> closed },
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                onTermination = { seen += it },
            )

        val thrown =
            assertFailsWith<PodFailedDuringExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("true"), timeout = 10.seconds, env = mapOf("TOKEN" to secret, "SHORT" to "abc")),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
                )
            }

        assertFalse(thrown.message.orEmpty().contains(encoded), "the query-encoded secret must not reach the step error: ${thrown.message}")
        assertTrue(thrown.message.orEmpty().contains("***"), "the secret must be masked: ${thrown.message}")
        assertFalse(seen.single().message.contains(encoded), "the encoded secret must not reach the termination: ${seen.single().message}")
        assertTrue(seen.single().message.contains("***"), "the secret must be masked there too: ${seen.single().message}")
    }

    @Test
    fun `a short env value in the exec URL reaches neither the step error nor the termination`(
        @TempDir tmp: Path,
    ) = runTest {
        val short = "q7z"
        val closed =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws
                    IllegalThreadStateException("wss://api/exec?command=env&command=PIN%3D$short&command=true closed")
            }
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                envFileExecsAnswered { _, _, _, _ -> closed },
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                onTermination = { seen += it },
            )

        val thrown =
            assertFailsWith<PodFailedDuringExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("true"), timeout = 10.seconds, env = mapOf("PIN" to short)),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
                )
            }

        assertFalse(thrown.message.orEmpty().contains(short), "the short value must not reach the step error: ${thrown.message}")
        assertFalse(seen.single().message.contains(short), "the short value must not reach the termination: ${seen.single().message}")
        assertTrue(seen.single().message.contains("[exec URL]"), "the URL must be replaced: ${seen.single().message}")
    }

    @Test
    fun `a lost channel's exception chain carries no env value`(
        @TempDir tmp: Path,
    ) = runTest {
        val secret = "s3cr3t/t0ken+value"
        val encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
        val closed =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws
                    IllegalThreadStateException("wss://api/exec?command=env&command=TOKEN=$encoded raw TOKEN=$secret")
            }
        val executor =
            shellExecutor(
                envFileExecsAnswered { _, _, _, _ -> closed },
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
            )

        val thrown =
            assertFailsWith<PodFailedDuringExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("true"), timeout = 10.seconds, env = mapOf("TOKEN" to secret)),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
                )
            }

        val chain = generateSequence<Throwable>(thrown) { it.cause }.toList()
        val printed = StringWriter().also { thrown.printStackTrace(PrintWriter(it)) }.toString()
        val texts = chain.flatMap { listOf(it.message.orEmpty(), it.toString()) } + printed
        texts.forEach { text ->
            assertFalse(text.contains(secret), "the raw env value must not reach the exception chain: $text")
            assertFalse(text.contains(encoded), "the encoded env value must not reach the exception chain: $text")
        }
    }

    @Test
    fun `a channel-lost message over the bound is cut`(
        @TempDir tmp: Path,
    ) = runTest {
        val closed =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws IllegalThreadStateException("x".repeat(600))
            }
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                envFileExecsAnswered { _, _, _, _ -> closed },
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                onTermination = { seen += it },
            )

        assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(512, seen.single().message.length)
    }

    /**
     * A pod that answers every exec the executor starts: the env upload and its removal exit 0 at once, the claim
     * check reads [claimCheck], and the command's own exec comes from [command], one call per attempt. [commandArgvs]
     * holds each attempt's argv, so a test reads the claim its launcher carries at index 3.
     */
    private inner class ClaimPod(
        private val command: (attempt: Int) -> Process,
        private val claimCheck: (claim: String) -> Process = { fakeProcess("", "", PodProcessControl.CLAIM_UNTAKEN) },
    ) {
        val started = mutableListOf<List<String>>()
        val commandArgvs = mutableListOf<List<String>>()
        val checked = mutableListOf<String>()
        var attempts = 0
            private set

        /** The claim the launcher of [attempt] carries. */
        fun claimOf(attempt: Int) = commandArgvs[attempt - 1][3]

        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                when {
                    argv == KILL_ARGV || isSignalling(argv) -> {
                        fakeProcess("", "", 0)
                    }

                    isEnvUpload(argv) || argv.take(3) == listOf("rm", "-f", "--") -> {
                        fakeProcess("", "", 0)
                    }

                    isClaimCheck(argv) -> {
                        checked += argv[3]
                        claimCheck(argv[3])
                    }

                    else -> {
                        attempts++
                        commandArgvs += argv
                        command(attempts)
                    }
                }
            }
    }

    /** True when [argv] is the executor's own claim check, not the command's exec. */
    private fun isClaimCheck(argv: List<String>) = argv.getOrNull(2) == PodProcessControl.CLAIM_CHECK

    @Test
    fun `without the opt-in a lost channel launches no claim and reports no launch state`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod = ClaimPod(command = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) })
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                onTermination = { seen += it },
            )

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason)
        assertTrue(
            thrown.message.orEmpty().contains("exec channel to pod pod-1 was lost while the pod was running"),
            "the opt-in off message is the one the executor carried before it: ${thrown.message}",
        )
        assertEquals(1, pod.attempts)
        assertEquals(emptyList(), pod.checked, "no claim is checked without the opt-in")
        assertTrue(pod.started.none { it.any { arg -> arg.contains("homer-claim-") } }, "no claim in the argv: ${pod.started}")
        assertTrue(KILL_ARGV in pod.started, "the leftover command is killed: ${pod.started}")
        assertEquals(null, seen.single().launched, "a loss the opt-in does not cover states no launch")
    }

    @Test
    fun `the opt-in re-runs a command whose claim the pod never took, and the step succeeds`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod =
            ClaimPod(
                command = { attempt ->
                    if (attempt == 1) fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) else fakeProcess("", "", 0)
                },
            )
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val result = run(executor, tmp)

        assertEquals(0, result.exitCode)
        assertEquals(2, pod.attempts, "the command is re-exec'd once: ${pod.commandArgvs}")
        assertEquals(pod.claimOf(1), pod.checked.single(), "the claim of the lost attempt is checked")
        assertTrue(pod.started.none { it == KILL_ARGV }, "nothing ran, so no pod-wide kill: ${pod.started}")
        assertEquals(emptyList(), seen, "a re-run step records no termination")
        assertNotEquals(pod.claimOf(1), pod.claimOf(2), "the re-exec takes a fresh claim")
        assertTrue(
            pod.commandArgvs[1].none { it.contains(pod.claimOf(1)) },
            "the re-exec does not remove the claim Homer won: ${pod.commandArgvs[1]}",
        )

        assertEquals(0, run(executor, tmp).exitCode)

        assertTrue(
            pod.commandArgvs[2].none { it.contains(pod.claimOf(1)) },
            "no later launch removes the claim Homer won: ${pod.commandArgvs[2]}",
        )
        assertTrue(
            pod.commandArgvs[2][2].contains("rmdir ${RemoteShell.quote(pod.claimOf(2))}"),
            "the re-exec's own claim, which returned an exit status, is removed: ${pod.commandArgvs[2]}",
        )
    }

    @Test
    fun `a claim of a step that returned an exit status is removed by the next launch alone`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod = ClaimPod(command = { fakeProcess("", "", 2) })
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
            )

        repeat(3) { assertEquals(2, run(executor, tmp).exitCode) }

        assertEquals(3, pod.attempts)
        assertTrue(
            pod.commandArgvs[1][2].contains("rmdir ${RemoteShell.quote(pod.claimOf(1))}"),
            "the next launch removes the finished step's claim: ${pod.commandArgvs[1]}",
        )
        assertTrue(
            pod.commandArgvs[2][2].contains("rmdir ${RemoteShell.quote(pod.claimOf(2))}"),
            "the launch after that removes the next step's claim: ${pod.commandArgvs[2]}",
        )
        assertTrue(
            pod.commandArgvs[2].none { it.contains(pod.claimOf(1)) },
            "a claim is removed once, never listed again: ${pod.commandArgvs[2]}",
        )
    }

    @Test
    fun `a claim a step won and then lost to the re-exec cap is never removed by a later launch`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod =
            ClaimPod(
                command = { attempt ->
                    if (attempt <= 2) fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) else fakeProcess("", "", 0)
                },
            )
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
            )

        assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }
        assertEquals(2, pod.attempts, "the step spends its one re-exec, then fails: ${pod.commandArgvs}")

        assertEquals(0, run(executor, tmp).exitCode)

        val won = listOf(pod.claimOf(1), pod.claimOf(2))
        assertTrue(
            pod.commandArgvs[2].none { arg -> won.any { arg.contains(it) } },
            "a claim the step never finished is never removed: ${pod.commandArgvs[2]}",
        )
    }

    @Test
    fun `a claim whose check answered unknown or exists is never removed by a later launch`(
        @TempDir tmp: Path,
    ) = runTest {
        for (answer in listOf(2, EXEC_NO_EXIT_STATUS_SENTINEL, PodProcessControl.CLAIM_EXISTS)) {
            val pod =
                ClaimPod(
                    command = { attempt ->
                        if (attempt == 1) fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) else fakeProcess("", "", 0)
                    },
                    claimCheck = { fakeProcess("", "", answer) },
                )
            val executor =
                shellExecutor(
                    pod.client,
                    runningPodApi(),
                    "homer",
                    "pod-1",
                    maxRunSeconds = RUN_LIMIT_SECONDS,
                    retryUnstartedExec = true,
                )

            assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }
            assertEquals(0, run(executor, tmp).exitCode)

            assertTrue(
                pod.commandArgvs[1].none { it.contains(pod.claimOf(1)) },
                "a claim the check could not clear is never removed (answer $answer): ${pod.commandArgvs[1]}",
            )
        }
    }

    @Test
    fun `a claim of a step that timed out is never removed by a later launch`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod = ClaimPod(command = { attempt -> if (attempt == 1) neverFinishing() else fakeProcess("", "", 0) })
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
            )

        assertFailsWith<kotlinx.coroutines.CancellationException> {
            executor.cmd(
                ExecRequest(command = listOf("sleep"), timeout = 1.seconds),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        }

        assertEquals(0, run(executor, tmp).exitCode)

        assertTrue(
            pod.commandArgvs[1].none { it.contains(pod.claimOf(1)) },
            "a claim of a step that never returned is not removed: ${pod.commandArgvs[1]}",
        )
    }

    @Test
    fun `a claim of a step killed by the output cap is never removed by a later launch`(
        @TempDir tmp: Path,
    ) = runTest {
        val cap = 1024L
        val pod =
            ClaimPod(
                command = { attempt ->
                    if (attempt == 1) fakeProcess("A".repeat((cap * 2).toInt()), "", 0) else fakeProcess("", "", 0)
                },
            )
        val executor =
            shellExecutor(
                pod.client,
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                maxOutputBytes = cap,
                retryUnstartedExec = true,
            )

        assertFailsWith<OutputCapExceededException> { run(executor, tmp) }
        assertEquals(0, run(executor, tmp).exitCode)

        assertTrue(
            pod.commandArgvs[1].none { it.contains(pod.claimOf(1)) },
            "a claim of a step killed by the cap is not removed: ${pod.commandArgvs[1]}",
        )
    }

    @Test
    fun `a claim the launcher took fails the step as a lost channel that ran`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod =
            ClaimPod(
                command = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) },
                claimCheck = { fakeProcess("", "", PodProcessControl.CLAIM_EXISTS) },
            )
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(EXEC_CHANNEL_LOST, thrown.reason)
        assertEquals(1, pod.attempts, "a command that started is never re-run: ${pod.commandArgvs}")
        assertTrue(KILL_ARGV in pod.started, "the leftover command is killed: ${pod.started}")
        assertEquals(true, seen.single().launched)
        assertTrue(
            thrown.message.orEmpty().contains("was lost while the command was running"),
            "the message names the command as running: ${thrown.message}",
        )
    }

    @Test
    fun `an opt-in lost-channel message carries no exec URL and masks a credential-length env value`(
        @TempDir tmp: Path,
    ) = runTest {
        val secret = "supersecretvalue"
        val closed =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws
                    IllegalThreadStateException("stream reset after TOKEN=$secret at https://pod/exec?command=true")
            }
        val pod =
            ClaimPod(
                command = { closed },
                claimCheck = { fakeProcess("", "", PodProcessControl.CLAIM_EXISTS) },
            )
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val thrown =
            assertFailsWith<PodFailedDuringExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("true"), timeout = 10.seconds, env = mapOf("TOKEN" to secret)),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
                )
            }

        assertFalse(thrown.message.orEmpty().contains(secret), "the secret must not reach the step error: ${thrown.message}")
        assertTrue(thrown.message.orEmpty().contains("***"), "the secret must be masked: ${thrown.message}")
        assertFalse(thrown.message.orEmpty().contains("?command="), "the exec URL must be gone: ${thrown.message}")
        assertFalse(seen.single().message.contains(secret), "the secret must not reach the termination: ${seen.single().message}")
    }

    @Test
    fun `a claim check that answers neither way fails the step as an unknown launch`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod =
            ClaimPod(
                command = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) },
                claimCheck = { fakeProcess("", "", 2) },
            )
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(1, pod.attempts)
        assertTrue(KILL_ARGV in pod.started, "an unproven claim kills rather than re-runs: ${pod.started}")
        assertEquals(null, seen.single().launched)
        assertTrue(
            thrown.message.orEmpty().contains("whether the command launched is unknown"),
            "the message says the launch is unknown: ${thrown.message}",
        )
    }

    @Test
    fun `a claim check that loses its own channel fails the step as an unknown launch`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod =
            ClaimPod(
                command = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) },
                claimCheck = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) },
            )
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(1, pod.attempts)
        assertTrue(KILL_ARGV in pod.started, "an unproven claim kills rather than re-runs: ${pod.started}")
        assertEquals(null, seen.single().launched)
        assertTrue(thrown.message.orEmpty().contains("whether the command launched is unknown"), "the message: ${thrown.message}")
    }

    @Test
    fun `a claim check that runs out its bound fails the step as an unknown launch`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod =
            ClaimPod(
                command = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) },
                claimCheck = { neverFinishing() },
            )
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(1, pod.attempts)
        assertTrue(KILL_ARGV in pod.started, "an unproven claim kills rather than re-runs: ${pod.started}")
        assertEquals(null, seen.single().launched)
        assertTrue(thrown.message.orEmpty().contains("whether the command launched is unknown"), "the message: ${thrown.message}")
    }

    @Test
    fun `a re-exec whose channel is lost again fails without a kill once the claim is untaken`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod = ClaimPod(command = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) })
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(2, pod.attempts, "one re-exec, then the step fails: ${pod.commandArgvs}")
        assertTrue(pod.started.none { it == KILL_ARGV }, "neither attempt ran, so nothing is killed: ${pod.started}")
        assertEquals(false, seen.single().launched)
        assertTrue(
            thrown.message.orEmpty().contains("was lost before the command launched"),
            "the message says the command never launched: ${thrown.message}",
        )
    }

    @Test
    fun `a re-exec of a step with an env file re-uploads it before the second attempt`(
        @TempDir tmp: Path,
    ) = runTest {
        val secret = "s3cr3t-Ab9-env-value"
        val pod =
            ClaimPod(
                command = { attempt ->
                    if (attempt == 1) fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) else fakeProcess("", "", 0)
                },
            )
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
            )

        val result =
            executor.cmd(
                ExecRequest(command = listOf("true"), timeout = 10.seconds, env = mapOf("TOKEN" to secret)),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )

        assertEquals(0, result.exitCode)
        assertEquals(2, pod.attempts, "the command is re-exec'd once: ${pod.commandArgvs}")
        val uploads = pod.started.filter(::isEnvUpload)
        assertEquals(2, uploads.size, "the env file is uploaded once per attempt: ${pod.started}")
        val secondExec = pod.started.indexOf(pod.commandArgvs[1])
        assertTrue(
            secondExec > pod.started.lastIndexOf(uploads[1]),
            "the second upload precedes the second exec: ${pod.started}",
        )
        val envPath = pod.commandArgvs[1].single { it.matches(ENV_FILE) }
        assertTrue(
            envPath.startsWith("${uploads[1][4]}/"),
            "the re-exec sources the file the second upload wrote: ${pod.commandArgvs[1]}",
        )
        assertTrue(pod.started.none { it == KILL_ARGV }, "nothing ran, so no pod-wide kill: ${pod.started}")
        assertTrue(
            pod.commandArgvs.none { argv -> argv.any { it.contains(secret) } },
            "no claim argv carries an env value: ${pod.commandArgvs}",
        )
    }

    @Test
    fun `a re-exec with no time left for one poll fails as a lost channel, not a timeout`(
        @TempDir tmp: Path,
    ) = runTest {
        val deadlineSpent =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                // The lost attempt holds its channel until the step's whole timeout is nearly spent.
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    Thread.sleep(900)
                    true
                }
                every { exitValue() } returns EXEC_NO_EXIT_STATUS_SENTINEL
            }
        val pod = ClaimPod(command = { attempt -> if (attempt == 1) deadlineSpent else fakeProcess("", "", 0) })
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val thrown =
            assertFailsWith<PodFailedDuringExecutionException> {
                executor.cmd(
                    ExecRequest(command = listOf("sleep"), timeout = 1.seconds),
                    ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
                )
            }

        assertEquals(1, pod.attempts, "a re-exec the deadline cannot fund never starts: ${pod.commandArgvs}")
        assertTrue(pod.started.none { it == KILL_ARGV }, "nothing ran, so the pod is not killed: ${pod.started}")
        assertEquals(false, seen.single().launched)
        assertTrue(
            thrown.message.orEmpty().contains("was lost before the command launched"),
            "the message says the command never launched: ${thrown.message}",
        )

        assertEquals(0, run(executor, tmp).exitCode)

        assertTrue(
            pod.commandArgvs[1].none { it.contains(pod.claimOf(1)) },
            "a claim the deadline left no time to re-exec is never removed: ${pod.commandArgvs[1]}",
        )
    }

    @Test
    fun `the per-session cap leaves the next step's won claim unre-runnable`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod = ClaimPod(command = { fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL) })
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )
        val cap = KubernetesShellExecutor.MAX_UNSTARTED_REEXECS_PER_SESSION

        repeat(cap) {
            assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }
        }
        assertEquals(2 * cap, pod.attempts, "each of the first steps re-execs once: ${pod.commandArgvs}")
        assertEquals(cap, seen.size, "each of them fails on its second loss")

        val thrown = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(2 * cap + 1, pod.attempts, "the session has spent its re-execs: ${pod.commandArgvs}")
        assertTrue(pod.started.none { it == KILL_ARGV }, "no attempt ran: ${pod.started}")
        assertEquals(cap + 1, seen.size)
        assertTrue(seen.all { it.launched == false }, "no attempt ran, so none launched: $seen")
        assertTrue(
            thrown.message.orEmpty().contains("was lost before the command launched"),
            "the message says the command never launched: ${thrown.message}",
        )
        assertTrue(
            pod.commandArgvs.none { it[2].contains("rmdir") },
            "no step returned, so no launch removes a claim it won: ${pod.commandArgvs}",
        )
    }

    @Test
    fun `an ordinary non-zero exit with the opt-in on checks no claim and re-runs nothing`(
        @TempDir tmp: Path,
    ) = runTest {
        val pod = ClaimPod(command = { fakeProcess("", "", 2) })
        val seen = mutableListOf<PodTermination>()
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                retryUnstartedExec = true,
                onTermination = { seen += it },
            )

        val result = run(executor, tmp)

        assertEquals(2, result.exitCode)
        assertEquals(1, pod.attempts)
        assertEquals(emptyList(), pod.checked, "a real exit needs no claim check")
        assertEquals(emptyList(), seen)
    }

    @Test
    fun `a re-exec rewrites the artifacts, re-sends stdin and spends only the time the step had left`(
        @TempDir tmp: Path,
    ) = runTest {
        val gate = CountDownLatch(1)
        val stdin1 = ByteArrayOutputStream()
        val stdin2 = ByteArrayOutputStream()
        val waits = mutableListOf<Long>()
        val lost =
            mockk<Process>(relaxed = true) {
                // The lost attempt's pump is still blocked when the re-exec starts: its late write must not land.
                every { inputStream } returns LateTailStream(gate, "late-first")
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns stdin1
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns EXEC_NO_EXIT_STATUS_SENTINEL
            }
        val second =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream("second".toByteArray())
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns stdin2
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    waits += firstArg<Long>()
                    true
                }
                every { exitValue() } returns 0
            }
        val pod =
            ClaimPod(
                command = { attempt ->
                    if (attempt == 1) lost else second.also { gate.countDown() }
                },
            )
        val executor =
            shellExecutor(
                pod.client,
                runningPodApi(),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                pumpJoinMs = 200L,
                retryUnstartedExec = true,
            )

        val result =
            executor.cmd(
                ExecRequest(command = listOf("cat"), timeout = 10.seconds, stdIn = "payload"),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )

        assertEquals(0, result.exitCode)
        assertEquals(2, pod.attempts)
        assertEquals("second", tmp.resolve("out").readText(), "the artifacts hold the re-exec's output alone")
        assertEquals("payload", stdin1.toString(Charsets.UTF_8), "the lost attempt was fed the whole stdin")
        assertEquals("payload", stdin2.toString(Charsets.UTF_8), "the re-exec is fed the whole stdin again")
        assertEquals(1, waits.size)
        assertTrue(waits.single() in 1..9_999, "the re-exec waits only what is left of the step's timeout: ${waits.single()}")
    }

    @Test
    fun `cmd feeds stdin to the exec channel`(
        @TempDir tmp: Path,
    ) = runTest {
        val stdin = ByteArrayOutputStream()
        val proc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns stdin
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        var stdinRequested = false
        val client =
            KubernetesExecClient { _, _, _, withStdin ->
                stdinRequested = withStdin
                proc
            }

        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)
        executor.cmd(
            ExecRequest(command = listOf("sh", "-s", "-"), timeout = 10.seconds, stdIn = "echo hi"),
            ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
        )

        assertTrue(stdinRequested)
        assertEquals("echo hi", stdin.toString(Charsets.UTF_8))
    }

    @Test
    fun `a command that exits before a poll sees the cap still fails once its output is flushed`(
        @TempDir tmp: Path,
    ) = runTest {
        val cap = 1024L
        val proc = fakeProcess(stdout = "A".repeat((cap * 2).toInt()), stderr = "", exit = 0)
        val client = KubernetesExecClient { _, _, _, _ -> proc }
        val stdErr = tmp.resolve("err")

        val executor =
            shellExecutor(
                client,
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                maxOutputBytes = cap,
            )

        assertFailsWith<OutputCapExceededException> {
            executor.cmd(
                ExecRequest(command = listOf("yes"), timeout = 10.seconds),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = stdErr),
            )
        }
        assertTrue(stdErr.readText().contains("[HOMER] Output cap exceeded ($cap bytes)"))
    }

    /** A pod Kubernetes did not stop, with [events] as its events for the channel-lost diagnostics. */
    private fun runningPodApi(vararg events: String): CoreV1Api {
        val api = podStatusApi(podWithStatus("Running"))
        every { api.listNamespacedEvent(any()) } returns
            mockk(relaxed = true) {
                every { fieldSelector(any()) } returns this
                every { execute() } returns
                    CoreV1EventList().items(events.map { CoreV1Event().type("Warning").reason("X").message(it) })
            }
        return api
    }

    private fun stoppedPodApi(
        pod: V1Pod = podWithStatus("Failed", "DeadlineExceeded", "Pod was active longer than the deadline"),
    ): CoreV1Api {
        val api = podStatusApi(pod)
        every { api.listNamespacedEvent(any()) } returns
            mockk(relaxed = true) {
                every { fieldSelector(any()) } returns this
                every { execute() } returns CoreV1EventList()
            }
        return api
    }

    private suspend fun run(
        executor: KubernetesShellExecutor,
        tmp: Path,
    ) = executor.cmd(
        ExecRequest(command = listOf("sleep"), timeout = 10.seconds),
        ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
    )

    @Test
    fun `a command killed by the pod deadline fails with the termination`(
        @TempDir tmp: Path,
    ) = runTest {
        val seen = mutableListOf<PodTermination>()
        val client = KubernetesExecClient { _, _, _, _ -> fakeProcess("", "", 137) }
        val executor =
            shellExecutor(client, stoppedPodApi(), "homer", "pod-1", maxRunSeconds = 60, onTermination = { seen += it })

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals("DeadlineExceeded", e.termination?.reason)
        assertEquals("Kubernetes stopped the pod: maxRunSeconds (60 s) exceeded (DeadlineExceeded)", e.message)
        assertEquals(listOf(e.termination), seen)
    }

    @Test
    fun `a non-zero exit on a running pod stays a command result`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = podStatusApi(podWithStatus("Running"))
        var called = false
        val client = KubernetesExecClient { _, _, _, _ -> fakeProcess("", "", 1) }
        val executor =
            shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS, onTermination = {
                called =
                    true
            })

        assertEquals(1, run(executor, tmp).exitCode)
        verify(exactly = 1) { api.readNamespacedPodStatus(any(), any()) }
        assertTrue(!called)
    }

    @Test
    fun `a zero exit reads no pod status`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = podStatusApi(podWithStatus("Failed"))
        val client = KubernetesExecClient { _, _, _, _ -> fakeProcess("", "", 0) }

        assertEquals(0, run(shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS), tmp).exitCode)
        verify(exactly = 0) { api.readNamespacedPodStatus(any(), any()) }
    }

    @Test
    fun `a channel failure on a deleted pod reports PodDeleted`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = podStatusApi(error = ApiException(404, "gone"))
        every { api.listNamespacedEvent(any()) } returns
            mockk(relaxed = true) {
                every { fieldSelector(any()) } returns this
                every { execute() } returns CoreV1EventList()
            }
        val proc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } throws IllegalThreadStateException("channel closed")
            }
        var starts = 0
        val executor =
            shellExecutor(
                KubernetesExecClient { _, _, _, _ ->
                    starts++
                    proc
                },
                api,
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
            )

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals("PodDeleted", e.termination?.reason)
        assertEquals(1, starts) // only the command's exec: a pod Kubernetes deleted is never killed pod-wide
    }

    @Test
    fun `a pod-read error that is not a 404 is no stop, and the lost channel still kills the leftover command`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val proc = fakeProcess(stdout = "", stderr = "", exit = EXEC_NO_EXIT_STATUS_SENTINEL)
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                proc
            }
        val api = podStatusApi(error = ApiException(500, "boom"))
        every { api.listNamespacedEvent(any()) } returns
            mockk(relaxed = true) {
                every { fieldSelector(any()) } returns this
                every { execute() } returns CoreV1EventList()
            }
        val executor = shellExecutor(client, api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(EXEC_CHANNEL_LOST, e.reason)
        assertTrue(KILL_ARGV in started, "the leftover command must still be killed: $started")
    }

    @Test
    fun `an ordinary non-zero exit on an evicted pod fails with the termination`(
        @TempDir tmp: Path,
    ) = runTest {
        val seen = mutableListOf<PodTermination>()
        val api = stoppedPodApi(podWithStatus("Failed", "Evicted", "The node was low on resource: memory."))
        val executor =
            shellExecutor(killedClient(1), api, "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS, onTermination = {
                seen +=
                    it
            })

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals("Evicted", e.termination?.reason)
        assertEquals("Kubernetes stopped the pod: The node was low on resource: memory. (Evicted)", e.message)
        assertEquals(listOf(e.termination), seen)
        verify(exactly = 2) { api.readNamespacedPodStatus(any(), any()) } // 1 status read + 1 diagnostics read
    }

    @Test
    fun `a failed exec channel on an OOM-killed pod fails with the termination`(
        @TempDir tmp: Path,
    ) = runTest {
        val seen = mutableListOf<PodTermination>()
        val oomKilled = podWithStatus("Running", mainTerminated = V1ContainerStateTerminated().reason("OOMKilled").exitCode(137))
        var starts = 0
        val client =
            KubernetesExecClient { _, _, _, _ ->
                starts++
                fakeProcess("", "", EXEC_NO_EXIT_STATUS_SENTINEL)
            }
        val executor =
            shellExecutor(client, stoppedPodApi(oomKilled), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS, onTermination = {
                seen +=
                    it
            })

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals("OOMKilled", e.termination?.reason)
        assertEquals(listOf(e.termination), seen)
        assertEquals(1, starts) // only the command's exec: a pod Kubernetes stopped is never killed pod-wide
    }

    @Test
    fun `a failed exec channel never carries a container's agent-written termination log`(
        @TempDir tmp: Path,
    ) = runTest {
        val written = V1ContainerStateTerminated().reason("Error").exitCode(1).message("token=SECRET\nforged line")
        val sidecarFailed =
            V1Pod().status(
                V1PodStatus().phase("Running").containerStatuses(
                    listOf(V1ContainerStatus().name("side").state(V1ContainerState().terminated(written))),
                ),
            )
        val executor =
            shellExecutor(
                killedClient(EXEC_NO_EXIT_STATUS_SENTINEL),
                sequencedPodApi(sidecarFailed, sidecarFailed),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
            )

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals(EXEC_CHANNEL_LOST, e.reason)
        assertTrue(
            e.message.orEmpty().contains("Container 'side' terminated with exit code 1"),
            "the failed container is named by its exit code: ${e.message}",
        )
        assertFalse(e.message.orEmpty().contains("SECRET"))
    }

    private fun sequencedPodApi(
        vararg pods: V1Pod,
        error: Exception? = null,
    ): CoreV1Api {
        val req = mockk<CoreV1Api.APIreadNamespacedPodStatusRequest>()
        var n = 0
        every { req.execute() } answers {
            val i = n++
            if (i < pods.size) pods[i] else throw (error ?: IllegalStateException("unexpected read #$i"))
        }
        val api = mockk<CoreV1Api> { every { readNamespacedPodStatus(any(), any()) } returns req }
        every { api.listNamespacedEvent(any()) } returns
            mockk(relaxed = true) {
                every { fieldSelector(any()) } returns this
                every { execute() } returns CoreV1EventList()
            }
        return api
    }

    private fun killedClient(exit: Int) = KubernetesExecClient { _, _, _, _ -> fakeProcess("", "", exit) }

    @Test
    fun `a deadline kill whose pod status lags the exec exit still reports DeadlineExceeded`(
        @TempDir tmp: Path,
    ) = runTest {
        val running = podWithStatus("Running")
        val failed = podWithStatus("Failed", "DeadlineExceeded", "Pod was active longer than the deadline")
        val api = sequencedPodApi(running, running, failed, failed)
        val executor =
            shellExecutor(
                killedClient(137),
                api,
                "homer",
                "pod-1",
                maxRunSeconds = 60,
                stopReasonPollMs = 10,
                stopReasonBudgetMs = 500,
            )

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals("DeadlineExceeded", e.termination?.reason)
        verify(exactly = 4) { api.readNamespacedPodStatus(any(), any()) } // 3 status reads + 1 diagnostics read
    }

    @Test
    fun `a signal exit on a pod that stays healthy gives up after the budget and returns the command result`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = podStatusApi(podWithStatus("Running"))
        val executor =
            shellExecutor(
                killedClient(143),
                api,
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                stopReasonPollMs = 10,
                stopReasonBudgetMs = 50,
            )

        assertEquals(143, run(executor, tmp).exitCode)
        verify(exactly = 6) { api.readNamespacedPodStatus(any(), any()) }
    }

    @Test
    fun `an ordinary non-zero exit reads the pod once`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = podStatusApi(podWithStatus("Running"))
        val executor =
            shellExecutor(
                killedClient(1),
                api,
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                stopReasonPollMs = 10,
                stopReasonBudgetMs = 50,
            )

        assertEquals(1, run(executor, tmp).exitCode)
        verify(exactly = 1) { api.readNamespacedPodStatus(any(), any()) }
    }

    @Test
    fun `a 404 during the retry reports PodDeleted at once`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = sequencedPodApi(podWithStatus("Running"), error = ApiException(404, "gone"))
        val executor =
            shellExecutor(
                killedClient(137),
                api,
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                stopReasonPollMs = 10,
                stopReasonBudgetMs = 500,
            )

        val e = assertFailsWith<PodFailedDuringExecutionException> { run(executor, tmp) }

        assertEquals("PodDeleted", e.termination?.reason)
        verify(exactly = 3) { api.readNamespacedPodStatus(any(), any()) } // 2 status reads + 1 diagnostics read
    }

    @Test
    fun `a read error during the retry does not mask the command result`(
        @TempDir tmp: Path,
    ) = runTest {
        val api = sequencedPodApi(podWithStatus("Running"), error = ApiException(500, "boom"))
        val executor =
            shellExecutor(
                killedClient(137),
                api,
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                stopReasonPollMs = 10,
                stopReasonBudgetMs = 50,
            )

        assertEquals(137, run(executor, tmp).exitCode)
    }

    @Test
    fun `cancellation during the retry propagates and stops further reads`(
        @TempDir tmp: Path,
    ) = runTest {
        val running = podWithStatus("Running")
        val req = mockk<CoreV1Api.APIreadNamespacedPodStatusRequest>()
        val api = mockk<CoreV1Api> { every { readNamespacedPodStatus(any(), any()) } returns req }
        lateinit var job: Job
        every { req.execute() } answers {
            job.cancel()
            running
        }
        val executor =
            shellExecutor(
                killedClient(137),
                api,
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                stopReasonPollMs = 10,
                stopReasonBudgetMs = 500,
            )

        job = launch { run(executor, tmp) }
        job.join()

        assertTrue(job.isCancelled)
        verify(exactly = 1) { req.execute() }
    }

    @Test
    fun `a grace launches the command under setsid -w and records its pgid in the workspace dir`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                fakeProcess("", "", 0)
            }
        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        val result =
            executor.cmd(
                ExecRequest(
                    command = listOf("echo", "hi"),
                    timeout = 10.seconds,
                    env = mapOf("HMR_WORK_DIR" to "/homer/workspace/workdir"),
                    interruptGrace = 5.seconds,
                ),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )

        assertEquals(0, result.exitCode)
        assertEquals(listOf("setsid", "-w", "true"), started.first(), "the probe precedes the env file upload: $started")
        val argv = started.single { "echo" in it }
        assertEquals(listOf("setsid", "-w", "sh", "-c"), argv.take(4))
        assertTrue(argv[4].endsWith("f=\$1; shift; . \"\$f\" && (exec \"\$@\"); exit \$?"), "the wrapper sources the env file: $argv")
        assertEquals("/homer/workspace/workdir/homer-exec-1.pgid", argv[5], "the pgid file must sit in the workspace dir")
        assertTrue(argv[6].matches(ENV_FILE), "the env file follows the pgid file: $argv")
        assertEquals(listOf("echo", "hi"), argv.drop(7))
    }

    @Test
    fun `without a workspace env the pgid file is a dot-homer path relative to the cwd`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                fakeProcess("", "", 0)
            }
        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        executor.cmd(
            ExecRequest(command = listOf("echo"), timeout = 10.seconds, interruptGrace = 5.seconds),
            ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
        )

        assertTrue(".homer/homer-exec-1.pgid" in started.single { "echo" in it }, "expected a .homer pgid path: $started")
    }

    @Test
    fun `without a grace the command runs through the env launcher, not setsid`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                started += argv
                fakeProcess("", "", 0)
            }
        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        executor.cmd(
            ExecRequest(
                command = listOf("echo", "hi"),
                timeout = 10.seconds,
                env =
                    mapOf(
                        "HMR_WORK_DIR" to "/homer/workspace/workdir",
                        "FOO" to "bar",
                    ),
            ),
            ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
        )

        val (upload, command) = started
        assertTrue(isEnvUpload(upload), "the env file is uploaded first: $started")
        assertEquals(listOf("sh", "-c", ". \"\$0\" && exec \"\$@\""), command.take(3))
        assertEquals(listOf("echo", "hi"), command.drop(4))
        assertEquals(2, started.size, "no probe and no removal: $started")
    }

    @Test
    fun `a graced timeout interrupts the group and runs no pod-wide kill`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val client =
            envFileExecsAnswered { _, _, argv, _ ->
                started += argv
                if (isSignalling(argv) || argv.last() == "true") fakeProcess("", "", 0) else neverFinishing()
            }
        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        assertFailsWith<kotlinx.coroutines.CancellationException> {
            executor.cmd(
                ExecRequest(
                    command = listOf("sleep", "1000"),
                    timeout = 1.seconds,
                    env = mapOf("HMR_WORK_DIR" to "/homer/workspace/workdir"),
                    interruptGrace = 1.seconds,
                ),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        }

        assertTrue(started.none { it == KILL_ARGV }, "the group interrupt replaces the pod-wide kill: $started")
        val script = started.single { isSignalling(it) }[2]
        val guard = script.indexOf(KubernetesShellExecutor.PGID_GUARD)
        val interrupt = script.indexOf("kill -INT -\"\$p\"")
        val kill = script.indexOf("kill -KILL -\"\$p\"")
        assertTrue(script.contains("cat \"\$1\""), "the pgid must come from the recorded file: $script")
        assertTrue(guard >= 0, "the pgid must be validated: $script")
        assertTrue(interrupt > guard, "the group is signalled only after the pgid is validated: $script")
        assertTrue(kill > interrupt, "SIGKILL follows the interrupt: $script")
        assertFalse(script.contains("kill -INT -1") || script.contains("kill -KILL -1"), "never target -1: $script")
    }

    @Test
    fun `the pgid guard refuses anything that is not a plain integer greater than 1`(
        @TempDir tmp: Path,
    ) {
        val file = tmp.resolve("pgid")
        for (content in listOf("", "0", "1", "-1", "abc", "1 2", "-0", "12a", "9999999999999999999999")) {
            file.toFile().writeText(content)
            assertTrue(runGuard(file) != 0, "content '$content' must be refused, not signalled")
        }
        file.toFile().writeText("12345")
        assertEquals(0, runGuard(file), "a plain pgid greater than 1 must pass the guard")
    }

    /** Runs the guard exactly as the signalling exec does, but on its own: no kill can follow it. */
    private fun runGuard(pgidFile: Path): Int =
        ProcessBuilder(
            "sh",
            "-c",
            "p=\$(cat \"\$1\" 2>/dev/null); ${KubernetesShellExecutor.PGID_GUARD}; exit 0",
            "homer-signal",
            pgidFile.toString(),
        ).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitFor()

    @Test
    fun `a refused pgid falls back to the pod-wide kill`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val client =
            envFileExecsAnswered { _, _, argv, _ ->
                started += argv
                // The signalling exec rejected the pgid: no valid group was interrupted.
                when {
                    argv.last() == "true" -> fakeProcess("", "", 0)
                    isSignalling(argv) -> fakeProcess("", "", KubernetesShellExecutor.SIGNAL_REJECTED)
                    else -> neverFinishing()
                }
            }
        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        assertFailsWith<kotlinx.coroutines.CancellationException> {
            executor.cmd(
                ExecRequest(
                    command = listOf("sleep", "1000"),
                    timeout = 1.seconds,
                    env = mapOf("HMR_WORK_DIR" to "/homer/workspace/workdir"),
                    interruptGrace = 1.seconds,
                ),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        }

        assertTrue(KILL_ARGV in started, "the pod-wide kill must run when the pgid is refused: $started")
    }

    @Test
    fun `a signalling exec that fails to start falls back to the pod-wide kill`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val client =
            envFileExecsAnswered { _, _, argv, _ ->
                started += argv
                when {
                    argv.last() == "true" -> fakeProcess("", "", 0)
                    isSignalling(argv) -> throw IllegalStateException("exec refused")
                    else -> neverFinishing()
                }
            }
        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        assertFailsWith<kotlinx.coroutines.CancellationException> {
            executor.cmd(
                ExecRequest(
                    command = listOf("sleep", "1000"),
                    timeout = 1.seconds,
                    env = mapOf("HMR_WORK_DIR" to "/homer/workspace/workdir"),
                    interruptGrace = 1.seconds,
                ),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        }

        assertTrue(KILL_ARGV in started, "the pod-wide kill must run when the signalling exec cannot start: $started")
    }

    @Test
    fun `a hung signalling exec is abandoned at its bound and the pod-wide kill still runs`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val hungSignal =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
            }
        val client =
            envFileExecsAnswered { _, _, argv, _ ->
                started += argv
                when {
                    argv.last() == "true" -> fakeProcess("", "", 0)
                    isSignalling(argv) -> hungSignal
                    else -> neverFinishing()
                }
            }
        val executor =
            shellExecutor(
                client,
                mockk(relaxed = true),
                "homer",
                "pod-1",
                maxRunSeconds = RUN_LIMIT_SECONDS,
                signalExecSlackMs = 200,
            )

        val startedAt = System.nanoTime()
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            executor.cmd(
                ExecRequest(
                    command = listOf("sleep", "1000"),
                    timeout = 1.seconds,
                    env = mapOf("HMR_WORK_DIR" to "/homer/workspace/workdir"),
                    interruptGrace = 1.seconds,
                ),
                ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
            )
        }
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue(tookMs < 5_000, "the abort waited $tookMs ms on a hung signalling exec; it must be bounded")
        assertTrue(KILL_ARGV in started, "the pod-wide kill must run after a hung signalling exec: $started")
        verify { hungSignal.destroyForcibly() }
    }

    @Test
    fun `a pod without setsid -w runs the group wrapper with no prefix`(
        @TempDir tmp: Path,
    ) = runTest {
        val started = mutableListOf<List<String>>()
        val client =
            envFileExecsAnswered { _, _, argv, _ ->
                started += argv
                if (argv.last() == "true") throw IllegalStateException("setsid: not found") else fakeProcess("", "", 0)
            }
        val executor = shellExecutor(client, mockk(relaxed = true), "homer", "pod-1", maxRunSeconds = RUN_LIMIT_SECONDS)

        executor.cmd(
            ExecRequest(
                command = listOf("sleep", "1"),
                timeout = 10.seconds,
                env = mapOf("HMR_WORK_DIR" to "/homer/workspace/workdir"),
                interruptGrace = 1.seconds,
            ),
            ExecOutput(stdOut = tmp.resolve("out"), stdErr = tmp.resolve("err")),
        )

        val argv = started.single { "sleep" in it }
        assertEquals(
            listOf("sh", "-c", "/homer/workspace/workdir/homer-exec-1.pgid", "sleep", "1"),
            argv.take(2) + argv[3] + argv.drop(5),
            "the wrapper, its pgid file and the argv, with no setsid: $argv",
        )
    }

    /** True when [argv] is the executor's own signalling exec, not the command's. */
    private fun isSignalling(argv: List<String>) = argv.getOrNull(3) == "homer-signal"

    /** True when [argv] is the env file's upload, not the command's exec. */
    private fun isEnvUpload(argv: List<String>) = argv.getOrNull(3) == KubernetesWorkspaceSync.PRIVATE_EXTRACT_NAME

    /** [inner] for every exec but the env file's upload and removal, which succeed at once. */
    private fun envFileExecsAnswered(inner: KubernetesExecClient) =
        KubernetesExecClient { namespace, pod, argv, stdin ->
            if (isEnvUpload(argv) || argv.take(3) == listOf("rm", "-f", "--")) {
                fakeProcess("", "", 0)
            } else {
                inner.start(namespace, pod, argv, stdin)
            }
        }

    private fun neverFinishing(): Process =
        mockk(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(ByteArray(0))
            every { errorStream } returns ByteArrayInputStream(ByteArray(0))
            every { outputStream } returns ByteArrayOutputStream()
            every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                waitUnfinished(firstArg(), secondArg())
                false
            }
            every { exitValue() } returns 137
            every { destroyForcibly() } returns this
        }

    private fun fakeProcess(
        stdout: String,
        stderr: String,
        exit: Int,
    ): Process =
        mockk(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(stdout.toByteArray())
            every { errorStream } returns ByteArrayInputStream(stderr.toByteArray())
            every { outputStream } returns ByteArrayOutputStream()
            every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
            every { exitValue() } returns exit
        }

    @Test
    fun `the exec settings' defaults are the tuning the executor carried before they were grouped`() {
        val settings = KubernetesExecSettings(maxRunSeconds = RUN_LIMIT_SECONDS)

        assertEquals(Long.MAX_VALUE, settings.maxOutputBytes)
        assertEquals(5_000L, settings.pumpJoinMs)
        assertEquals(500L, settings.stopReasonPollMs)
        assertEquals(5_000L, settings.stopReasonBudgetMs)
        assertEquals(5_000L, settings.signalExecSlackMs)
        assertEquals(KubernetesRunnerSession.REMOTE_ENV_DIR, settings.envDir)
    }

    /** The executor under test, with the pod identity fixed and the tuning passed as settings. */
    private fun shellExecutor(
        client: KubernetesExecClient,
        api: CoreV1Api,
        namespace: String = "homer",
        podName: String = "pod-1",
        maxRunSeconds: Long,
        maxOutputBytes: Long = Long.MAX_VALUE,
        pumpJoinMs: Long = 5_000L,
        stopReasonPollMs: Long = 500L,
        stopReasonBudgetMs: Long = 5_000L,
        signalExecSlackMs: Long = 5_000L,
        retryUnstartedExec: Boolean = false,
        onTermination: suspend (PodTermination) -> Unit = {},
    ) = KubernetesShellExecutor(
        client,
        api,
        namespace,
        podName,
        KubernetesExecSettings(
            maxRunSeconds = maxRunSeconds,
            maxOutputBytes = maxOutputBytes,
            pumpJoinMs = pumpJoinMs,
            stopReasonPollMs = stopReasonPollMs,
            stopReasonBudgetMs = stopReasonBudgetMs,
            signalExecSlackMs = signalExecSlackMs,
            retryUnstartedExec = retryUnstartedExec,
        ),
        onTermination,
    )

    private companion object {
        /** The pod-wide kill the channel-loss path runs, as the executor's killInsidePod starts it. */
        val KILL_ARGV = listOf("sh", "-c", "kill -KILL -1")

        /** A per-step env file under the session's env dir. */
        val ENV_FILE = Regex("/homer/workspace/\\.homer/env/[0-9a-f-]{36}\\.env")
    }
}
