package homer.app.runners.kubernetes

import homer.app.exceptions.CommandExecutionException
import homer.app.exceptions.PodFailedDuringExecutionException
import homer.app.exceptions.PodStop
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.KillCause
import homer.app.infra.ShellExecutor
import homer.app.models.CommandResult
import homer.app.models.ExecLoss
import homer.app.models.PodTermination
import homer.app.runners.RemoteEnvFile
import homer.app.runners.RemoteShell
import io.kubernetes.client.openapi.apis.CoreV1Api
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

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
    /** Opt-in: re-run a command whose exec channel was lost before it started (ADR-0103 amendment). */
    val retryUnstartedExec: Boolean = false,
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
    private val exitWait = PodExitWait(settings.maxOutputBytes)
    private val stdInFeeder = PodStdinFeeder(settings.pumpJoinMs)

    /**
     * Claims of commands that returned an exit status, removed by the next launch's wrapper; one executor lives per
     * session, and a claim Homer won or could not answer for is never listed, so it stays for that session (ADR-0103).
     */
    private val finishedClaims = mutableListOf<String>()

    /** Re-execs this session has spent, against [MAX_UNSTARTED_REEXECS_PER_SESSION]. */
    private var reexecsUsed = 0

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
                runStep(envFile, pgidFile, request, output)
            }
        }

    /**
     * The env upload and the execs one step takes, bounded to one re-exec per step and
     * [MAX_UNSTARTED_REEXECS_PER_SESSION] per session: with the opt-in a channel lost before the launcher took its
     * claim is re-exec'd on a fresh claim, since the lost attempt never ran the argv (ADR-0103).
     */
    private suspend fun runStep(
        envFile: RemoteEnvFile?,
        pgidFile: String?,
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult {
        val deadline = System.currentTimeMillis() + request.timeout.inWholeMilliseconds
        var timeout = request.timeout
        var reexecs = 0
        while (true) {
            uploadEnvFile(envFile, request.env, output)
            val claim = if (settings.retryUnstartedExec) podControl.claimFor(request.env) else null
            val attempt = launch(request.command, envFile?.path, pgidFile, claim)
            try {
                val result = execInPod(attempt, request, output, timeout)
                recordFinishedClaim(attempt)
                return result
            } catch (lost: UnstartedExecLost) {
                // Recorded whichever way this ends: the re-exec runs the argv the lost attempt never did (ADR-0103).
                val loss = lossOf(lost.ending, request.env, output)
                if (reexecs >= MAX_REEXECS_PER_STEP || reexecsUsed >= MAX_UNSTARTED_REEXECS_PER_SESSION) {
                    lostChannelFailure(lost.lostCause, request.env, lost.snap, launched = false, lead = LOST_BEFORE_LAUNCH, loss)
                }
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                // A re-exec without the time for one exit poll can only die as a timeout, with the
                // pod-wide kill the claim just disproved; fail it as the loss it is (ADR-0103 amendment).
                if (remaining < PodExitWait.POLL_INTERVAL_MS) {
                    lostChannelFailure(lost.lostCause, request.env, lost.snap, launched = false, lead = LOST_BEFORE_LAUNCH, loss)
                }
                reexecs++
                reexecsUsed++
                logger.warn(
                    "Exec channel to pod {} was lost before the command launched; re-running it ({}/{} this session)",
                    podName,
                    reexecsUsed,
                    MAX_UNSTARTED_REEXECS_PER_SESSION,
                )
                timeout = remaining.milliseconds
            }
        }
    }

    /**
     * Lists [attempt]'s claim for removal once its launcher returned an exit status: the exec has ended, so no launcher
     * of the attempt is still in flight behind the claim, and the next launch `rmdir`s it — the earlier claims this
     * attempt's own wrapper removed leave the list. A claim Homer won or could not answer for stays for the session (ADR-0103).
     */
    private fun recordFinishedClaim(attempt: Launch) {
        val claim = attempt.claim ?: return
        finishedClaims.clear()
        finishedClaims += claim
    }

    /**
     * Uploads [envFile], re-sending it when the channel died mid-transfer: the write is idempotent, so the next
     * attempt writes the same bytes, bounded to [ENV_UPLOAD_ATTEMPTS] attempts (ADR-0103 amendment); the warnings name
     * the directory, never the file's content (ADR-0047 rule 7).
     */
    private suspend fun uploadEnvFile(
        envFile: RemoteEnvFile?,
        env: Map<String, String>,
        output: ExecOutput,
    ) {
        if (envFile == null) return
        var attempt = 0
        while (true) {
            try {
                sync.writePrivateFile(envFile.path, envFile.content)
                return
            } catch (e: LostTransferChannelException) {
                lossOf(e.ending, env, output)
                attempt++
                if (attempt >= ENV_UPLOAD_ATTEMPTS) {
                    throw LostTransferChannelException(
                        "${e.message}; the command was not launched after $ENV_UPLOAD_ATTEMPTS attempts",
                        e,
                    )
                }
                val backoffMs = ENV_UPLOAD_BACKOFF_MS[attempt - 1]
                logger.warn(
                    "Env file upload to {} lost its exec channel (attempt {}/{}); retrying in {} ms",
                    envFile.path.substringBeforeLast('/'),
                    attempt,
                    ENV_UPLOAD_ATTEMPTS,
                    backoffMs,
                )
                delay(backoffMs)
            }
        }
    }

    /** The exec for [command]: in its own process group with a [pgidFile], else via the env launcher for an [envFile]. */
    private fun launch(
        command: List<String>,
        envFile: String?,
        pgidFile: String?,
        claim: String?,
    ): Launch {
        val inner =
            when {
                pgidFile != null -> podControl.groupLaunch(pgidFile, envFile, command)
                envFile != null -> listOf("sh", "-c", RemoteShell.sourceThenExec("\$0"), envFile) + command
                else -> command
            }
        // The claim wrapper runs outside the env launcher and the argv alike, so it takes the claim first.
        val argv = if (claim == null) inner else podControl.claimLaunch(claim, finishedClaims, inner)
        return Launch(argv, command.first(), pgidFile, claim)
    }

    /** Runs [launch] on a new exec channel under [timeout], the cancellation and output-cap contract. */
    @Suppress("SuspendFunSwallowedCancellation") // aborts under NonCancellable and rethrows
    private suspend fun execInPod(
        launch: Launch,
        request: ExecRequest,
        output: ExecOutput,
        timeout: Duration,
    ): CommandResult =
        coroutineScope {
            val exec = startExec(launch, request, output)
            val remote = exec.remote

            // Mirror the LocalShellExecutor contract — cancellation and timeout
            // must propagate to the caller.
            val kill = KillCause()
            try {
                exitWait.await(remote, output.stdOut, output.stdErr, timeout, kill)
            } catch (e: Throwable) {
                withContext(NonCancellable) { abort(exec, kill, launch, request, output.stdErr) }
                throw e
            }
            exec.stdInJob?.let { stdInFeeder.join(remote, it) }
            // Bounded: a background child in the pod can hold the exec stream open past the
            // command's exit. Past the bound the pumps close their files, so the cap check is final.
            exec.pumps.forEach { it.join(settings.pumpJoinMs) }

            exitWait.failIfOverCap(output.stdOut, output.stdErr)

            // A pump that lost its artifact fails the step whatever the command's exit code: an
            // output that fit the exec buffer leaves a clean exit behind a lost stream (ADR-0063).
            val lost = exec.pumps.firstOrNull { it.failed }
            if (lost != null) {
                throw CommandExecutionException("${lost.stream} could not be written", -1, launch.executable)
            }

            CommandResult(
                exitCode = exitCodeOf(remote, launch, request.env, output),
                stdOut = output.stdOut,
                stdErr = output.stdErr,
            )
        }

    /** Starts [launch]'s exec, then its stdout and stderr pumps and, when [request] has stdin, the job feeding it. */
    private fun CoroutineScope.startExec(
        launch: Launch,
        request: ExecRequest,
        output: ExecOutput,
    ): RunningExec {
        val remote = execClient.start(namespace, podName, launch.argv, stdin = request.stdIn != null)
        val outPump = PodOutputPump(remote.inputStream, output.stdOut, output.stdOutFilter, "stdout")
        val errPump = PodOutputPump(remote.errorStream, output.stdErr, filter = null, stream = "stderr")
        return RunningExec(remote, listOf(outPump, errPump), request.stdIn?.let { stdInFeeder.feed(this, remote, it) })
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
     * The exited command's code: a lost channel on a running pod kills the leftover command and fails as
     * [EXEC_CHANNEL_LOST] (ADR-0103), except with the opt-in, where a [Launch.claim] the pod still lacks is thrown to
     * [runStep] to re-exec — any other answer, a taken claim included, is read as launched, so the step kills.
     */
    private suspend fun exitCodeOf(
        remote: Process,
        launch: Launch,
        env: Map<String, String>,
        output: ExecOutput,
    ): Int {
        val exit = runCatching { remote.exitValue() }
        // client-java returns, not throws, a negative value when the channel failed or closed without a status.
        val code = exit.getOrNull()?.takeUnless(::isNoExitStatus)
        if (code == 0) return 0
        failIfPodStopped(patient = code in SIGNAL_EXITS)
        if (code != null) return code
        // Read before any destroy: the probe's first ending wins, so Homer's own close must come after it (ADR-0103).
        val ending = remote.execEnding()
        val snap = PodDiagnostics.tryCollect(api, namespace, podName, EXEC_CHANNEL_LOST)
        val claim = launch.claim
        val check = claim?.let { podControl.claimCheck(it) }
        if (claim != null && check == PodProcessControl.CLAIM_UNTAKEN) {
            // The claim check created the claim, so a launcher still in flight exits 125 instead of running the argv.
            runCatching { remote.destroyForcibly() }
            throw UnstartedExecLost(claim, exit.exceptionOrNull(), snap, ending)
        }
        killLeftoverAfterLostChannel(remote)
        val lead =
            when {
                claim == null -> LOST_POD_RUNNING
                check == PodProcessControl.CLAIM_EXISTS -> LOST_COMMAND_RUNNING
                else -> LOST_UNKNOWN
            }
        lostChannelFailure(
            exit.exceptionOrNull(),
            env,
            snap,
            if (check == PodProcessControl.CLAIM_EXISTS) true else null,
            lead,
            lossOf(ending, env, output),
        )
    }

    /** The loss [ending] describes, recorded on [output]'s sink and returned for the termination that carries it. */
    private fun lossOf(
        ending: ExecEnding?,
        env: Map<String, String>,
        output: ExecOutput,
    ): ExecLoss? = ending?.toExecLoss(env)?.also(output.execLoss::record)

    /**
     * Fails the step for a channel lost on a live pod: [lead] is the case the message names, [launched] what the run's
     * `runner.termination` records about the command, and the cause is left out — it quotes the exec URL and its argv.
     */
    private suspend fun lostChannelFailure(
        cause: Throwable?,
        env: Map<String, String>,
        snap: PodDiagnostics.Snapshot,
        launched: Boolean?,
        lead: String,
        loss: ExecLoss?,
    ): Nothing {
        val msg = channelLostMessage(cause, env, snap, lead)
        onTermination(PodTermination(EXEC_CHANNEL_LOST, msg, launched, loss))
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
     * The one-line step error for a channel lost on a live pod: [lead] names the case, then the cause without its exec
     * URL and the pod's last event, with credential-length env values masked (ADR-0047 rule 7).
     */
    private fun channelLostMessage(
        cause: Throwable?,
        env: Map<String, String>,
        snap: PodDiagnostics.Snapshot,
        lead: String,
    ): String {
        val closed = cause?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "ended without an exit status"
        val text =
            "exec channel to pod $podName $lead: $closed. " +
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

    companion object {
        internal const val SIGNAL_REJECTED = 3

        /** Attempts one env-file upload spends, and the waits between them (ADR-0103 amendment). */
        internal const val ENV_UPLOAD_ATTEMPTS = 3
        private val ENV_UPLOAD_BACKOFF_MS = longArrayOf(250L, 1_000L)

        /** Bound on the re-execs one session spends on commands whose channel was lost before they started. */
        internal const val MAX_UNSTARTED_REEXECS_PER_SESSION = 3

        /** Bound on the re-execs one step spends: a second loss on the same step is the pod's answer, not bad luck. */
        private const val MAX_REEXECS_PER_STEP = 1

        /** The lead phrases a lost-channel termination message uses, one per case (ADR-0103). */
        private const val LOST_POD_RUNNING = "was lost while the pod was running"
        private const val LOST_COMMAND_RUNNING = "was lost while the command was running"
        private const val LOST_BEFORE_LAUNCH = "was lost before the command launched"
        private const val LOST_UNKNOWN = "was lost; whether the command launched is unknown"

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

/**
 * One exec's [argv] and the step's own [executable], which a step error names instead of the launcher; [claim] is
 * the claim its launcher takes, absent without the opt-in or when the argv needs no wrapper.
 */
private class Launch(
    val argv: List<String>,
    val executable: String,
    val pgidFile: String?,
    val claim: String? = null,
)

/** A lost channel whose claim check proved the launcher never ran the argv, so the opt-in may re-exec it (ADR-0103). */
private class UnstartedExecLost(
    val claim: String,
    val lostCause: Throwable?,
    val snap: PodDiagnostics.Snapshot,
    val ending: ExecEnding?,
) : Exception()

/** An exec in flight: the [remote] process, the pumps copying its stdout then stderr, and the job feeding its stdin. */
private data class RunningExec(
    val remote: Process,
    val pumps: List<PodOutputPump>,
    val stdInJob: Job?,
)
