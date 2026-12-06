package homer.app.infra

import homer.app.exceptions.CommandExecutionException
import homer.app.exceptions.OutputCapExceededException
import homer.app.models.CommandResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.outputStream
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Runs commands in [workDir]; the completion wait is timed on [timeSource], so a wall-clock step cannot move it. */
class LocalShellExecutor(
    private val workDir: Path,
    private val maxOutputBytes: Long = Long.MAX_VALUE,
    private val pumpJoinMs: Long = PUMP_JOIN_MS,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : ShellExecutor {
    @Suppress("SuspendFunSwallowedCancellation") // tears down under NonCancellable and rethrows
    override suspend fun cmd(
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult =
        withContext(Dispatchers.IO) {
            val running = start(request, output)

            // Any throw tears the process tree down and propagates: a killed command never succeeds.
            var stopped = Wait.EXITED
            try {
                stopped = awaitCompletion(running, output, request.timeout)
                when (stopped) {
                    Wait.EXITED -> {}

                    Wait.OUTPUT_CAP -> {
                        throw OutputCapExceededException("Output cap exceeded: $maxOutputBytes bytes.")
                    }

                    Wait.TIMED_OUT -> {
                        throw CancellationException("Timeout reached. ${request.timeout}.")
                    }
                }
                // A pump that lost its artifact fails the step with -1, the sentinel for a step that
                // failed without the child's exit contributing: exit 0 behind a lost stdout (ADR-0063).
                if (running.outPump?.failed == true) {
                    throw CommandExecutionException("stdout could not be written", -1, request.command.first())
                }
            } catch (e: Throwable) {
                withContext(NonCancellable) { tearDown(running, stopped, request, output.stdErr) }
                throw e
            }

            // The process finished on its own: let the stdin writer settle before reporting.
            running.stdInJob?.join()

            CommandResult(
                exitCode = running.process.exitValue(),
                stdOut = output.stdOut,
                stdErr = output.stdErr,
            )
        }

    /** A started [process] with the pump filtering its stdout and the job feeding its stdin, each null when unused. */
    private data class Running(
        val process: java.lang.Process,
        val outPump: StdoutPump?,
        val stdInJob: Job?,
    )

    /**
     * Starts [request]'s process, then its stdout pump and stdin writer. Stdin is fed on its own job so a child
     * that never reads it cannot block the timeout and cap monitor. See ADR-0041.
     */
    private fun CoroutineScope.start(
        request: ExecRequest,
        output: ExecOutput,
    ): Running {
        val process = startProcess(request, output)
        val outPump = output.stdOutFilter?.let { StdoutPump(process.inputStream, output.stdOut, it) }
        return Running(process, outPump, launchStdinWriter(process, request.stdIn))
    }

    /**
     * How the command stopped: [awaitExit], then a re-check of the output cap once it exited on its
     * own, so a command that overshot the cap between polls fails instead of succeeding.
     */
    private suspend fun awaitCompletion(
        running: Running,
        output: ExecOutput,
        timeout: Duration,
    ): Wait {
        val wait = awaitExit(running.process, output.stdOut, output.stdErr, timeout)
        if (wait != Wait.EXITED) return wait
        // The pump join is bounded; past it the pump closes the file, so the size check is final. See ADR-0063.
        running.outPump?.join(pumpJoinMs)
        return if (outputExceedsCap(output.stdOut, output.stdErr)) Wait.OUTPUT_CAP else Wait.EXITED
    }

    /**
     * Tears [running]'s process down after a failed or cancelled wait, releases the stdin writer and the pump,
     * and appends the kill marker for [stopped] to [stdErr]. A command stopped by its own timeout
     * with the [request]'s interrupt grace is SIGINTed first and SIGKILLed only if still alive after it.
     */
    private suspend fun tearDown(
        running: Running,
        stopped: Wait,
        request: ExecRequest,
        stdErr: Path,
    ) {
        val process = running.process
        // Only a command stopped by its own timeout gets the grace; any other stop is an immediate
        // SIGKILL. See ADR-0108.
        val grace = request.interruptGrace?.takeIf { stopped == Wait.TIMED_OUT && process.isAlive }
        if (grace != null) {
            ProcessGroupSupport.ownProcessGroupId(process)?.let { ProcessGroupSupport.interruptGroup(it) }
            process.waitFor(grace.inWholeMilliseconds.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        }
        if (process.isAlive) {
            val descendants = process.descendants()
            // The pgid must be read here, at kill time, never at launch. See ADR-0041.
            ProcessGroupSupport.ownProcessGroupId(process)?.let { ProcessGroupSupport.killGroup(it) }
            process.destroyForcibly()
            descendants.forEach { it.destroyForcibly() }
            process.waitFor(KILL_GRACE_SEC, TimeUnit.SECONDS)
        }
        running.stdInJob?.cancelAndJoin()
        running.outPump?.join(pumpJoinMs)
        appendKillNotices(
            stdErr,
            KillCause().apply {
                byTimeout = stopped == Wait.TIMED_OUT
                byCap = stopped == Wait.OUTPUT_CAP
            },
            request.timeout,
            maxOutputBytes,
            graceNote = if (grace != null) " after a $grace SIGINT grace" else "",
        )
    }

    /** Starts [request]'s command in [workDir] with exactly its env; stdout goes to [output]'s file unless its filter pumps it. */
    private fun startProcess(
        request: ExecRequest,
        output: ExecOutput,
    ): java.lang.Process {
        val processBuilder =
            ProcessBuilder()
                // Launched under setsid so the whole group can be reaped on kill. See ADR-0041.
                .command(ProcessGroupSupport.launchArgv(request.command))
                .directory(workDir.toFile())
                .redirectError(ProcessBuilder.Redirect.to(output.stdErr.toFile()))
        // With a filter stdout stays a pipe for a pump thread; otherwise it is an OS redirect. See ADR-0063.
        if (output.stdOutFilter == null) {
            processBuilder.redirectOutput(ProcessBuilder.Redirect.to(output.stdOut.toFile()))
        }

        // environment() starts as the host's env; clear it so the child sees only the composed env (ADR-0065).
        val childEnv = processBuilder.environment()
        childEnv.clear()
        childEnv.putAll(request.env)
        return processBuilder.start()
    }

    /** Writes [stdIn] to [process] on its own job; null when there is no stdin to feed. */
    private fun CoroutineScope.launchStdinWriter(
        process: java.lang.Process,
        stdIn: String?,
    ): Job? =
        if (stdIn != null) {
            launch {
                runCatching {
                    process.outputStream.bufferedWriter().use {
                        it.write(stdIn)
                        it.flush()
                    }
                }
            }
        } else {
            null
        }

    /** How [awaitExit] stopped waiting. */
    private enum class Wait { EXITED, OUTPUT_CAP, TIMED_OUT }

    /**
     * Polls [process] until it exits, its output passes the cap, or [timeout] elapses; throws
     * when the calling coroutine is cancelled meanwhile.
     */
    private suspend fun awaitExit(
        process: java.lang.Process,
        stdOut: Path,
        stdErr: Path,
        timeout: Duration,
    ): Wait {
        val start = timeSource.markNow()
        while (start.elapsedNow().inWholeSeconds < timeout.inWholeSeconds) {
            val finished = process.waitFor(OUTPUT_CAP_POLL_MS, TimeUnit.MILLISECONDS)
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Command cancelled while waiting for completion")
            }
            if (finished) return Wait.EXITED
            if (outputExceedsCap(stdOut, stdErr)) return Wait.OUTPUT_CAP
        }
        return Wait.TIMED_OUT
    }

    private fun outputExceedsCap(
        stdOut: Path,
        stdErr: Path,
    ): Boolean = stdOut.toFile().length() > maxOutputBytes || stdErr.toFile().length() > maxOutputBytes

    /**
     * Drains the child's stdout pipe through [filter] into [target] on a daemon thread. [join] waits
     * at most its bound, then closes the file so nothing later reaches the artifact. See ADR-0063.
     */
    private class StdoutPump(
        private val source: InputStream,
        private val target: Path,
        filter: OutputLineFilter,
    ) {
        // The failure write and [join]'s shed flag share one guard, as in the pod pump: a failure
        // caused by the shed itself can never mark the step failed (ADR-0063).
        private val lock = Any()

        @Volatile
        private var file: OutputStream? = null

        /** Set when the pump lost [target] while not shed: the step fails on it (ADR-0063). */
        @Volatile
        var failed = false
            private set

        private var shed = false

        private val thread =
            Thread {
                try {
                    val out = target.outputStream()
                    file = out
                    LineFilteringOutputStream(out, filter).use { source.copyTo(it) }
                } catch (e: Exception) {
                    logger.warn("Failed to pump process stdout to {}", target, e)
                    synchronized(lock) { if (!shed) failed = true }
                    // Close our end so the child gets EPIPE instead of blocking on a full pipe.
                    runCatching { source.close() }
                }
            }.apply {
                isDaemon = true
                name = "homer-stdout-pump"
                start()
            }

        fun join(ms: Long) {
            thread.join(ms)
            if (!thread.isAlive) return
            logger.warn("stdout pump still running {} ms after the command ended; a child may hold stdout open", ms)
            // A shed pump is not a failed one: a background child holding the pipe open is not the
            // command's fault, so nothing it writes into the closed file later fails the step.
            synchronized(lock) { shed = true }
            // Close the file first: a blocked pipe read is not woken by close(). See ADR-0063.
            runCatching { file?.close() }
            runCatching { source.close() }
        }
    }

    companion object {
        private const val KILL_GRACE_SEC = 5L
        private const val OUTPUT_CAP_POLL_MS = 250L
        private const val PUMP_JOIN_MS = 5_000L
        private val logger = LoggerFactory.getLogger(LocalShellExecutor::class.java)
    }
}
