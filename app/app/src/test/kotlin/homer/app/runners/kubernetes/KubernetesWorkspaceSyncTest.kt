package homer.app.runners.kubernetes

import homer.app.fixtures.waitUnfinished
import homer.app.runners.DownloadMode
import homer.app.runners.TarStreams
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class KubernetesWorkspaceSyncTest {
    // "Remote" execs run locally. COPYFILE_DISABLE stops macOS bsdtar emitting AppleDouble entries for xattr files
    // (a test-host artifact absent on the Linux pods).
    private val localExec =
        KubernetesExecClient { _, _, argv, _ ->
            ProcessBuilder(argv).apply { environment()["COPYFILE_DISABLE"] = "1" }.start()
        }

    private fun sync() = KubernetesWorkspaceSync(localExec, "ns", "pod-1")

    @Test
    fun `mkdirs creates nested directories`(
        @TempDir remote: Path,
    ) {
        sync().mkdirs("$remote/a/b/c")
        assertTrue(Files.isDirectory(remote.resolve("a/b/c")))
    }

    @Test
    fun `directory upload round-trips many small files with excludes and modes`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        repeat(200) { local.resolve("f$it.txt").writeText("v$it") }
        local.resolve("sub/deep").createDirectories()
        local.resolve("sub/deep/nested.txt").writeText("nested")
        local.resolve("sub/.git").createDirectories()
        local.resolve("sub/.git/HEAD").writeText("ref")
        local.resolve(".git").createDirectories()
        local.resolve(".git/config").writeText("x")
        val script = local.resolve("run.sh")
        script.writeText("#!/bin/sh")
        Files.setPosixFilePermissions(
            script,
            PosixFilePermission.entries.toSet() - PosixFilePermission.OTHERS_WRITE - PosixFilePermission.GROUP_WRITE,
        )

        sync().upload(local, "$remote/ws", excludes = listOf(".git"))

        assertEquals("v0", remote.resolve("ws/f0.txt").readText())
        assertEquals("v199", remote.resolve("ws/f199.txt").readText())
        assertEquals("nested", remote.resolve("ws/sub/deep/nested.txt").readText())
        // excludes match by entry name at ANY depth
        assertFalse(Files.exists(remote.resolve("ws/.git")))
        assertFalse(Files.exists(remote.resolve("ws/sub/.git")))
        // executable bit survives (umask 022 keeps 755)
        assertTrue(PosixFilePermission.OWNER_EXECUTE in remote.resolve("ws/run.sh").getPosixFilePermissions())
    }

    @Test
    fun `anchored exclude scopes to the upload root, bare exclude still matches at any depth`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        local.resolve("build").createDirectories()
        local.resolve("build/root.txt").writeText("root-build")
        local.resolve("sub/build").createDirectories()
        local.resolve("sub/build/nested.txt").writeText("nested-build")

        sync().upload(local, "$remote/anchored", excludes = listOf("/build"))
        // anchored exclude only removes the root-level entry
        assertFalse(Files.exists(remote.resolve("anchored/build")))
        assertTrue(Files.exists(remote.resolve("anchored/sub/build/nested.txt")))

        sync().upload(local, "$remote/bare", excludes = listOf("build"))
        // bare exclude keeps matching by entry name at any depth
        assertFalse(Files.exists(remote.resolve("bare/build")))
        assertFalse(Files.exists(remote.resolve("bare/sub/build")))
    }

    @Test
    fun `omitDirEntries omits the top-level directory entry but keeps its contents and a same-named nested dir`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        local.resolve("workdir/nested").createDirectories()
        local.resolve("workdir/out.txt").writeText("workdir-file")
        local.resolve("workdir/nested/deep.txt").writeText("nested-file")
        local.resolve("repo/workdir").createDirectories()
        local.resolve("repo/workdir/inner.txt").writeText("repo-workdir-file")

        // Real tar extraction tee'd to a captured raw stream: an extracted tree can't tell "no dir entry" from
        // "dir entry present", since tar auto-creates missing parents.
        val capturedTar = remote.resolve("captured.tar.gz")
        val client =
            KubernetesExecClient { _, _, argv, _ ->
                if (argv.firstOrNull() == "tar" && argv.contains("-xzf")) {
                    val destDir = argv.last()
                    ProcessBuilder(listOf("sh", "-c", "tee '$capturedTar' | tar -xzf - -C '$destDir'"))
                        .apply { environment()["COPYFILE_DISABLE"] = "1" }
                        .start()
                } else {
                    ProcessBuilder(argv).apply { environment()["COPYFILE_DISABLE"] = "1" }.start()
                }
            }

        KubernetesWorkspaceSync(client, "ns", "pod-1")
            .upload(local, "$remote/ws", omitDirEntries = setOf("workdir"))

        // contents still upload and extract, including under the nested same-named dir
        assertEquals("workdir-file", remote.resolve("ws/workdir/out.txt").readText())
        assertEquals("nested-file", remote.resolve("ws/workdir/nested/deep.txt").readText())
        assertEquals("repo-workdir-file", remote.resolve("ws/repo/workdir/inner.txt").readText())

        val entryNames =
            TarArchiveInputStream(GzipCompressorInputStream(Files.newInputStream(capturedTar))).use { tar ->
                generateSequence { tar.nextEntry }.map { it.name }.toList()
            }
        // the top-level workdir's own directory entry is omitted...
        assertFalse("workdir/" in entryNames)
        assertTrue("workdir/out.txt" in entryNames)
        assertTrue("workdir/nested/" in entryNames)
        assertTrue("workdir/nested/deep.txt" in entryNames)
        // ...while a nested directory that happens to also be named "workdir" keeps its entry
        assertTrue("repo/workdir/" in entryNames)
    }

    @Test
    fun `an explicit exclude beats omitDirEntries — nothing under workdir uploads`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        local.resolve("workdir/nested").createDirectories()
        local.resolve("workdir/out.txt").writeText("workdir-file")
        local.resolve("workdir/nested/deep.txt").writeText("nested-file")

        sync().upload(local, "$remote/ws", excludes = listOf("/workdir"), omitDirEntries = setOf("workdir"))

        // The exclude check returns before the omit branch; were it after, workdir contents would upload and
        // this directory would exist (tar auto-creates parents).
        assertFalse(Files.exists(remote.resolve("ws/workdir")))
    }

    @Test
    fun `single file upload creates remote parent dirs`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        val f = local.resolve("git.sh")
        f.writeText("#!/bin/sh")
        sync().upload(f, "$remote/ws/.homer/scripts/git.sh")
        assertEquals("#!/bin/sh", remote.resolve("ws/.homer/scripts/git.sh").readText())
    }

    @Test
    fun `upload skips a symlink escaping the workspace root`(
        @TempDir local: Path,
        @TempDir remote: Path,
        @TempDir outside: Path,
    ) {
        outside.resolve("secret.txt").writeText("host-secret")
        Files.createSymbolicLink(local.resolve("secret-link"), outside.resolve("secret.txt"))

        sync().upload(local, "$remote/ws")

        assertFalse(Files.exists(remote.resolve("ws/secret-link")))
    }

    @Test
    fun `upload dereferences a symlink that stays inside the workspace root`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        local.resolve("real.txt").writeText("inner-content")
        Files.createSymbolicLink(local.resolve("inner-link"), Path.of("real.txt"))

        sync().upload(local, "$remote/ws")

        assertEquals("inner-content", remote.resolve("ws/inner-link").readText())
    }

    @Test
    fun `download honors OVERLAY and OVERWRITE and is a silent no-op on missing remote`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("artifacts").createDirectories()
        remote.resolve("artifacts/result.txt").writeText("remote")
        remote.resolve("artifacts/cmd_0.out").writeText("remote-out")
        local.resolve("artifacts").createDirectories()
        local.resolve("artifacts/cmd_0.out").writeText("local-streamed")

        sync().download("$remote/artifacts", local.resolve("artifacts"), mode = DownloadMode.OVERLAY)
        assertEquals("remote", local.resolve("artifacts/result.txt").readText())
        // OVERLAY keeps locally-streamed files
        assertEquals("local-streamed", local.resolve("artifacts/cmd_0.out").readText())

        sync().download("$remote/artifacts", local.resolve("artifacts"), mode = DownloadMode.OVERWRITE)
        assertEquals("remote-out", local.resolve("artifacts/cmd_0.out").readText())

        // missing remote path: silent no-op
        sync().download("$remote/nope", local.resolve("nope"), mode = DownloadMode.OVERLAY)
        assertFalse(Files.exists(local.resolve("nope")))
    }

    @Test
    fun `download of a single remote file works`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        remote.resolve("workdir/out.bin").writeText("payload")
        val target = local.resolve("in/out.bin")
        sync().download("$remote/workdir/out.bin", target, mode = DownloadMode.OVERWRITE)
        assertEquals("payload", target.readText())
    }

    @Test
    fun `download of a single dotfile works`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        remote.resolve("workdir/.env").writeText("SECRET=1")
        val target = local.resolve("in/.env")
        sync().download("$remote/workdir/.env", target, mode = DownloadMode.OVERWRITE)
        assertEquals("SECRET=1", target.readText())
    }

    @Test
    fun `single-file download treats MIRROR as OVERWRITE`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        remote.resolve("workdir/out.bin").writeText("remote-payload")
        val target = local.resolve("out.bin")
        target.writeText("stale-local")

        sync().download("$remote/workdir/out.bin", target, mode = DownloadMode.MIRROR)

        assertEquals("remote-payload", target.readText())
    }

    @Test
    fun `MIRROR overwrites a locally existing file with remote content`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        remote.resolve("workdir/out.txt").writeText("remote-content")
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("out.txt").writeText("local-content")

        sync().download("$remote/workdir", localWorkdir, mode = DownloadMode.MIRROR)

        assertEquals("remote-content", localWorkdir.resolve("out.txt").readText())
    }

    @Test
    fun `MIRROR deletes a local extra file and a local extra nested dir`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        remote.resolve("workdir/keep.txt").writeText("remote-keep")
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("keep.txt").writeText("local-keep")
        localWorkdir.resolve("extra.txt").writeText("stale")
        localWorkdir.resolve("extra-dir/nested").createDirectories()
        localWorkdir.resolve("extra-dir/nested/deep.txt").writeText("stale-deep")

        sync().download("$remote/workdir", localWorkdir, mode = DownloadMode.MIRROR)

        assertEquals("remote-keep", localWorkdir.resolve("keep.txt").readText())
        assertFalse(Files.exists(localWorkdir.resolve("extra.txt")))
        assertFalse(Files.exists(localWorkdir.resolve("extra-dir")))
    }

    @Test
    fun `MIRROR does not touch the local dir when the remote dir is missing`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("keep.txt").writeText("untouched")

        sync().download("$remote/nope", localWorkdir, mode = DownloadMode.MIRROR)

        assertEquals("untouched", localWorkdir.resolve("keep.txt").readText())
    }

    @Test
    fun `OVERLAY still keeps existing local files (extras untouched, no prune)`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        remote.resolve("workdir/keep.txt").writeText("remote-keep")
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("keep.txt").writeText("local-keep")
        localWorkdir.resolve("extra.txt").writeText("local-extra")

        sync().download("$remote/workdir", localWorkdir, mode = DownloadMode.OVERLAY)

        assertEquals("local-keep", localWorkdir.resolve("keep.txt").readText())
        assertEquals("local-extra", localWorkdir.resolve("extra.txt").readText())
    }

    @Test
    fun `MIRROR removes a local extra symlink as a link, leaving its outside target untouched`(
        @TempDir local: Path,
        @TempDir remote: Path,
        @TempDir outside: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        remote.resolve("workdir/keep.txt").writeText("remote-keep")
        outside.resolve("target.txt").writeText("outside-content")
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("keep.txt").writeText("local-keep")
        Files.createSymbolicLink(localWorkdir.resolve("stale-link"), outside.resolve("target.txt"))

        sync().download("$remote/workdir", localWorkdir, mode = DownloadMode.MIRROR)

        assertFalse(Files.exists(localWorkdir.resolve("stale-link")))
        assertEquals("outside-content", outside.resolve("target.txt").readText())
    }

    @Test
    fun `MIRROR from an existing but empty remote dir prunes all local extras`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("extra.txt").writeText("stale")
        localWorkdir.resolve("extra-dir/nested").createDirectories()
        localWorkdir.resolve("extra-dir/nested/deep.txt").writeText("stale-deep")

        sync().download("$remote/workdir", localWorkdir, mode = DownloadMode.MIRROR)

        assertFalse(Files.exists(localWorkdir.resolve("extra.txt")))
        assertFalse(Files.exists(localWorkdir.resolve("extra-dir")))
    }

    @Test
    fun `MIRROR does not prune when the tar process exits non-zero`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("extra.txt").writeText("stale-extra")
        val tarBytes =
            ByteArrayOutputStream()
                .also { buf ->
                    GzipCompressorOutputStream(buf).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            val content = "v".toByteArray()
                            val entry = TarArchiveEntry("keep.txt")
                            entry.size = content.size.toLong()
                            tar.putArchiveEntry(entry)
                            tar.write(content)
                            tar.closeArchiveEntry()
                        }
                    }
                }.toByteArray()
        val fakeTarProc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(tarBytes)
                every { errorStream } returns ByteArrayInputStream("boom".toByteArray())
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 1
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") fakeTarProc else localExec.start(ns, pod, argv, stdin)
            }

        assertFailsWith<IllegalStateException> {
            KubernetesWorkspaceSync(client, "ns", "pod-1").download(
                "$remote/workdir",
                localWorkdir,
                mode = DownloadMode.MIRROR,
            )
        }
        // extraction ran (keep.txt was written), but the non-zero exit must abort
        // before prune runs, so the pre-existing extra must survive.
        assertEquals("v", localWorkdir.resolve("keep.txt").readText())
        assertEquals("stale-extra", localWorkdir.resolve("extra.txt").readText())
    }

    @Test
    fun `MIRROR does not prune when the tar stream throws mid-extraction`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("extra.txt").writeText("stale-extra")
        // A complete tar truncated mid-entry simulates a channel dying mid-transfer (network blip, killed pod):
        // the incomplete gzip/tar data makes decompression throw.
        val fullBytes =
            ByteArrayOutputStream()
                .also { buf ->
                    GzipCompressorOutputStream(buf).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            val small = "v".toByteArray()
                            val smallEntry = TarArchiveEntry("keep.txt")
                            smallEntry.size = small.size.toLong()
                            tar.putArchiveEntry(smallEntry)
                            tar.write(small)
                            tar.closeArchiveEntry()
                            val large = ByteArray(50_000) { 'x'.code.toByte() }
                            val largeEntry = TarArchiveEntry("never-finishes.bin")
                            largeEntry.size = large.size.toLong()
                            tar.putArchiveEntry(largeEntry)
                            tar.write(large)
                            tar.closeArchiveEntry()
                        }
                    }
                }.toByteArray()
        val truncatedBytes = fullBytes.copyOf(fullBytes.size / 2)
        val fakeTarProc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(truncatedBytes)
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") fakeTarProc else localExec.start(ns, pod, argv, stdin)
            }

        assertFailsWith<java.io.IOException> {
            KubernetesWorkspaceSync(client, "ns", "pod-1").download(
                "$remote/workdir",
                localWorkdir,
                mode = DownloadMode.MIRROR,
            )
        }
        assertEquals("stale-extra", localWorkdir.resolve("extra.txt").readText())
    }

    @Test
    fun `MIRROR materializes a file's parent chain even without a directory entry for it`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("elsewhere.txt").writeText("stale-elsewhere")
        // A tar stream with "sub/file.txt" and no preceding "sub/" entry: some producers emit it, and per ADR-0055's
        // trust boundary an attacker-replaced pod tar binary could craft it.
        val tarBytes =
            ByteArrayOutputStream()
                .also { buf ->
                    GzipCompressorOutputStream(buf).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            val content = "nested".toByteArray()
                            val entry = TarArchiveEntry("sub/file.txt")
                            entry.size = content.size.toLong()
                            tar.putArchiveEntry(entry)
                            tar.write(content)
                            tar.closeArchiveEntry()
                        }
                    }
                }.toByteArray()
        val fakeTarProc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(tarBytes)
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") fakeTarProc else localExec.start(ns, pod, argv, stdin)
            }

        KubernetesWorkspaceSync(client, "ns", "pod-1").download(
            "$remote/workdir",
            localWorkdir,
            mode = DownloadMode.MIRROR,
        )

        assertEquals("nested", localWorkdir.resolve("sub/file.txt").readText())
        // the dir-entry-less parent ("sub") must not fail DirectoryNotEmptyException
        // during prune, and an extra elsewhere must still be pruned.
        assertFalse(Files.exists(localWorkdir.resolve("elsewhere.txt")))
    }

    @Test
    fun `MIRROR materializes a directory entry's own parent chain even without a directory entry for it`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        val localWorkdir = local.resolve("workdir").createDirectories()
        localWorkdir.resolve("elsewhere.txt").writeText("stale-elsewhere")
        // A tar stream with only "sub/inner/" and no "sub/" entry: the directory-branch twin of the file-entry case
        // above.
        val tarBytes =
            ByteArrayOutputStream()
                .also { buf ->
                    GzipCompressorOutputStream(buf).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            val entry = TarArchiveEntry("sub/inner/")
                            tar.putArchiveEntry(entry)
                            tar.closeArchiveEntry()
                        }
                    }
                }.toByteArray()
        val fakeTarProc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(tarBytes)
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") fakeTarProc else localExec.start(ns, pod, argv, stdin)
            }

        KubernetesWorkspaceSync(client, "ns", "pod-1").download(
            "$remote/workdir",
            localWorkdir,
            mode = DownloadMode.MIRROR,
        )

        assertTrue(Files.isDirectory(localWorkdir.resolve("sub/inner")))
        // the dir-entry-less parent ("sub") must not fail DirectoryNotEmptyException
        // during prune, and an extra elsewhere must still be pruned.
        assertFalse(Files.exists(localWorkdir.resolve("elsewhere.txt")))
    }

    @Test
    fun `download destroys the tar process when extraction fails containment`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        val tarBytes =
            ByteArrayOutputStream()
                .also { buf ->
                    GzipCompressorOutputStream(buf).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            val content = "evil".toByteArray()
                            val entry = TarArchiveEntry("../evil")
                            entry.size = content.size.toLong()
                            tar.putArchiveEntry(entry)
                            tar.write(content)
                            tar.closeArchiveEntry()
                        }
                    }
                }.toByteArray()
        val fakeTarProc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(tarBytes)
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") fakeTarProc else localExec.start(ns, pod, argv, stdin)
            }

        assertFailsWith<SecurityException> {
            KubernetesWorkspaceSync(client, "ns", "pod-1").download(
                "$remote/workdir",
                local.resolve("out"),
                mode = DownloadMode.OVERWRITE,
            )
        }
        verify { fakeTarProc.destroyForcibly() }
    }

    @Test
    fun `download rejects extraction through a pre-existing local symlink`(
        @TempDir local: Path,
        @TempDir remote: Path,
        @TempDir outside: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        Files.createSymbolicLink(local.resolve("evil"), outside)

        val tarBytes =
            ByteArrayOutputStream()
                .also { buf ->
                    GzipCompressorOutputStream(buf).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            val content = "pwned".toByteArray()
                            val entry = TarArchiveEntry("evil/pwn.txt")
                            entry.size = content.size.toLong()
                            tar.putArchiveEntry(entry)
                            tar.write(content)
                            tar.closeArchiveEntry()
                        }
                    }
                }.toByteArray()
        val fakeTarProc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(tarBytes)
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 0
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") fakeTarProc else localExec.start(ns, pod, argv, stdin)
            }

        assertFailsWith<SecurityException> {
            KubernetesWorkspaceSync(client, "ns", "pod-1").download(
                "$remote/workdir",
                local,
                mode = DownloadMode.OVERWRITE,
            )
        }
        assertFalse(Files.exists(outside.resolve("pwn.txt")))
    }

    @Test
    fun `writePrivateFile creates a 0600 file in a new 0700 directory`(
        @TempDir remote: Path,
    ) {
        val dir = remote.resolve(".homer/env")
        val content = "export A='x'\n".repeat(5_000).toByteArray()

        sync().writePrivateFile("$dir/a1.env", content)

        assertEquals(content.toList(), Files.readAllBytes(dir.resolve("a1.env")).toList())
        assertEquals("rw-------", PosixFilePermissions.toString(dir.resolve("a1.env").getPosixFilePermissions()))
        assertEquals("rwx------", PosixFilePermissions.toString(dir.getPosixFilePermissions()))
    }

    @Test
    fun `writePrivateFile tightens an existing directory to 0700 before writing`(
        @TempDir remote: Path,
    ) {
        val dir = remote.resolve("env").createDirectories()
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))

        sync().writePrivateFile("$dir/a1.env", "x".toByteArray())

        assertEquals("rwx------", PosixFilePermissions.toString(dir.getPosixFilePermissions()))
        assertEquals("rw-------", PosixFilePermissions.toString(dir.resolve("a1.env").getPosixFilePermissions()))
    }

    @Test
    fun `writePrivateFile refuses a symlinked directory and writes nothing through it`(
        @TempDir remote: Path,
    ) {
        val elsewhere = remote.resolve("elsewhere").createDirectories()
        Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwxr-xr-x"))
        val link = Files.createSymbolicLink(remote.resolve("env"), elsewhere)

        assertFailsWith<IllegalStateException> { sync().writePrivateFile("$link/a1.env", "s3cr3t-Ab9".toByteArray()) }

        assertEquals(emptyList(), Files.list(elsewhere).use { it.toList() })
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(elsewhere.getPosixFilePermissions()))
    }

    @Test
    fun `removeIfExists removes a file and accepts a missing one`(
        @TempDir remote: Path,
    ) {
        val file = remote.resolve("a1.env")
        file.writeText("x")

        sync().removeIfExists(file.toString(), 30.seconds)
        sync().removeIfExists(file.toString(), 30.seconds)

        assertFalse(Files.exists(file))
    }

    @Test
    fun `a private file upload whose exec dies mid-stream is a lost channel, and names the directory, not the content`() {
        val dying =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns
                    object : java.io.OutputStream() {
                        override fun write(b: Int) = throw java.io.IOException("exec channel closed")
                    }
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
            }
        val sync = KubernetesWorkspaceSync(KubernetesExecClient { _, _, _, _ -> dying }, "ns", "pod-1")

        val e = assertFailsWith<LostTransferChannelException> { sync.writePrivateFile("/w/.homer/env/a1.env", "s3cr3t-Ab9".toByteArray()) }

        assertEquals("private file upload to '/w/.homer/env' failed while streaming (still running): IOException", e.message)
        verify { dying.destroyForcibly() }
    }

    @Test
    fun `a lost upload channel carries how it ended, and the message is unchanged`() {
        val probe = ExecEndingProbe()
        probe.closed(1006, "gone")
        val dying =
            ObservedExecProcess(
                mockk<Process>(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                    every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                    every { outputStream } returns
                        object : java.io.OutputStream() {
                            override fun write(b: Int) = throw java.io.IOException("exec channel closed")
                        }
                    every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                        waitUnfinished(firstArg(), secondArg())
                        false
                    }
                },
                probe,
            )
        val sync = KubernetesWorkspaceSync(KubernetesExecClient { _, _, _, _ -> dying }, "ns", "pod-1")

        val e = assertFailsWith<LostTransferChannelException> { sync.writePrivateFile("/w/.homer/env/a1.env", "s3cr3t-Ab9".toByteArray()) }

        assertEquals("private file upload to '/w/.homer/env' failed while streaming (still running): IOException", e.message)
        val ending = assertNotNull(e.ending)
        assertEquals(ExecLossKind.NO_STATUS_CLOSE, ending.classify())
        assertEquals(1006, ending.closeCode)
    }

    @Test
    fun `a transfer the pod answers without an exit status is a lost channel carrying how it ended`() {
        val probe = ExecEndingProbe()
        probe.closed(1006, "gone")
        val silent =
            ObservedExecProcess(
                mockk<Process>(relaxed = true) {
                    every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                    every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                    every { outputStream } returns ByteArrayOutputStream()
                    every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                    every { exitValue() } returns EXEC_NO_EXIT_STATUS_SENTINEL
                },
                probe,
            )
        val sync = KubernetesWorkspaceSync(KubernetesExecClient { _, _, _, _ -> silent }, "ns", "pod-1")

        val e = assertFailsWith<LostTransferChannelException> { sync.writePrivateFile("/w/.homer/env/a1.env", "s3cr3t-Ab9".toByteArray()) }

        assertEquals(
            "private file upload to '/w/.homer/env' failed (no exit status (exec channel failed or ended without one)): ",
            e.message,
        )
        val ending = assertNotNull(e.ending)
        assertEquals(ExecLossKind.NO_STATUS_CLOSE, ending.classify())
        assertEquals(1006, ending.closeCode)
    }

    @Test
    fun `a private file upload the pod refused mid-stream with an exit code is not a lost channel`() {
        val refused =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns
                    object : java.io.OutputStream() {
                        override fun write(b: Int) = throw java.io.IOException("Broken pipe")
                    }
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 1
                every { destroyForcibly() } returns this
            }
        val sync = KubernetesWorkspaceSync(KubernetesExecClient { _, _, _, _ -> refused }, "ns", "pod-1")

        val e = assertFailsWith<IllegalStateException> { sync.writePrivateFile("/w/.homer/env/a1.env", "s3cr3t-Ab9".toByteArray()) }

        assertFalse(e is LostTransferChannelException, "a real exit is the pod's answer, not a lost channel: $e")
        assertEquals("private file upload to '/w/.homer/env' failed while streaming (exit 1): IOException", e.message)
        verify { refused.destroyForcibly() }
    }

    @Test
    fun `removeIfExists gives up at its bound when the exec reports no exit status`() {
        val hung =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
            }
        val sync = KubernetesWorkspaceSync(KubernetesExecClient { _, _, _, _ -> hung }, "ns", "pod-1")

        val e = assertFailsWith<IllegalStateException> { sync.removeIfExists("/w/a1.env", 1.seconds) }

        assertTrue(e.message!!.contains("within 1s"), e.message)
        verify { hung.waitFor(1, TimeUnit.SECONDS) }
        verify { hung.destroyForcibly() }
    }

    @Test
    fun `upload failure surfaces the tar exit and stderr`(
        @TempDir local: Path,
    ) {
        local.resolve("f.txt").writeText("x")
        // /proc/1/environ-style unwritable destination: use a path whose parent is a file
        val bogus = local.resolve("f.txt/sub")
        val ex = assertFailsWith<IllegalStateException> { sync().upload(local, bogus.toString()) }
        assertTrue(ex.message!!.contains("exit"))
    }

    @Test
    fun `upload surfaces the tar process's own exit code and stderr when it fails`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        local.resolve("f.txt").writeText("x")
        // Real mkdir/test, but a fake "tar" that drains stdin then fails on its own.
        val failingTarExec =
            KubernetesExecClient { _, _, argv, _ ->
                if (argv.firstOrNull() == "tar") {
                    ProcessBuilder(listOf("sh", "-c", "cat >/dev/null; echo boom >&2; exit 2")).start()
                } else {
                    ProcessBuilder(argv).apply { environment()["COPYFILE_DISABLE"] = "1" }.start()
                }
            }
        val ex =
            assertFailsWith<IllegalStateException> {
                KubernetesWorkspaceSync(failingTarExec, "ns", "pod-1").upload(local, "$remote/ws")
            }
        assertTrue(ex.message!!.contains("2"))
        assertTrue(ex.message!!.contains("boom"))
    }

    @Test
    fun `upload names the exec-channel sentinel instead of reporting it as an exit code`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        local.resolve("f.txt").writeText("x")
        val sentinelTarProc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns EXEC_NO_EXIT_STATUS_SENTINEL
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") sentinelTarProc else localExec.start(ns, pod, argv, stdin)
            }
        val ex =
            assertFailsWith<IllegalStateException> {
                KubernetesWorkspaceSync(client, "ns", "pod-1").upload(local, "$remote/ws")
            }
        assertTrue(ex.message!!.contains("no exit status"))
        assertFalse(ex.message!!.contains("-1975219"))
    }

    @Test
    fun `a probe on a channel closed without a status fails as no exit status, not as exit -1`(
        @TempDir local: Path,
    ) {
        val closedProbe =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns EXEC_ENDED_WITHOUT_EXIT_CODE
            }
        val client = KubernetesExecClient { _, _, _, _ -> closedProbe }
        val ex =
            assertFailsWith<IllegalStateException> {
                KubernetesWorkspaceSync(client, "ns", "pod-1").download("/homer/workspace/x", local, DownloadMode.OVERLAY)
            }
        assertTrue(ex.message!!.contains("no exit status"), ex.message)
        assertFalse(ex.message!!.contains("exit -1"), ex.message)
    }

    @Test
    fun `a transfer channel that ended without an exit status is told apart from a command that refused`() {
        for (sentinel in listOf(EXEC_NO_EXIT_STATUS_SENTINEL, EXEC_ENDED_WITHOUT_EXIT_CODE)) {
            val e = failedUpload(exitedProcess(sentinel))

            assertTrue(e is LostTransferChannelException, "exit $sentinel is a lost channel: $e")
            assertTrue(e.message!!.contains("no exit status"), e.message)
        }

        for (exit in 1..255) {
            val e = failedUpload(exitedProcess(exit))

            assertFalse(e is LostTransferChannelException, "exit $exit is the pod's own answer: $e")
            assertTrue(e.message!!.contains("exit $exit"), e.message)
        }
    }

    @Test
    fun `a transfer whose channel never reports is a timeout, never a lost channel that may be re-sent`() {
        val hung =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(ByteArray(0))
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { outputStream } returns ByteArrayOutputStream()
                every { waitFor(any<Long>(), any<TimeUnit>()) } answers {
                    waitUnfinished(firstArg(), secondArg())
                    false
                }
            }

        val e = failedUpload(hung)

        assertFalse(e is LostTransferChannelException, "a live channel is never re-sent: $e")
        assertTrue(e.message!!.contains("within 60s"), e.message)
    }

    /** Runs a private-file upload against a pod whose only exec is [proc], returning the failure it raises. */
    private fun failedUpload(proc: Process): Throwable {
        val sync = KubernetesWorkspaceSync(KubernetesExecClient { _, _, _, _ -> proc }, "ns", "pod-1")
        return assertFailsWith<IllegalStateException> { sync.writePrivateFile("/w/.homer/env/a1.env", "x".toByteArray()) }
    }

    private fun exitedProcess(code: Int): Process =
        mockk(relaxed = true) {
            every { inputStream } returns ByteArrayInputStream(ByteArray(0))
            every { errorStream } returns ByteArrayInputStream(ByteArray(0))
            every { outputStream } returns ByteArrayOutputStream()
            every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
            every { exitValue() } returns code
        }

    @Test
    fun `a download whose tar floods stderr keeps only the capped head and still drains the stream to EOF (CWE-770)`(
        @TempDir local: Path,
        @TempDir remote: Path,
    ) {
        remote.resolve("workdir").createDirectories()
        val flood = FloodStream("tar: first error\n".toByteArray(), totalBytes = 32L * 1024 * 1024)
        val emptyTar =
            ByteArrayOutputStream().also { buf -> GzipCompressorOutputStream(buf).use { TarArchiveOutputStream(it).close() } }
        val floodingTar =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns ByteArrayInputStream(emptyTar.toByteArray())
                every { errorStream } returns flood
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns 2
            }
        val client =
            KubernetesExecClient { ns, pod, argv, stdin ->
                if (argv.firstOrNull() == "tar") floodingTar else localExec.start(ns, pod, argv, stdin)
            }

        val ex =
            assertFailsWith<IllegalStateException> {
                KubernetesWorkspaceSync(client, "ns", "pod-1").download("$remote/workdir", local, DownloadMode.OVERLAY)
            }

        val message = ex.message!!
        assertTrue(message.length < KubernetesWorkspaceSync.MAX_RETAINED_OUTPUT_BYTES + 512, "kept ${message.length} chars")
        assertTrue(message.contains("exit 2): tar: first error"), message.take(200))
        assertTrue(message.endsWith("(truncated)"), message.takeLast(200))
        assertTrue(flood.eof.await(10, TimeUnit.SECONDS), "stderr was not drained to EOF")
        assertEquals(flood.totalBytes, flood.served)
        assertTrue(flood.closed.await(10, TimeUnit.SECONDS), "stderr was not closed after EOF")
    }

    @Test
    fun `mkdirs drains a flooding stdout off the calling thread, to EOF, and closes it (CWE-770)`() {
        assertStdoutDrainedOffTheCaller(exit = 0) { it.mkdirs("/w/a") }
    }

    @Test
    fun `a probe drains a flooding stdout off the calling thread, to EOF, and closes it (CWE-770)`(
        @TempDir local: Path,
    ) {
        assertStdoutDrainedOffTheCaller(exit = 1) { it.download("/w/missing", local, DownloadMode.OVERLAY) }
    }

    /**
     * Runs [call] against an exec whose stdout serves nothing while its gate is shut: [call] must return before the stream
     * is read, so the caller never buffers it, and the drain must then read it to EOF and close it.
     */
    private fun assertStdoutDrainedOffTheCaller(
        exit: Int,
        call: (KubernetesWorkspaceSync) -> Unit,
    ) {
        val gate = java.util.concurrent.CountDownLatch(1)
        val flood = FloodStream(ByteArray(0), totalBytes = 4L * 1024 * 1024, gate)
        val proc =
            mockk<Process>(relaxed = true) {
                every { inputStream } returns flood
                every { errorStream } returns ByteArrayInputStream(ByteArray(0))
                every { waitFor(any<Long>(), any<TimeUnit>()) } returns true
                every { exitValue() } returns exit
            }
        val sync = KubernetesWorkspaceSync(KubernetesExecClient { _, _, _, _ -> proc }, "ns", "pod-1")
        try {
            java.util.concurrent.CompletableFuture
                .runAsync { call(sync) }
                .get(10, TimeUnit.SECONDS)
            assertEquals(0L, flood.served)
        } finally {
            gate.countDown()
        }
        assertTrue(flood.eof.await(10, TimeUnit.SECONDS), "stdout was not drained to EOF")
        assertEquals(flood.totalBytes, flood.served)
        assertTrue(flood.closed.await(10, TimeUnit.SECONDS), "stdout was not closed after EOF")
    }

    /**
     * [prefix] then filler up to [totalBytes], generated on read so the test holds none of it, served once [gate] opens;
     * [eof] opens at the end and [closed] on close.
     */
    private class FloodStream(
        private val prefix: ByteArray,
        val totalBytes: Long,
        private val gate: java.util.concurrent.CountDownLatch = java.util.concurrent.CountDownLatch(0),
    ) : java.io.InputStream() {
        val eof = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)

        @Volatile
        var served = 0L
            private set

        override fun close() = closed.countDown()

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            check(gate.await(30, TimeUnit.SECONDS)) { "gate never opened" }
            if (served == totalBytes) {
                eof.countDown()
                return -1
            }
            val n = minOf(len.toLong(), totalBytes - served).toInt()
            for (i in 0 until n) {
                val at = served + i
                b[off + i] = if (at < prefix.size) prefix[at.toInt()] else 'x'.code.toByte()
            }
            served += n
            return n
        }
    }

    @Test
    fun `containedEntryPath rejects escaping and absolute entry names`(
        @TempDir base: Path,
    ) {
        assertFailsWith<SecurityException> { TarStreams.containedEntryPath(base, "../evil") }
        assertFailsWith<SecurityException> { TarStreams.containedEntryPath(base, "/etc/passwd") }
        assertFailsWith<SecurityException> { TarStreams.containedEntryPath(base, "a/../../evil") }
        assertEquals(base.toAbsolutePath().normalize().resolve("a/b"), TarStreams.containedEntryPath(base, "./a/b"))
    }
}
