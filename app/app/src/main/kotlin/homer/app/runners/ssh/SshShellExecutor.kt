package homer.app.runners.ssh

import homer.app.exceptions.OutputCapExceededException
import homer.app.exceptions.SshConnectionLostException
import homer.app.exceptions.SshExecRefusedException
import homer.app.exceptions.SshUnknownExitSignalException
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.KillCause
import homer.app.infra.LineFilteringOutputStream
import homer.app.infra.ShellExecutor
import homer.app.infra.appendKillNotices
import homer.app.models.CommandResult
import homer.app.runners.RemoteEnvFile
import homer.app.runners.exceedsOutputCap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.apache.sshd.client.channel.ChannelExec
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.channel.exception.SshChannelOpenException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Path
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.outputStream
import kotlin.time.Duration

/**
 * The executor's settings: the remote env-file directory and the process-group reaping knobs.
 */
data class SshExecSettings(
    val envDir: String,
    val maxOutputBytes: Long = Long.MAX_VALUE,
    val reapProcessGroup: Boolean = false,
    val reapDir: String? = null,
)

/**
 * Runs each command in its own SSH exec channel, argv kept by [RemoteCommandBuilder] and env in a file under
 * [SshExecSettings.envDir] written over [sync], under KubernetesShellExecutor's timeout, cancellation and output-cap
 * contract. With [SshExecSettings.reapProcessGroup] the command leads its own group, killed over a control channel first (ADR-0041).
 */
class SshShellExecutor(
    private val session: ClientSession,
    private val remoteWorkdir: String,
    private val sync: WorkspaceSync,
    private val settings: SshExecSettings,
) : ShellExecutor {
    private val reapCounter = AtomicLong(0)

    override suspend fun cmd(
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult =
        withContext(Dispatchers.IO) {
            // Non-null exactly when the command reaps its process group.
            val pgidFile =
                if (settings.reapProcessGroup && settings.reapDir != null) {
                    "${settings.reapDir}/cmd-${reapCounter.incrementAndGet()}.pgid"
                } else {
                    null
                }
            val envFile = if (request.env.isNotEmpty()) RemoteEnvFile.render(settings.envDir, request.env) else null
            RemoteEnvFile.removingUnlessSucceeded(envFile?.path, ::removeEnvFile) {
                envFile?.let { sync.writePrivateFile(it.path, it.content) }
                execOnChannel(remoteCommand(request.command, envFile?.path, pgidFile), pgidFile, request, output)
            }
        }

    /**
     * Runs [remoteCmd], [request]'s command as the remote shell gets it, on a new exec channel; a timeout, cap or
     * cancellation reaps [pgidFile]'s group first.
     */
    private suspend fun execOnChannel(
        remoteCmd: String,
        pgidFile: String?,
        request: ExecRequest,
        output: ExecOutput,
    ): CommandResult {
        val channel = session.createExecChannel(remoteCmd)
        // use{} closes the channel on every path; the catch below closes it forcibly first, and the
        // graceful close after that is idempotent.
        return channel.use {
            val rawOut: OutputStream = output.stdOut.outputStream()
            val filteredOut: OutputStream =
                if (output.stdOutFilter !=
                    null
                ) {
                    LineFilteringOutputStream(rawOut, output.stdOutFilter)
                } else {
                    rawOut
                }
            filteredOut.use { out ->
                output.stdErr.outputStream().use { err ->
                    channel.setOut(out)
                    channel.setErr(err)
                    if (request.stdIn != null) {
                        channel.setIn(ByteArrayInputStream(request.stdIn.toByteArray(Charsets.UTF_8)))
                    }
                    openChannel(channel)

                    val kill = KillCause()
                    try {
                        awaitClose(channel, output.stdOut, output.stdErr, request.timeout, kill)
                    } catch (e: Throwable) {
                        withContext(NonCancellable) {
                            // Reap the command's own group before closing the channel: neither the close nor an
                            // SSH signal reaches a group outside the session's own (ADR-0041).
                            reapOnStop(pgidFile, kill, request.interruptGrace)
                            runCatching { channel.close(true) }
                            appendKillNotices(output.stdErr, kill, request.timeout, settings.maxOutputBytes)
                        }
                        throw e
                    }

                    commandResult(channel, output.stdOut, output.stdErr)
                }
            }
        }
    }

    private suspend fun removeEnvFile(envFile: String) {
        sync.removeIfExists(envFile, RemoteEnvFile.REMOVE_TIMEOUT)
    }

    /** The remote argv for [command]: the reaping launcher when the command reports its own group. */
    private fun remoteCommand(
        command: List<String>,
        envFile: String?,
        pgidFile: String?,
    ): String =
        if (pgidFile != null) {
            RemoteCommandBuilder.buildReaping(remoteWorkdir, envFile, command, pgidFile)
        } else {
            RemoteCommandBuilder.build(remoteWorkdir, envFile, command)
        }

    /**
     * The channel's exit status as the result, else 128 + n for a command the remote killed with signal n, as the
     * local runner reports it; a channel closed with neither fails the step ([noExitStatus]).
     */
    private fun commandResult(
        channel: ChannelExec,
        stdOut: Path,
        stdErr: Path,
    ): CommandResult {
        val exit =
            channel.exitStatus
                ?: channel.exitSignal?.let(::signalExitCode)
                ?: throw noExitStatus()
        return CommandResult(exitCode = exit, stdOut = stdOut, stdErr = stdErr)
    }

    /**
     * Opens [channel], bounded by [OPEN_TIMEOUT_MS] for the handshake phase alone, distinct from the
     * command's own `timeout`. Only the server's open rejection is a refusal (W-021); a timeout or a
     * dropped handshake is a lost connection — either answer's own text quotes the command, so neither is reported.
     */
    private fun openChannel(channel: ChannelExec) {
        try {
            channel.open().verify(OPEN_TIMEOUT_MS)
        } catch (_: SshChannelOpenException) {
            throw SshExecRefusedException()
        } catch (_: IOException) {
            throw SshConnectionLostException("SSH channel open failed")
        }
    }

    private fun signalExitCode(signal: String): Int {
        val number =
            SshExitSignals.number(signal)
                ?: throw unknownSignal(signal)
        return 128 + number
    }

    /** A signal name that is not RFC 4254's is untrustworthy on a session that is gone, so it reads as a lost connection. */
    private fun unknownSignal(signal: String): RuntimeException =
        if (session.isOpen && !session.isClosing) {
            SshUnknownExitSignalException(SshExitSignals.quotable(signal))
        } else {
            SshConnectionLostException("SSH channel closed with an unreadable exit signal")
        }

    /**
     * A channel that yields no exit status on a session still open was refused by the server — MINA
     * closes it without a state of its own, leaving the session as the only signal (W-021) — while a
     * session that is gone or closing is a lost connection.
     */
    private fun noExitStatus(): RuntimeException =
        if (session.isOpen && !session.isClosing) {
            SshExecRefusedException()
        } else {
            SshConnectionLostException("SSH channel closed without an exit status")
        }

    /**
     * Interrupts then kills the remote group the command self-reported, when it has one and reaping
     * is on: only a timeout stop carries [interruptGrace] (ADR-0108); a cap kill or a caller
     * cancellation keeps the immediate SIGKILL.
     */
    private fun reapOnStop(
        pgidFile: String?,
        kill: KillCause,
        interruptGrace: Duration?,
    ) {
        if (pgidFile == null) return
        val grace = if (kill.byTimeout) interruptGrace else null
        runCatching { reapRemoteGroup(pgidFile, grace) }
    }

    /**
     * Waits until [channel] closes; throws on cancellation, on [timeout], or when the output passes
     * the cap, setting [kill]'s matching flag first.
     */
    private suspend fun awaitClose(
        channel: ChannelExec,
        stdOut: Path,
        stdErr: Path,
        timeout: Duration,
        kill: KillCause,
    ) {
        val start = System.currentTimeMillis()
        var closed = false
        while (!closed && System.currentTimeMillis() - start < timeout.inWholeMilliseconds) {
            closed = pollClosed(channel, stdOut, stdErr, timeout, kill)
        }
        if (!closed) {
            kill.byTimeout = true
            throw CancellationException("Timeout reached. $timeout.")
        }
        // MINA has flushed all output by CLOSED, so a command that passed the cap after the last poll fails
        // here too; only a filtered stdout's last partial line lands later, when its stream closes.
        if (exceedsOutputCap(stdOut, stdErr, settings.maxOutputBytes)) {
            kill.byCap = true
            throw OutputCapExceededException("Output cap exceeded: ${settings.maxOutputBytes} bytes.")
        }
    }

    /** One poll of [awaitClose]: whether [channel] closed, throwing on cancellation or a passed output cap. */
    private suspend fun pollClosed(
        channel: ChannelExec,
        stdOut: Path,
        stdErr: Path,
        timeout: Duration,
        kill: KillCause,
    ): Boolean {
        val events =
            channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), POLL_INTERVAL_MS)
        val closed = events.contains(ClientChannelEvent.CLOSED)
        if (!currentCoroutineContext().isActive) {
            throw CancellationException("Command cancelled after $timeout")
        }
        if (!closed && exceedsOutputCap(stdOut, stdErr, settings.maxOutputBytes)) {
            kill.byCap = true
            throw OutputCapExceededException("Output cap exceeded: ${settings.maxOutputBytes} bytes.")
        }
        return closed
    }

    /**
     * Over a fresh control channel, SIGKILLs the group the command recorded in [pgidFile], or with [interruptGrace]
     * SIGINTs it, waits the grace, then SIGKILLs it. Only a plain integer pgid above 1 is signalled, never `-1`;
     * a missing or invalid file signals nothing, and the caller ignores a failed kill (ADR-0041).
     */
    private fun reapRemoteGroup(
        pgidFile: String,
        interruptGrace: Duration?,
    ) {
        val script =
            if (interruptGrace != null) {
                RemoteCommandBuilder.buildReapInterrupt(pgidFile, interruptGrace.inWholeSeconds)
            } else {
                RemoteCommandBuilder.buildReapKill(pgidFile)
            }
        val kill = session.createExecChannel(script)
        kill.use {
            it.open().verify(OPEN_TIMEOUT_MS)
            it.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), REAP_TIMEOUT_MS + (interruptGrace?.inWholeMilliseconds ?: 0L))
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 250L
        private const val OPEN_TIMEOUT_MS = 10_000L
        private const val REAP_TIMEOUT_MS = 5_000L
    }
}
