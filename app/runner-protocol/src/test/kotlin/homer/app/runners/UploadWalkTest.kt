package homer.app.runners

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.fixtures.TransferFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/** [UploadWalk]'s containment, bounds and order, which the tar pack and the ssh SFTP upload both hand to their sink. */
class UploadWalkTest {
    @TempDir
    lateinit var tmp: Path

    private fun walked(
        root: Path,
        excludes: List<String> = emptyList(),
    ): List<UploadEntry> = UploadWalk.entries(root, excludes).toList()

    private fun fileNames(root: Path): List<String> = walked(root).filterIsInstance<UploadEntry.File>().map { it.relative }

    /** [walked], plus the WARN lines the walk emitted: a skip is a denial, so assert it. */
    private fun walkedWithWarnings(root: Path): Pair<List<UploadEntry>, List<String>> {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logback = LoggerFactory.getLogger(UploadWalk::class.java) as LogbackLogger
        logback.addAppender(appender)
        try {
            return walked(root) to appender.list.map { it.formattedMessage }
        } finally {
            logback.detachAppender(appender)
        }
    }

    @Test
    fun `entries list real entries before symlinks, each by name, nested names joined, minus excludes`() {
        val dir = tmp.resolve("walk").createDirectories()
        dir.resolve("b.txt").writeText("b")
        dir
            .resolve("a")
            .createDirectories()
            .resolve("c.txt")
            .writeText("c")
        dir.resolve("skip").writeText("s")
        Files.createSymbolicLink(dir.resolve("0-link"), dir.resolve("b.txt"))

        assertEquals(listOf("a", "a/c.txt", "b.txt", "0-link"), walked(dir, listOf("skip")).map { it.relative })
        assertEquals(listOf("b.txt", "skip"), walked(dir, listOf("/a", "/0-link")).map { it.relative })
        assertEquals(listOf("a", "b.txt", "skip", "0-link"), walked(dir, listOf("c.txt")).map { it.relative })
    }

    @Test
    fun `a missing root fails before the walk hands anything on`() {
        assertThrows<NoSuchFileException> { UploadWalk.entries(tmp.resolve("missing")) }
    }

    @Test
    fun `a symlink cycle back to the root terminates and a contained file symlink is still handed on`() {
        val src = tmp.resolve("cyclic").createDirectories()
        src.resolve("real.txt").writeText("R")
        src
            .resolve("a")
            .createDirectories()
            .resolve("f.txt")
            .writeText("A")
        Files.createSymbolicLink(src.resolve("a/loop"), src.toAbsolutePath())
        Files.createSymbolicLink(src.resolve("loop"), src)
        Files.createSymbolicLink(src.resolve("link.txt"), src.resolve("real.txt"))

        val entries = walked(src)

        assertEquals(listOf("a/f.txt", "real.txt", "link.txt"), entries.filterIsInstance<UploadEntry.File>().map { it.relative })
        assertEquals(
            listOf(UploadEntry.Dir("a", true), UploadEntry.Dir("a/loop", false), UploadEntry.Dir("loop", false)),
            entries.filterIsInstance<UploadEntry.Dir>(),
        )
    }

    @Test
    fun `a symlink cycling back to a non-root ancestor terminates and walks it once`() {
        val src = tmp.resolve("non-root-cycle").createDirectories()
        src
            .resolve("a")
            .createDirectories()
            .resolve("f.txt")
            .writeText("a-content")
        Files.createSymbolicLink(src.resolve("a/self"), Path.of("."))

        assertEquals(listOf(UploadEntry.Dir("a", true), UploadEntry.Dir("a/self", false)), walked(src).filterIsInstance<UploadEntry.Dir>())
        assertEquals(listOf("a/f.txt"), fileNames(src))
    }

    @Test
    fun `the walk stops descending at the nesting cap`() {
        // 64 levels are descended, the 65th directory is not.
        val levels = (1..70).map { "d$it" }
        val src = tmp.resolve("deep").createDirectories()
        levels
            .fold(src) { dir, name -> dir.resolve(name) }
            .createDirectories()
            .resolve("never.txt")
            .writeText("too deep")
        levels
            .take(64)
            .fold(src) { dir, name -> dir.resolve(name) }
            .resolve("kept.txt")
            .writeText("at the cap")

        val (entries, warnings) = walkedWithWarnings(src)

        assertEquals(
            listOf(levels.take(64).joinToString("/") + "/kept.txt"),
            entries.filterIsInstance<UploadEntry.File>().map { it.relative },
        )
        assertEquals(UploadEntry.Dir(levels.take(65).joinToString("/"), false), entries.last { it is UploadEntry.Dir })
        assertFalse(entries.any { "d66" in it.relative }, "nothing past the skipped directory is walked, got $entries")
        assertTrue(warnings.any { "nesting exceeds 64 levels" in it }, "the skip must be logged, got $warnings")
    }

    @Test
    fun `a directory and a symlink alias to it beside it walk the real name, the same way on every run`() {
        val src = tmp.resolve("alias").createDirectories()
        src
            .resolve("lib")
            .createDirectories()
            .resolve("f.txt")
            .writeText("L")
        Files.createSymbolicLink(src.resolve("lib64"), Path.of("lib"))

        val runs = List(3) { walkedWithWarnings(src) }

        runs.forEach { (entries, warnings) ->
            assertEquals(listOf(UploadEntry.Dir("lib", true), UploadEntry.Dir("lib64", false)), entries.filterIsInstance<UploadEntry.Dir>())
            assertEquals(listOf("lib/f.txt"), entries.filterIsInstance<UploadEntry.File>().map { it.relative })
            assertTrue(warnings.any { "already walked as another path" in it }, "the skip must be logged, got $warnings")
        }
        assertEquals(1, runs.map { it.first }.distinct().size, "the walk order must be deterministic, got ${runs.map { it.first }}")
    }

    @Test
    fun `a real directory reached after a symlink alias to it from another subtree is still walked`() {
        // node_modules lists (and sorts) before packages, so the alias is walked first.
        val src = tmp.resolve("workspace").createDirectories()
        src
            .resolve("packages/pkg")
            .createDirectories()
            .resolve("index.js")
            .writeText("module.exports = 1")
        Files.createSymbolicLink(src.resolve("node_modules").createDirectories().resolve("pkg"), Path.of("../packages/pkg"))

        assertEquals(listOf("node_modules/pkg/index.js", "packages/pkg/index.js"), fileNames(src))
    }

    @Test
    fun `links to nested ancestors walk each directory at most once through links`() {
        // "L" sorts before "a", and L1 before L2: the alias walks run before a's own-name walk.
        val src = tmp.resolve("nested-aliases").createDirectories()
        src
            .resolve("a/b")
            .createDirectories()
            .resolve("f.txt")
            .writeText("F")
        val links = src.resolve("L").createDirectories()
        Files.createSymbolicLink(links.resolve("L1"), Path.of("../a/b"))
        Files.createSymbolicLink(links.resolve("L2"), Path.of("../a"))

        // Once through L1, once by name; L2's walk reaches a/b already visited and skips it.
        assertEquals(listOf("L/L1/f.txt", "a/b/f.txt"), fileNames(src))
    }

    @Test
    fun `a contained directory symlink to an excluded sibling is walked under the link's name`() {
        val src = tmp.resolve("sibling").createDirectories()
        src
            .resolve("hidden")
            .createDirectories()
            .resolve("f.txt")
            .writeText("sibling-content")
        Files.createSymbolicLink(src.resolve("visible").createDirectories().resolve("link"), Path.of("../hidden"))

        val files = walked(src, listOf("hidden")).filterIsInstance<UploadEntry.File>()

        assertEquals(listOf("visible/link/f.txt"), files.map { it.relative })
        assertEquals("sibling-content", files.single().source.readText())
    }

    @Test
    fun `a contained symlink is handed on at its checked realpath under the link's own name`() {
        val src = tmp.resolve("inner").createDirectories()
        src.resolve("real.txt").writeText("inner-content")
        Files.createSymbolicLink(src.resolve("inner-link"), Path.of("real.txt"))

        val link = walked(src).filterIsInstance<UploadEntry.File>().single { it.relative == "inner-link" }

        assertEquals(src.toRealPath().resolve("real.txt"), link.source)
    }

    @Test
    fun `a symlink escaping the root is skipped with a warning, a file, a directory or dangling (CWE-59)`() {
        val outside = tmp.resolve("outside").createDirectories().also { it.resolve("secret.txt").writeText("SECRET") }
        val src = tmp.resolve("src-escape").createDirectories()
        src.resolve("ok.txt").writeText("O")
        Files.createSymbolicLink(src.resolve("anc"), outside)
        Files.createSymbolicLink(src.resolve("file-link"), outside.resolve("secret.txt"))
        Files.createSymbolicLink(src.resolve("dangling"), outside.resolve("missing"))
        Files.createSymbolicLink(src.resolve("dot-dot"), Path.of("../outside/secret.txt"))

        val (entries, warnings) = walkedWithWarnings(src)

        assertEquals(listOf("ok.txt"), entries.map { it.relative })
        assertEquals(4, warnings.count { "escaping the upload root" in it }, "every skip must be logged, got $warnings")
    }

    @Test
    fun `a hard-linked file and a contained symlink to one are skipped with a warning (CWE-59)`() {
        val secret = tmp.resolve("host-secret.txt").also { it.writeText("SECRET") }
        val src = tmp.resolve("src-hard").createDirectories()
        src.resolve("ok.txt").writeText("O")
        Files.createLink(src.resolve("h.txt"), secret)
        Files.createSymbolicLink(src.resolve("s.txt"), Path.of("h.txt"))

        val (entries, warnings) = walkedWithWarnings(src)

        assertEquals(listOf("ok.txt"), entries.map { it.relative })
        assertEquals(2, warnings.count { "hard-linked" in it }, "both names must be logged, got $warnings")
    }

    @Test
    fun `a FIFO and a contained symlink to one are never handed on, so no sink blocks opening one`() {
        val src = tmp.resolve("src-fifo").createDirectories()
        src.resolve("ok.txt").writeText("O")
        TransferFixtures.mkfifoOrSkip(src.resolve("pipe"))
        Files.createSymbolicLink(src.resolve("pipe-link"), Path.of("pipe"))

        assertEquals(listOf("ok.txt"), walked(src).map { it.relative })
    }

    @Test
    fun `a symlinked directory repointed during the walk never leaks its new target (CWE-59)`() {
        val src = tmp.resolve("racy").createDirectories()
        src
            .resolve("inside")
            .createDirectories()
            .resolve("ok.txt")
            .writeText("ok")
        val outside = tmp.resolve("outside-racy").createDirectories().also { it.resolve("secret.txt").writeText("SECRET") }
        val link = src.resolve("link")
        Files.createSymbolicLink(link, src.resolve("inside"))
        val realRoot = src.toRealPath()
        val stop = AtomicBoolean(false)
        // Repoints the link atomically, so every check sees a link, and half of them a contained one.
        val flipper =
            thread {
                val staged = tmp.resolve("link.staged")
                var toOutside = true
                while (!stop.get()) {
                    Files.deleteIfExists(staged)
                    Files.createSymbolicLink(staged, if (toOutside) outside else src.resolve("inside"))
                    Files.move(staged, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    toOutside = !toOutside
                }
            }
        try {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline) {
                val files = walked(src).filterIsInstance<UploadEntry.File>()
                assertTrue(files.all { it.source.startsWith(realRoot) }, "the walk followed a repointed link out of the root: $files")
            }
        } finally {
            stop.set(true)
            flipper.join()
        }
    }

    @Test
    fun `resolvedUploadSource resolves a symlinked source and leaves an unresolvable one as given`() {
        val real = tmp.resolve("real").createDirectories()
        val link = Files.createSymbolicLink(tmp.resolve("link"), real)
        val missing = tmp.resolve("missing")

        assertEquals(real.toRealPath(), UploadWalk.resolvedUploadSource(link))
        assertEquals(missing, UploadWalk.resolvedUploadSource(missing))
    }
}
