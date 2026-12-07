package homer.app.runners.ssh

import homer.app.exceptions.OutputCapExceededException
import homer.app.infra.ExecOutput
import homer.app.infra.ExecRequest
import homer.app.infra.FileOperations
import homer.app.infra.LocalFileOperations
import homer.app.infra.ShellExecutor
import homer.app.models.ExtraUploadSpec
import homer.app.models.assertSafeRemoteRoot
import homer.app.runners.DownloadMode
import homer.app.runners.RemotePathTranslator
import homer.app.runners.RunnerSession
import homer.app.runners.sessionSpecText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.apache.sshd.client.session.ClientSession
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.minutes

/** The remote path layout a session resolves against: the workspace root, the project root and the workdir. */
data class SshRemoteLayout(
    val remoteWorkspaceRoot: String,
    val remoteProjectRoot: String,
    val remoteWorkdir: String,
)

/**
 * One SSH run's payload: who it belongs to ([runnerAlias]), how remote paths map ([translator]), and the excludes
 * and uploads it carries. A parameter object, so it is exempt from the constructor-width cap (ADR-0082).
 */
data class SshSessionSpec(
    val runnerAlias: String,
    val translator: RemotePathTranslator,
    val initialEnv: Map<String, String>,
    val syncExcludes: List<String>,
    val extraUploads: List<ExtraUploadSpec> = emptyList(),
) {
    /** Env names only: the values may be secrets, and a generated `toString` would carry them (ADR-0047 rule 7). */
    override fun toString(): String = sessionSpecText("SshSessionSpec", runnerAlias, translator, initialEnv, syncExcludes, extraUploads)
}

/**
 * SSH mechanism primitives over an authenticated [session]: SFTP transfer
 * via [WorkspaceSync], remote paths resolved against [SshRemoteLayout.remoteProjectRoot].
 * Sync policy (what/when) lives in AgentExecutor — see ADR-0033.
 */
class SshRunnerSession(
    private val session: ClientSession,
    override val shell: ShellExecutor,
    private val sync: WorkspaceSync,
    private val layout: SshRemoteLayout,
    private val spec: SshSessionSpec,
    private val fileOperations: FileOperations = LocalFileOperations(),
) : RunnerSession {
    override val runnerAlias: String get() = spec.runnerAlias
    override val extraUploads: List<ExtraUploadSpec> get() = spec.extraUploads

    private val closed = AtomicBoolean(false)

    override suspend fun createWorkspace(): Map<String, String> =
        withContext(Dispatchers.IO) {
            sync.mkdirs(layout.remoteProjectRoot)
            // Every command cd's into the workdir, and a runnerCmd check may run before any upload.
            sync.mkdirs(layout.remoteWorkdir)
            spec.translator.overrides(spec.initialEnv) +
                extraUploads.mapNotNull { upload -> upload.env?.let { it to "${layout.remoteProjectRoot}/${upload.remote}" } }
        }

    override suspend fun upload(
        local: Path,
        remoteRelative: String,
        excludes: List<String>,
    ) = withContext(Dispatchers.IO) {
        sync.upload(local, remotePath(remoteRelative), spec.syncExcludes + excludes)
    }

    override suspend fun download(
        remoteRelative: String,
        local: Path,
        mode: DownloadMode,
    ) = withContext(Dispatchers.IO) {
        sync.download(remotePath(remoteRelative), local, mode = mode)
    }

    /**
     * One `rm -rf` over the exec channel, run from [layout.remoteWorkdir] inside the tree, which POSIX allows. The SFTP
     * walk is the fallback on a non-zero exit, a transport error, a timeout or an output-cap abort (ADR-0067).
     */
    override suspend fun cleanWorkspace() =
        withContext(Dispatchers.IO) {
            // CWE-732: the composed root is the one string that reaches `rm -rf`; one that is not absolute,
            // normalized and two segments deep refuses the sweep, rm and walk alike (ADR-0067).
            assertSafeRemoteRoot("remote project root", layout.remoteProjectRoot, minDepth = 2)
            assertNoSymlinkComponentsBelowRoot()
            if (!removeViaShell()) sync.removeRecursively(layout.remoteProjectRoot)
        }

    /**
     * Refuses the sweep when a component below [layout.remoteWorkspaceRoot] is a symlink, which path resolution in `rm -rf`
     * would follow (CWE-59). The `lstat`s and the removal are separate round trips: their same-UID race is AR-11 (ADR-0067).
     */
    private suspend fun assertNoSymlinkComponentsBelowRoot() {
        val root = layout.remoteWorkspaceRoot.trimEnd('/')
        if (!layout.remoteProjectRoot.startsWith("$root/")) {
            throw SecurityException("remote project root '${layout.remoteProjectRoot}' is not below remoteWorkspaceRoot '$root'")
        }
        var current = root
        for (segment in layout.remoteProjectRoot.removePrefix("$root/").split('/')) {
            current = "$current/$segment"
            if (sync.isSymlink(current)) {
                throw SecurityException("remote path component '$current' is a symlink; refusing to remove '${layout.remoteProjectRoot}'")
            }
        }
    }

    @Suppress("SuspendFunSwallowedCancellation") // rethrows a caller's cancellation; the shell's own timeout falls back
    private suspend fun removeViaShell(): Boolean {
        val out = Files.createTempFile("homer-ssh-clean", ".out")
        val err = Files.createTempFile("homer-ssh-clean", ".err")
        return try {
            val result =
                shell.cmd(
                    ExecRequest(command = listOf("rm", "-rf", "--", layout.remoteProjectRoot), timeout = CLEAN_TIMEOUT),
                    ExecOutput(stdOut = out, stdErr = err),
                )
            if (result.exitCode != 0) {
                logger.warn(
                    "rm -rf {} exited {} — falling back to the SFTP walk: {}",
                    layout.remoteProjectRoot,
                    result.exitCode,
                    errSummary(err),
                )
            }
            result.exitCode == 0
        } catch (e: OutputCapExceededException) {
            logger.warn("rm -rf {} exceeded the output cap — falling back to the SFTP walk: {}", layout.remoteProjectRoot, e.message)
            false
        } catch (e: CancellationException) {
            // SshShellExecutor signals its own timeout as a CancellationException: only a cancelled caller
            // rethrows, and a timeout falls back to the walk (ADR-0067).
            if (!currentCoroutineContext().isActive) throw e
            logger.warn("rm -rf {} timed out after {} — falling back to the SFTP walk", layout.remoteProjectRoot, CLEAN_TIMEOUT)
            false
        } catch (e: Exception) {
            logger.warn("rm -rf {} failed — falling back to the SFTP walk: {}", layout.remoteProjectRoot, e.message)
            false
        } finally {
            runCatching { Files.deleteIfExists(out) }
            runCatching { Files.deleteIfExists(err) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { session.close() }
    }

    /** The tail of the executor-written stderr temp file; a linked, non-regular or oversized file reads as empty. */
    private fun errSummary(err: Path): String {
        val text = fileOperations.readTextBounded(err, MAX_ERR_SUMMARY_BYTES) ?: return ""
        return text.trim().take(500)
    }

    private fun remotePath(relative: String): String =
        if (relative == "." || relative.isEmpty()) layout.remoteProjectRoot else "${layout.remoteProjectRoot}/${relative.trimStart('/')}"

    companion object {
        private val logger = LoggerFactory.getLogger(SshRunnerSession::class.java)

        /** Generous for an `rm -rf`; the fallback walk shares one transfer-deadline window (ADR-0064). */
        private val CLEAN_TIMEOUT = 10.minutes

        /** The log line keeps 500 chars, so a stderr far past that is refused rather than read (ADR-0047 rule 4). */
        private const val MAX_ERR_SUMMARY_BYTES: Long = 64L * 1024
    }
}
