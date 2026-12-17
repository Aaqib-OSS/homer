package homer.app.runners.ssh

import homer.app.infra.PathSafety
import homer.app.runners.BoundedPathSet
import homer.app.runners.DownloadMode
import homer.app.runners.TarStreams
import homer.app.runners.UploadEntry
import homer.app.runners.UploadWalk
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.common.SftpException
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource

/**
 * The transfer bounds: the per-round-trip timeout and the cumulative per-sync-down budgets. A parameter object,
 * so it is exempt from the constructor-width cap (ADR-0082).
 */
data class WorkspaceSyncSettings(
    val transferTimeout: Duration,
    val maxDirEntries: Int = WorkspaceSync.DEFAULT_MAX_DIR_ENTRIES,
    val maxDownloadBytes: Long = TarStreams.DEFAULT_MAX_EXTRACTED_BYTES,
    val maxDownloadEntries: Int = TarStreams.MAX_EXTRACTED_ENTRIES,
    val maxDownloadDuration: Duration = WorkspaceSync.DEFAULT_MAX_DOWNLOAD_DURATION,
)

/**
 * Recursive SFTP transfer over an authenticated [session], on a fresh SftpClient per operation: uploads before a run,
 * downloads after, removes the remote project root on cleanup. Round trips and one sync-down are bounded by
 * [WorkspaceSyncSettings] and the nesting cap (ADR-0064, ADR-0047).
 */
class WorkspaceSync(
    session: ClientSession,
    private val limits: WorkspaceSyncSettings,
    // Test seam: runs after a file's link checks and before its open, so a test can
    // swap the file for a symlink inside that window deterministically.
    internal val beforeLocalOpen: (Path) -> Unit = {},
    // Test seam: MINA's close only enqueues its packet, so no peer can stall the release; an injected
    // client is how a test proves the release is under the deadline.
    internal val openSftp: (ClientSession) -> SftpClient = { SftpClientFactory.instance().createSftpClient(it) },
    // Test seam: the sync-down's overall deadline is measured on this clock.
    internal val downloadTimeSource: TimeSource = TimeSource.Monotonic,
) {
    companion object {
        const val DEFAULT_MAX_DIR_ENTRIES = 100_000

        /** Overall wall clock of one sync-down: per-file deadlines cannot bound a walk of many files. */
        val DEFAULT_MAX_DOWNLOAD_DURATION: Duration = 1.hours

        private val NOFOLLOW_WRITE = PathSafety.NOFOLLOW_WRITE.toTypedArray()

        /**
         * Resolves a remote-supplied entry name against [localDir], accepting only a plain single-segment child: an
         * SFTP listing crosses the runner trust boundary, so `../x` or an absolute name is refused (CWE-22, ADR-0047).
         */
        internal fun containedChild(
            localDir: Path,
            filename: String,
        ): Path {
            if (!isPlainFileName(filename)) {
                throw SecurityException("Remote SFTP entry name '$filename' is not a plain file name")
            }
            val base = localDir.toAbsolutePath().normalize()
            val child = base.resolve(filename).normalize()
            if (child.parent != base) {
                throw SecurityException("Remote SFTP entry name '$filename' resolves outside '$localDir'")
            }
            return child
        }

        /** A single path segment: not empty, not `.` or `..`, and free of separators and NUL. */
        private fun isPlainFileName(filename: String): Boolean =
            filename.isNotEmpty() &&
                filename != "." &&
                filename != ".." &&
                '/' !in filename &&
                '\\' !in filename &&
                '\u0000' !in filename
    }

    private val logger = LoggerFactory.getLogger(WorkspaceSync::class.java)

    private val deadline = SftpTransferDeadline(session, limits.transferTimeout, openSftp, logger)

    private suspend fun <T> withSftp(block: suspend (SftpClient) -> T): T = deadline.withSftp(block = block)

    private suspend fun <T> withTransferTimeout(block: suspend () -> T): T = deadline.withTransferTimeout(block = block)

    suspend fun mkdirs(remoteDir: String) = withSftp { sftp -> withTransferTimeout { sftp.mkdirsIdempotent(remoteDir) } }

    /** Writes [content] to a new owner-only file at [remote], in a parent directory kept owner-only. */
    suspend fun writePrivateFile(
        remote: String,
        content: ByteArray,
    ) = withSftp { sftp ->
        withTransferTimeout {
            sftp.ensurePrivateDir(remote.substringBeforeLast('/'))
            sftp.createPrivateFile(remote, content)
        }
    }

    /** Removes the file at [remote], a missing one included, within [timeout] rather than the transfer timeout. */
    suspend fun removeIfExists(
        remote: String,
        timeout: Duration,
    ) = deadline.withSftp(timeout) { sftp -> deadline.withTransferTimeout(timeout) { sftp.removeIfExists(remote) } }

    /** `lstat`: true when [remotePath] itself is a symbolic link; false when it does not exist. */
    suspend fun isSymlink(remotePath: String): Boolean =
        withSftp { sftp ->
            withTransferTimeout {
                try {
                    sftp.lstat(remotePath).isSymbolicLink
                } catch (e: SftpException) {
                    if (e.status == SftpConstants.SSH_FX_NO_SUCH_FILE || e.status == SftpConstants.SSH_FX_NO_SUCH_PATH) false else throw e
                }
            }
        }

    suspend fun uploadDir(
        localDir: Path,
        remoteDir: String,
        excludes: List<String> = emptyList(),
    ) = withSftp { sftp ->
        // Same refusal as upload(): a symlinked root would walk the link's target (CWE-59).
        if (Files.isSymbolicLink(localDir)) throw SecurityException("upload source '$localDir' is a symlink")
        uploadTree(sftp, localDir, remoteDir, excludes)
    }

    /**
     * Uploads an existing local file or directory to [remote]. In a directory a bare [excludes] name matches at
     * any depth and a leading `/` anchors it to the upload root; a single file gets its remote parent dirs created.
     */
    suspend fun upload(
        local: Path,
        remote: String,
        excludes: List<String> = emptyList(),
    ) = withSftp { sftp ->
        // CWE-59: a symlinked source is refused before any remote effect, since isDirectory()/isRegularFile()
        // follow links; parity with TarStreams.pack (ADR-0042).
        if (Files.isSymbolicLink(local)) throw SecurityException("upload source '$local' is a symlink")
        when {
            local.isDirectory() -> {
                uploadTree(sftp, local, remote, excludes)
            }

            local.isRegularFile() -> {
                // CWE-59: the walk skips a hard link, but a source file named explicitly is refused, as in
                // TarStreams.pack, so it cannot vanish silently.
                if (PathSafety.isHardLinked(local)) throw SecurityException("upload source '$local' is hard-linked")
                remote.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { withTransferTimeout { sftp.mkdirsIdempotent(it) } }
                uploadFile(sftp, local, remote)
            }

            else -> {
                error("upload source does not exist: $local")
            }
        }
    }

    // The walk's entries under [remoteDir]: a directory is created only where the walk descends it, unlike the
    // tar pack's empty entry; containment and the walk's bounds are UploadWalk's (ADR-0042, CWE-59).
    private suspend fun uploadTree(
        sftp: SftpClient,
        localDir: Path,
        remoteDir: String,
        excludes: List<String>,
    ) {
        val entries = UploadWalk.entries(localDir, excludes)
        withTransferTimeout { sftp.mkdirsIdempotent(remoteDir) }
        for (entry in entries) {
            val remote = "$remoteDir/${entry.relative}"
            when (entry) {
                is UploadEntry.Dir -> if (entry.descends) withTransferTimeout { sftp.mkdirsIdempotent(remote) }
                is UploadEntry.File -> uploadFile(sftp, entry.source, remote)
            }
        }
    }

    /**
     * Streams [local], already resolved by the caller, from one handle opened before any remote write. The mode
     * is read by path with `NOFOLLOW_LINKS`, as in `TarStreams.addFile`: java.nio reads no mode on a handle.
     */
    private suspend fun uploadFile(
        sftp: SftpClient,
        local: Path,
        remote: String,
    ) {
        beforeLocalOpen(local)
        // CWE-367: one open with NOFOLLOW_LINKS refuses a symlink swapped in after the caller's checks; an
        // ancestor swap remains (AR-04).
        FileChannel.open(local, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            // CWE-400: bound the transfer so a stalling peer cannot hold resources indefinitely.
            withTransferTimeout { sftp.write(remote).use { out -> Channels.newInputStream(channel).copyTo(out) } }
        }
        try {
            val attrs = withTransferTimeout { sftp.stat(remote) }
            attrs.permissions = TarStreams.posixToMode(local.getPosixFilePermissions(LinkOption.NOFOLLOW_LINKS))
            withTransferTimeout { sftp.setStat(remote, attrs) }
        } catch (e: IOException) {
            logger.warn("Failed to set permissions on uploaded file {}", remote, e)
        }
    }

    suspend fun downloadDir(
        remoteDir: String,
        localDir: Path,
        mode: DownloadMode,
    ) = withSftp { sftp ->
        val budget = downloadBudget()
        if (!withTransferTimeout { remoteExists(sftp, remoteDir) }) return@withSftp
        val materialized = if (mode == DownloadMode.MIRROR) BoundedPathSet(limits.maxDownloadEntries) else null
        downloadDirInto(sftp, remoteDir, localDir, SftpDownloadWalk(localDir, mode, materialized, budget), 0)
        // Prune only after the SFTP walk completes without error — never on a partial/failed transfer,
        // a missing remote dir (the early return above) or a bound trip, which throws out of the walk. ADR-0055.
        if (materialized != null) TarStreams.prune(localDir, materialized)
    }

    /**
     * Downloads a remote file or directory to [local]; a missing remote path is a no-op, as in [downloadDir].
     * [mode] reconciles remote with local content; a single file has no extras, so MIRROR acts as OVERWRITE.
     */
    suspend fun download(
        remote: String,
        local: Path,
        mode: DownloadMode,
    ) = withSftp { sftp ->
        val budget = downloadBudget()
        if (!withTransferTimeout { remoteExists(sftp, remote) }) return@withSftp
        if (withTransferTimeout { sftp.stat(remote) }.isDirectory) {
            val materialized = if (mode == DownloadMode.MIRROR) BoundedPathSet(limits.maxDownloadEntries) else null
            downloadDirInto(sftp, remote, local, SftpDownloadWalk(local, mode, materialized, budget), 0)
            if (materialized != null) TarStreams.prune(local, materialized)
        } else {
            if (mode == DownloadMode.OVERLAY && Files.exists(local)) return@withSftp
            downloadFile(sftp, remote, local, budget)
        }
    }

    // One budget per sync-down: the byte, entry, depth and wall-clock bounds are cumulative over the whole
    // download, where the per-round-trip deadline is not (ADR-0047 rule 4).
    private fun downloadBudget() =
        SftpDownloadBudget(
            limits.maxDownloadBytes,
            limits.maxDownloadEntries,
            UploadWalk.MAX_DEPTH,
            limits.maxDownloadDuration,
            downloadTimeSource,
        )

    /** Streams [remote] to the file [local], refusing a symlink there, live, dangling or swapped in before the open. */
    private suspend fun downloadFile(
        sftp: SftpClient,
        remote: String,
        local: Path,
        budget: SftpDownloadBudget,
    ) {
        budget.checkDeadline(remote)
        local
            .toAbsolutePath()
            .normalize()
            .parent
            ?.let { Files.createDirectories(it) }
        PathSafety.assertSingleFileTarget(local)
        beforeLocalOpen(local)
        // CWE-400: bound the transfer so a stalling peer cannot hold resources indefinitely, and the
        // sync-down so one file cannot outrun its byte ceiling (ADR-0047 rule 4).
        withTransferTimeout {
            sftp.read(remote).use { input ->
                Files.newOutputStream(local, *NOFOLLOW_WRITE).use { budget.copy(input, it, remote) }
            }
        }
    }

    /** One sync-down's walk: the destination root, the mode, the paths recorded so far and the cumulative budget. */
    private data class SftpDownloadWalk(
        val root: Path,
        val mode: DownloadMode,
        val materialized: MutableSet<Path>?,
        val budget: SftpDownloadBudget,
    ) {
        /** Records [child]'s path relative to the walk root, or nothing when the walk records no paths. */
        fun record(child: Path) {
            materialized?.add(root.toAbsolutePath().normalize().relativize(child.toAbsolutePath().normalize()))
        }
    }

    private suspend fun downloadDirInto(
        sftp: SftpClient,
        remoteDir: String,
        localDir: Path,
        walk: SftpDownloadWalk,
        depth: Int,
    ) {
        walk.budget.checkDeadline(remoteDir)
        if (!withTransferTimeout { remoteExists(sftp, remoteDir) }) return
        Files.createDirectories(localDir)
        // CWE-400: cap the listing to prevent heap exhaustion from a hostile peer.
        val entries = mutableListOf<SftpClient.DirEntry>()
        withTransferTimeout {
            for (entry in sftp.readDir(remoteDir)) {
                if (entries.size >= limits.maxDirEntries) {
                    throw IOException("remote readDir cap of ${limits.maxDirEntries} entries exceeded")
                }
                entries.add(entry)
            }
        }
        for (entry in entries) {
            val fn = entry.filename
            if (fn == "." || fn == "..") continue
            val remoteChild = "$remoteDir/$fn"
            // CWE-400, CWE-770: the walk's cumulative bounds are checked before the entry is opened or
            // recorded, so a hostile tree is abandoned rather than half-copied (ADR-0047 rule 4).
            walk.budget.checkDeadline(remoteChild)
            walk.budget.countEntry(remoteChild)
            // CWE-22, CWE-59: containedChild is lexical, so PathSafety adds a realpath check, used only as a check:
            // the walk, its writes and `materialized` stay lexical, like prune() (ADR-0055).
            val localChild = containedChild(localDir, fn)
            PathSafety.assertContained(walk.root, localChild)
            // CWE-59: assertContained resolves past a dangling link, which the write below follows (ADR-0055).
            PathSafety.assertDanglingLinkContained(walk.root, localChild)
            walk.record(localChild)
            if (entry.attributes.isDirectory) {
                // CWE-674: nesting stops where the upload walk stops, so no remote tree can grow the stack.
                walk.budget.checkDepth(depth, remoteChild)
                downloadDirInto(sftp, remoteChild, localChild, walk, depth + 1)
            } else {
                if (walk.mode == DownloadMode.OVERLAY && Files.exists(localChild)) {
                    // OVERLAY: keep locally-streamed files (e.g. cmd_N.out); only
                    // pull remote files that don't already exist locally.
                    continue
                }
                // CWE-400: bound the transfer so a stalling peer cannot hold resources indefinitely.
                withTransferTimeout {
                    sftp.read(remoteChild).use { input ->
                        Files.newOutputStream(localChild).use { walk.budget.copy(input, it, remoteChild) }
                    }
                }
            }
        }
    }

    suspend fun removeRecursively(remoteDir: String) = withSftp { sftp -> withTransferTimeout { removeRecursivelyIn(sftp, remoteDir) } }

    private fun removeRecursivelyIn(
        sftp: SftpClient,
        remoteDir: String,
    ) {
        if (!remoteExists(sftp, remoteDir)) return
        for (entry in sftp.readDir(remoteDir)) {
            val fn = entry.filename
            if (fn == "." || fn == "..") continue
            val child = "$remoteDir/$fn"
            if (entry.attributes.isDirectory) removeRecursivelyIn(sftp, child) else sftp.remove(child)
        }
        sftp.rmdir(remoteDir)
    }
}
