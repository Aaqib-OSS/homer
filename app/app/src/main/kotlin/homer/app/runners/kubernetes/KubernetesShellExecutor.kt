package homer.app.runners.kubernetes

import homer.app.exceptions.CommandExecutionException
import homer.app.exceptions.OutputCapExceededException
import homer.app.exceptions.PodFailedDuringExecutionException
import homer.app.exceptions.PodStop
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.KillCause
import homer.app.infra.LineFilteringOutputStream
import homer.app.infra.OutputLineFilter
import homer.app.infra.ShellExecutor
import homer.app.models.CommandResult
import homer.app.models.PodTermination
import homer.app.runners.RemoteEnvFile
import homer.app.runners.RemoteShell
import homer.app.runners.exceedsOutputCap
import io.kubernetes.client.openapi.apis.CoreV1Api
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.outputStream
import kotlin.time.Duration

/**
 * The executor's tuning: the run bound, the pump and stop-reason budgets, and the in-pod env-file directory.
 * A parameter object, so it is exempt from the constructor-width cap (ADR-0082).
 */
data class KubernetesExecSettings(
    val maxRunSeconds: Long,
    val maxOutputBytes: Long = Long.MAX_VALUE,
    val pumpJoinMs: Long = 5_000L,
    val stopReasonPollMs: Long = 500L,
    val stopReasonBudgetMs: Long = 5_000L,
    /** Slack added to the grace for the signalling exec's own bound. */
    val signalExecSlackMs: Long = 5_000L,
    val envDir: String = KubernetesRunnerSession.REMOTE_ENV_DIR,
)

/**
 * Runs each command in an already-started pod over a new exec channel. A non-empty env goes in a file under
 * [KubernetesExecSettings.envDir] that an `sh` launcher sources before it `exec`s the argv; without one a Cmd runs
 * unshelled, and an `interruptGrace` gives the command its own process group, interrupted before the kill (ADR-0108).
 */
class KubernetesShellExecutor(
    private val execClient: KubernetesExecClient,
    private val api: CoreV1Api,
    private val namespace: String,
    private val podName: String,
    private val settings: KubernetesExecSettings,
    private val onTermination: suspend (PodTermination) -> Unit = {},
) : ShellExecutor {
    private val podControl = PodProcessControl(execClient, namespace, podName, settings.signalExecSlackMs)
    private val sync = KubernetesWorkspaceSync(execClient, namespace, podName)

    override suspend fun cmd(
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult =
        withContext(Dispatchers.IO) {
            val env = request.env
            // Rendered before the `setsid -w` probe, so a name or value the file refuses fails before any exec.
            val envFile = if (env.isNotEmpty()) RemoteEnvFile.render(settings.envDir, env) else null
            // Null without a grace: the launch is then exactly today's. With one, the probe runs here, before the upload.
            val pgidFile = podControl.pgidFileFor(env, request.interruptGrace)
            RemoteEnvFile.removingUnlessSucceeded(envFile?.path, { sync.removeIfExists(it, RemoteEnvFile.REMOVE_TIMEOUT) }) {
                envFile?.let { sync.writePrivateFile(it.path, it.content) }
                execInPod(launch(request.command, envFile?.path, pgidFile), request, output)
            }
        }

    /** The exec for [command]: in its own process group with a [pgidFile], else via the env launcher for an [envFile]. */
    private fun launch(
        command: List<String>,
        envFile: String?,
        pgidFile: String?,
    ): Launch {
        val argv =
            when {
                pgidFile != null -> podControl.groupLaunch(pgidFile, envFile, command)
                envFile != null -> listOf("sh", "-c", RemoteShell.sourceThenExec("\$0"), envFile) + command
                else -> command
            }
        return Launch(argv, command.first(), pgidFile)
    }

    /** One exec's [argv] and the step's own [executable], which a step error names instead of the launcher. */
    private class Launch(
        val argv: List<String>,
        val executable: String,
        val pgidFile: String?,
    )

    /** Runs [launch] on a new exec channel under the timeout, cancellation and output-cap contract. */
    @Suppress("SuspendFunSwallowedCancellation") // aborts under NonCancellable and rethrows
    private suspend fun execInPod(
        launch: Launch,
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult =
        coroutineScope {
            val exec = startExec(launch, request, output)
            val remote = exec.remote

            // Mirror the LocalShellExecutor contract — cancellation and timeout
            // must propagate to the caller.
            val kill = KillCause()
            try {
                awaitExit(remote, output.stdOut, output.stdErr, request.timeout, kill)
            } catch (e: Throwable) {
                withContext(NonCancellable) { abort(exec, kill, launch, request, output.stdErr) }
                throw e
            }
            exec.stdInJob?.let { joinStdin(remote, it) }
            // Bounded: a background child in the pod can hold the exec stream open past the
            // command's exit. Past the bound the pumps close their files, so the cap check is final.
            exec.pumps.forEach { it.join(settings.pumpJoinMs) }

            failIfOverCap(output.stdOut, output.stdErr)

            // A pump that lost its artifact fails the step whatever the command's exit code: an
            // output that fit the exec buffer leaves a clean exit behind a lost stream (ADR-0063).
            val lost = exec.pumps.firstOrNull { it.failed }
            if (lost != null) {
                throw CommandExecutionException("${lost.stream} could not be written", -1, launch.executable)
            }

            CommandResult(exitCode = exitCodeOf(remote, request.env), stdOut = output.stdOut, stdErr = output.stdErr)
        }

    /** An exec in flight: the [remote] process, the pumps copying its stdout then stderr, and the job feeding its stdin. */
    private data class RunningExec(
        val remote: Process,
        val pumps: List<OutputPump>,
        val stdInJob: Job?,
    )

    /** Starts [launch]'s exec, then its stdout and stderr pumps and, when [request] has stdin, the job feeding it. */
    private fun CoroutineScope.startExec(
        launch: Launch,
        request: ExecRequest,
        output: ExecOutput,
    ): RunningExec {
        val remote = execClient.start(namespace, podName, launch.argv, stdin = request.stdIn != null)
        val outPump = OutputPump(remote.inputStream, output.stdOut, output.stdOutFilter, "stdout")
        val errPump = OutputPump(remote.errorStream, output.stdErr, filter = null, stream = "stderr")
        return RunningExec(remote, listOf(outPump, errPump), request.stdIn?.let { feedStdin(remote, it) })
    }

    /**
     * Feeds [stdIn] on its own job, so a container that never drains stdin cannot block the caller; a kill unblocks the
     * write. Failures are swallowed: a broken pipe on teardown or an early exit is not the command's fault.
     */
    private fun CoroutineScope.feedStdin(
        remote: Process,
        stdIn: String,
    ): Job =
        launch {
            runCatching {
                remote.outputStream.use { it.writeAndClose(stdIn) }
            }
        }

    /**
     * Waits for the stdin writer after the command exited, at most [KubernetesExecSettings.pumpJoinMs]: a pod that never
     * drained its stdin, with a child still holding the exec open, would block the write, and this
     * wait, forever. Past the bound the stream is closed, failing the blocked write as a kill would.
     */
    private suspend fun joinStdin(
        remote: Process,
        stdInJob: Job,
    ) {
        if (withTimeoutOrNull(settings.pumpJoinMs) { stdInJob.join() } != null) return
        runCatching { remote.outputStream.close() }
        stdInJob.join()
    }

    /** Kills [exec] after a cancellation, timeout or cap trip, noting [kill]'s cause in [stdErr]. */
    private suspend fun abort(
        exec: RunningExec,
        kill: KillCause,
        launch: Launch,
        request: ExecRequest,
        stdErr: Path,
    ) {
        podControl.killPod(request.interruptGrace, launch.pgidFile, kill)
        runCatching { exec.remote.destroyForcibly() }
        // Exec is dead; a blocked stdin write has hit a broken pipe.
        exec.stdInJob?.cancelAndJoin()
        // A pump writes from offset 0 of a file it truncated on open, so one still running would
        // overwrite the marker below: drain them first, bounded, as LocalShellExecutor.tearDown does.
        exec.pumps.forEach { it.join(settings.pumpJoinMs) }
        if (kill.byTimeout) {
            stdErr.toFile().appendText("\n[HOMER] Command killed due to TTL timeout (${request.timeout})\n")
        }
        if (kill.byCap) {
            stdErr.toFile().appendText("\n[HOMER] Output cap exceeded (${settings.maxOutputBytes} bytes)\n")
        }
    }

    /**
     * Fails an exited command whose flushed output passed the cap, which a fast exit can do between the last poll and the
     * channel close. Inline, not via the pod-wide kill, as the command already exited.
     */
    private suspend fun failIfOverCap(
        stdOut: Path,
        stdErr: Path,
    ) {
        if (exceedsOutputCap(stdOut, stdErr, settings.maxOutputBytes)) {
            withContext(NonCancellable) {
                stdErr.toFile().appendText("\n[HOMER] Output cap exceeded (${settings.maxOutputBytes} bytes)\n")
            }
            throw OutputCapExceededException("Output cap exceeded: ${settings.maxOutputBytes} bytes.")
        }
    }

    /**
     * Waits until [remote] exits; throws on cancellation, on [timeout], or when the output passes the
     * cap, setting [kill]'s matching flag first.
     */
    private suspend fun awaitExit(
        remote: Process,
        stdOut: Path,
        stdErr: Path,
        timeout: Duration,
        kill: KillCause,
    ) {
        val start = System.currentTimeMillis()
        var finished = false
        while (!finished && System.currentTimeMillis() - start < timeout.inWholeMilliseconds) {
            finished = pollFinished(remote, stdOut, stdErr, timeout, kill)
        }
        if (!finished) {
            kill.byTimeout = true
            throw CancellationException("Timeout reached. $timeout.")
        }
    }

    /** One poll of [awaitExit]: whether [remote] exited, throwing on cancellation or a passed output cap. */
    private suspend fun pollFinished(
        remote: Process,
        stdOut: Path,
        stdErr: Path,
        timeout: Duration,
        kill: KillCause,
    ): Boolean {
        val finished = remote.waitFor(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
        if (!currentCoroutineContext().isActive) {
            throw CancellationException("Command cancelled after $timeout")
        }
        if (!finished && exceedsOutputCap(stdOut, stdErr, settings.maxOutputBytes)) {
            kill.byCap = true
            throw OutputCapExceededException(
                "Output cap exceeded: ${settings.maxOutputBytes} bytes.",
            )
        }
        return finished
    }

    /**
     * The exited command's code. After a non-zero exit or a lost channel, a pod Kubernetes stopped fails with its reason
     * (re-read up to [KubernetesExecSettings.stopReasonBudgetMs] after a signal exit); a channel lost on a running pod
     * kills the leftover command and fails as [EXEC_CHANNEL_LOST] (ADR-0103).
     */
    private suspend fun exitCodeOf(
        remote: Process,
        env: Map<String, String>,
    ): Int {
        val exit = runCatching { remote.exitValue() }
        // client-java returns, not throws, a negative value when the channel failed or closed without a status.
        val code = exit.getOrNull()?.takeUnless(::isNoExitStatus)
        if (code == 0) return 0
        failIfPodStopped(patient = code in SIGNAL_EXITS)
        if (code != null) return code
        val snap = PodDiagnostics.tryCollect(api, namespace, podName, EXEC_CHANNEL_LOST)
        killLeftoverAfterLostChannel(remote)
        val msg = channelLostMessage(exit.exceptionOrNull(), env, snap)
        onTermination(PodTermination(EXEC_CHANNEL_LOST, msg))
        // No cause: it quotes the exec URL and its argv; msg keeps its class and masked text.
        throw PodFailedDuringExecutionException(EXEC_CHANNEL_LOST, msg, snap.events, null, channelLost = true)
    }

    /**
     * The channel died, not the command, so the command may still be running in the pod: stop it pod-wide
     * before the step fails (ADR-0041), under [NonCancellable] so a cancelled caller cannot skip it. A kill
     * that itself fails is only logged — the step must still fail as a lost channel.
     */
    private suspend fun killLeftoverAfterLostChannel(remote: Process) =
        withContext(NonCancellable) {
            runCatching { podControl.killInsidePod() }
                .onFailure { logger.warn("Failed to kill the leftover command in pod {} after a lost exec channel", podName, it) }
            runCatching { remote.destroyForcibly() }
        }

    /**
     * The one-line step error for a channel lost on a live pod: cause without its exec URL, plus the pod's last event,
     * with credential-length env values masked (ADR-0047 rule 7).
     */
    private fun channelLostMessage(
        cause: Throwable?,
        env: Map<String, String>,
        snap: PodDiagnostics.Snapshot,
    ): String {
        val closed = cause?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "ended without an exit status"
        val text =
            "exec channel to pod $podName was lost while the pod was running: $closed. " +
                (snap.events.lastOrNull() ?: snap.message)
        return execUrlRedactor(env).redact(withoutExecUrl(text)).toOneLine()
    }

    private suspend fun failIfPodStopped(patient: Boolean) {
        val t = (if (patient) awaitPodTermination() else readPodTermination(api, namespace, podName)) ?: return
        onTermination(t)
        val snap = PodDiagnostics.tryCollect(api, namespace, podName, t.reason)
        throw PodFailedDuringExecutionException(t.reason, t.message, snap.events, null, PodStop(t, t.summary(settings.maxRunSeconds)))
    }

    /**
     * Re-reads the pod every [KubernetesExecSettings.stopReasonPollMs] up to
     * [KubernetesExecSettings.stopReasonBudgetMs] until it reports a stop.
     */
    private suspend fun awaitPodTermination(): PodTermination? {
        var waited = 0L
        var t = readPodTermination(api, namespace, podName)
        while (t == null && waited < settings.stopReasonBudgetMs) {
            delay(settings.stopReasonPollMs)
            waited += settings.stopReasonPollMs
            t = readPodTermination(api, namespace, podName)
        }
        return t
    }

    /**
     * Copies one exec stream into [target] on a daemon thread. Past [join]'s bound its file and source are closed and an
     * unopened file is never opened, so a late read cannot reach the artifact or overwrite a marker written after the join.
     */
    private class OutputPump(
        private val source: InputStream,
        private val target: Path,
        filter: OutputLineFilter?,
        /** The stream [target] holds, as the failure reason names it. */
        val stream: String,
    ) {
        private val lock = Any()
        private var file: OutputStream? = null
        private var abandoned = false

        /** Set when the pump lost [target] while not abandoned: the step fails on it (ADR-0063). */
        @Volatile
        var failed = false
            private set

        private val thread =
            Thread {
                try {
                    val raw =
                        synchronized(lock) {
                            if (abandoned) return@Thread
                            target.outputStream().also { file = it }
                        }
                    val out = if (filter != null) LineFilteringOutputStream(raw, filter) else raw
                    out.use { source.copyTo(it) }
                } catch (e: Exception) {
                    logger.warn("Failed to pump pod output to {}", target, e)
                    synchronized(lock) { if (!abandoned) failed = true }
                    // Nobody drains the stream any more: close it so the pod command is not left
                    // blocked on a full buffer until its timeout.
                    runCatching { source.close() }
                }
            }.apply {
                isDaemon = true
                name = "homer-pod-output-pump"
                start()
            }

        fun join(ms: Long) {
            thread.join(ms)
            if (!thread.isAlive) return
            logger.warn("pod output pump for {} still running {} ms after the exec ended", target, ms)
            synchronized(lock) {
                abandoned = true
                runCatching { file?.close() }
            }
            runCatching { source.close() }
        }
    }

    private fun OutputStream.writeAndClose(s: String) {
        write(s.toByteArray(Charsets.UTF_8))
        flush()
    }

    companion object {
        private const val POLL_INTERVAL_MS = 250L
        internal const val SIGNAL_REJECTED = 3

        /**
         * Refuses `$p` unless it is a plain integer above 1: it comes from an agent-writable file, so `kill -INT -1`/`-0`
         * must be unreachable (ADR-0047 rule 2). Shared with the tests, which run it on its own.
         */
        internal const val PGID_GUARD =
            "case \"\$p\" in ''|*[!0-9]*) exit $SIGNAL_REJECTED;; esac; [ \"\$p\" -gt 1 ] || exit $SIGNAL_REJECTED"

        private val SIGNAL_EXITS = setOf(137, 143)
        private val logger = LoggerFactory.getLogger(KubernetesShellExecutor::class.java)
    }
}
