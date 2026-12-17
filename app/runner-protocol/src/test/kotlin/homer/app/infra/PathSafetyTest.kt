package homer.app.infra

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PathSafetyTest {
    @Test
    fun `contained path is returned normalized`(
        @TempDir root: Path,
    ) {
        val candidate = root.resolve("subdir/file.txt")
        Files.createDirectories(candidate.parent)
        Files.createFile(candidate)

        val result = PathSafety.assertContained(root, candidate)
        assertEquals(candidate.toRealPath(), result)
    }

    @Test
    fun `path containing dot-dot that escapes root is rejected`(
        @TempDir root: Path,
    ) {
        val escape = root.resolve("../../etc/passwd")

        assertFailsWith<SecurityException> {
            PathSafety.assertContained(root, escape)
        }
    }

    @Test
    fun `path containing dot-dot that stays inside root is allowed`(
        @TempDir root: Path,
    ) {
        val sub = root.resolve("a")
        Files.createDirectories(sub)
        val candidate = sub.resolve("../a/file.txt") // normalizes back to root/a/file.txt
        Files.createFile(sub.resolve("file.txt"))

        val resolved = PathSafety.assertContained(root, candidate)
        assertEquals(sub.resolve("file.txt").toRealPath(), resolved)
    }

    @Test
    fun `symlink that points outside root is rejected`(
        @TempDir root: Path,
        @TempDir outside: Path,
    ) {
        val outsideFile = outside.resolve("secret.txt")
        Files.createFile(outsideFile)

        val link = root.resolve("escape")
        Files.createSymbolicLink(link, outsideFile)

        assertFailsWith<SecurityException> {
            PathSafety.assertContained(root, link)
        }
    }

    @Test
    fun `deleteContainedRecursively refuses to delete the root itself`(
        @TempDir root: Path,
    ) {
        Files.createFile(root.resolve("keep.txt"))

        assertFailsWith<SecurityException> {
            PathSafety.deleteContainedRecursively(root, root)
        }
        assertTrue(Files.exists(root.resolve("keep.txt")), "root contents must be untouched")
    }

    @Test
    fun `non-existent candidate inside root is allowed via normalized comparison`(
        @TempDir root: Path,
    ) {
        // Streaming code may resolve a path before the file exists yet.
        // We still want the containment check to succeed.
        val candidate = root.resolve("not-yet/file.txt")
        val resolved = PathSafety.assertContained(root, candidate)
        // For non-existent candidates we fall back to lexical containment,
        // so the helper returns the normalized absolute path.
        assertEquals(candidate.toAbsolutePath().normalize(), resolved)
    }

    @Test
    fun `assertNoSymlinkComponentsBelow rejects a symlinked intermediate component`(
        @TempDir root: Path,
    ) {
        Files.createDirectories(root.resolve("real/shared"))
        // plant root/alias -> root/real ; candidate root/alias/shared traverses the symlink
        val alias = Files.createSymbolicLink(root.resolve("alias"), root.resolve("real"))
        val candidate = alias.resolve("shared")
        assertFailsWith<SecurityException> { PathSafety.assertNoSymlinkComponentsBelow(root, candidate) }
    }

    @Test
    fun `assertNoSymlinkComponentsBelow rejects a symlinked leaf component`(
        @TempDir root: Path,
    ) {
        val target = Files.createDirectories(root.resolve("target"))
        val leaf = Files.createSymbolicLink(root.resolve("run1"), target)
        assertFailsWith<SecurityException> { PathSafety.assertNoSymlinkComponentsBelow(root, leaf) }
    }

    @Test
    fun `assertNoSymlinkComponentsBelow passes for a plain nested real directory`(
        @TempDir root: Path,
    ) {
        val candidate = Files.createDirectories(root.resolve("a/b/run1"))
        PathSafety.assertNoSymlinkComponentsBelow(root, candidate) // does not throw
    }

    @Test
    fun `assertNoSymlinkComponentsBelow passes when the leaf does not exist yet`(
        @TempDir root: Path,
    ) {
        val candidate = root.resolve("run-not-created-yet")
        PathSafety.assertNoSymlinkComponentsBelow(root, candidate) // first run of an id: leaf absent, no symlink
    }

    @Test
    fun `assertNoSymlinkComponentsBelow ignores a symlinked root ancestry`(
        @TempDir base: Path,
    ) {
        // The root itself reached via a symlinked parent (mirrors /tmp -> /private/tmp):
        // components BELOW root are real, so it must not throw.
        val realParent = Files.createDirectories(base.resolve("realparent"))
        Files.createDirectories(realParent.resolve("wsroot/run1"))
        val linkParent = Files.createSymbolicLink(base.resolve("plink"), realParent)
        val rootViaLink = linkParent.resolve("wsroot")
        val candidate = rootViaLink.resolve("run1")
        PathSafety.assertNoSymlinkComponentsBelow(rootViaLink, candidate) // real component below root → no throw
    }

    @Test
    fun `assertNoSymlinkComponentsBelow is a no-op when candidate equals root`(
        @TempDir root: Path,
    ) {
        PathSafety.assertNoSymlinkComponentsBelow(root, root) // does not throw
    }

    @Test
    fun `a dangling symlink cycle is refused instead of followed forever`(
        @TempDir root: Path,
    ) {
        Files.createSymbolicLink(root.resolve("a"), Path.of("b"))
        Files.createSymbolicLink(root.resolve("b"), Path.of("a"))

        assertFailsWith<SecurityException> { PathSafety.assertDanglingLinkContained(root, root.resolve("a")) }
    }

    @Test
    fun `a path through a dangling link is refused with DanglingLinkException, an escape is not`(
        @TempDir root: Path,
    ) {
        Files.createSymbolicLink(root.resolve("dangling"), root.resolve("nowhere"))
        val real = root.toRealPath()

        assertFailsWith<DanglingLinkException> {
            PathSafety.assertContainedUnder(root, real, root.resolve("dangling/child"), failOnDanglingLink = true)
        }
        val escape = assertFailsWith<SecurityException> { PathSafety.assertContainedUnder(root, real, root.resolve("../x")) }
        assertFalse(escape is DanglingLinkException)
    }

    @Test
    fun `isLinkedOrSpecial refuses symlinks, dangling links, hard links and directories, not a plain file`(
        @TempDir root: Path,
    ) {
        val plain = Files.writeString(root.resolve("plain"), "x")
        assertFalse(PathSafety.isLinkedOrSpecial(plain))
        assertFalse(PathSafety.isLinkedOrSpecial(root.resolve("missing")))
        assertTrue(PathSafety.isLinkedOrSpecial(Files.createSymbolicLink(root.resolve("link"), plain)))
        assertTrue(PathSafety.isLinkedOrSpecial(Files.createSymbolicLink(root.resolve("dangling"), root.resolve("nowhere"))))
        assertTrue(PathSafety.isLinkedOrSpecial(Files.createLink(root.resolve("hard"), plain)))
        assertTrue(PathSafety.isLinkedOrSpecial(Files.createDirectory(root.resolve("dir"))))
    }

    @Test
    fun `isHardLinked reads the link count of the name itself, not of a symlink's target (CWE-59)`(
        @TempDir root: Path,
    ) {
        val plain = Files.writeString(root.resolve("plain"), "x")
        assertFalse(PathSafety.isHardLinked(plain))
        val hard = Files.createLink(root.resolve("hard"), plain)
        assertTrue(PathSafety.isHardLinked(plain))
        assertTrue(PathSafety.isHardLinked(hard))
        // The link's own nlink is 1 even though its target is hard-linked: callers check the resolved target.
        assertFalse(PathSafety.isHardLinked(Files.createSymbolicLink(root.resolve("link"), plain)))
        assertFalse(PathSafety.isHardLinked(root.resolve("missing")))
    }

    @Test
    fun `an existing candidate reached through an in-root symlink resolves to its real path`(
        @TempDir root: Path,
    ) {
        val real = Files.createFile(Files.createDirectories(root.resolve("real")).resolve("file.txt"))
        val link = Files.createSymbolicLink(root.resolve("link.txt"), Path.of("real/file.txt"))

        assertEquals(real.toRealPath(), PathSafety.assertContained(root, link))
    }

    /** `l0 -> l1 -> ... -> l(count-1) -> end`, all dangling, all inside [root]; returns the links. */
    private fun danglingChain(
        root: Path,
        count: Int,
    ): List<Path> {
        val links = (0 until count).map { root.resolve("l$it") }
        links.forEachIndexed { i, link ->
            val next = if (i == count - 1) "end" else "l${i + 1}"
            Files.createSymbolicLink(link, Path.of(next))
        }
        return links
    }

    @Test
    fun `a dangling chain at the hop limit is followed to its end and one past it is refused`(
        @TempDir root: Path,
    ) {
        val atLimit = danglingChain(root.resolve("a").also { Files.createDirectories(it) }, 40)
        PathSafety.assertDanglingLinkContained(root, atLimit.first())

        val pastLimit = danglingChain(root.resolve("b").also { Files.createDirectories(it) }, 41)
        assertFailsWith<SecurityException> { PathSafety.assertDanglingLinkContained(root, pastLimit.first()) }
    }

    @Test
    fun `resolveDanglingLinkTarget follows a chain of 40 links to its destination and stops at the 41st`(
        @TempDir root: Path,
    ) {
        val realRoot = root.toRealPath()
        val atLimit = danglingChain(root.resolve("a").also { Files.createDirectories(it) }, 40)
        assertEquals(realRoot.resolve("a/end"), PathSafety.resolveDanglingLinkTarget(atLimit.first()))

        val pastLimit = danglingChain(root.resolve("b").also { Files.createDirectories(it) }, 41)
        assertEquals(realRoot.resolve("b/l40"), PathSafety.resolveDanglingLinkTarget(pastLimit.first()))
    }

    @Test
    fun `resolveDanglingLinkTarget terminates on a dangling loop`(
        @TempDir root: Path,
    ) {
        Files.createSymbolicLink(root.resolve("a"), Path.of("b"))
        Files.createSymbolicLink(root.resolve("b"), Path.of("a"))

        val landed = PathSafety.resolveDanglingLinkTarget(root.resolve("a"))
        assertTrue(landed in setOf(root.toRealPath().resolve("a"), root.toRealPath().resolve("b")), "landed at $landed")
    }

    @Test
    fun `resolveDanglingLinkTarget resolves an intermediate symlink component and an existing path to real paths`(
        @TempDir root: Path,
    ) {
        val realRoot = root.toRealPath()
        Files.createDirectories(root.resolve("real"))
        Files.createSymbolicLink(root.resolve("link"), Path.of("real"))
        val existing = Files.createFile(root.resolve("real/exists.txt"))

        assertEquals(realRoot.resolve("real/new.txt"), PathSafety.resolveDanglingLinkTarget(root.resolve("link/new.txt")))
        assertEquals(realRoot.resolve("real/deep/er/new.txt"), PathSafety.resolveDanglingLinkTarget(root.resolve("link/deep/er/new.txt")))
        assertEquals(existing.toRealPath(), PathSafety.resolveDanglingLinkTarget(root.resolve("link/exists.txt")))
    }

    @Test
    fun `a dangling link that stays inside the root is allowed, including through dot-dot`(
        @TempDir root: Path,
    ) {
        Files.createDirectories(root.resolve("sub"))
        Files.createSymbolicLink(root.resolve("inside"), Path.of("not-yet.txt"))
        Files.createSymbolicLink(root.resolve("sub/up"), Path.of("../not-yet-either.txt"))

        PathSafety.assertDanglingLinkContained(root, root.resolve("inside"))
        PathSafety.assertDanglingLinkContained(root, root.resolve("sub/up"))
    }

    @Test
    fun `a dangling link that leaves the root is refused, even towards a sibling sharing the root's name prefix`(
        @TempDir parent: Path,
    ) {
        val root = Files.createDirectories(parent.resolve("root"))
        Files.createDirectories(parent.resolve("root-evil"))
        Files.createSymbolicLink(root.resolve("up"), Path.of("../outside.txt"))
        Files.createSymbolicLink(root.resolve("sibling"), Path.of("../root-evil/f"))
        Files.createSymbolicLink(root.resolve("absolute"), parent.resolve("elsewhere.txt"))

        listOf("up", "sibling", "absolute").forEach {
            assertFailsWith<SecurityException>("$it must be refused") {
                PathSafety.assertDanglingLinkContained(root, root.resolve(it))
            }
        }
    }

    @Test
    fun `a candidate that is not a dangling link passes assertDanglingLinkContained`(
        @TempDir root: Path,
    ) {
        PathSafety.assertDanglingLinkContained(root, root.resolve("missing.txt"))
        PathSafety.assertDanglingLinkContained(root, Files.createFile(root.resolve("present.txt")))
    }

    @Test
    fun `assertContainedUnder holds the pinned real root, so a root swapped for a symlink is refused`(
        @TempDir parent: Path,
        @TempDir outside: Path,
    ) {
        val root = Files.createDirectory(parent.resolve("root"))
        val pinned = root.toRealPath()
        Files.move(root, parent.resolve("moved"))
        Files.createSymbolicLink(root, outside)
        Files.createFile(outside.resolve("host.txt"))

        assertFailsWith<SecurityException> { PathSafety.assertContainedUnder(root, pinned, root.resolve("host.txt")) }
    }

    @Test
    fun `failOnDanglingLink refuses a dangling link at the candidate or at an ancestor`(
        @TempDir root: Path,
    ) {
        val link = Files.createSymbolicLink(root.resolve("dangling"), root.resolve("absent"))

        for (candidate in listOf(link, link.resolve("child.txt"))) {
            assertFailsWith<SecurityException> {
                PathSafety.assertContainedUnder(root, root.toRealPath(), candidate, failOnDanglingLink = true)
            }
        }
    }

    @Test
    fun `failOnDanglingLink still allows a not-yet-existing path under a canonicalized root`(
        @TempDir root: Path,
    ) {
        val candidate = root.resolve("new/dir/file.txt")

        val resolved = PathSafety.assertContainedUnder(root, root.toRealPath(), candidate, failOnDanglingLink = true)

        assertEquals(candidate.toAbsolutePath().normalize(), resolved)
    }

    @Test
    fun `assertContained resolves past an in-root dangling link, leaving it to assertDanglingLinkContained`(
        @TempDir root: Path,
    ) {
        val link = Files.createSymbolicLink(root.resolve("dangling"), root.resolve("absent"))

        assertEquals(link.resolve("child.txt"), PathSafety.assertContained(root, link.resolve("child.txt")))
    }

    @Test
    fun `a single-file target that is a live or dangling link is refused (CWE-59)`(
        @TempDir root: Path,
    ) {
        val outside = Files.createTempFile("outside", ".txt")
        try {
            val live = Files.createSymbolicLink(root.resolve("live.txt"), outside)
            val dangling = Files.createSymbolicLink(root.resolve("dangling.txt"), outside.resolveSibling("absent-target"))
            assertFailsWith<SecurityException> { PathSafety.assertSingleFileTarget(live) }
            assertFailsWith<SecurityException> { PathSafety.assertSingleFileTarget(dangling) }
        } finally {
            Files.deleteIfExists(outside)
        }
    }

    @Test
    fun `a single-file target that is a plain path returns its own directory`(
        @TempDir root: Path,
    ) {
        assertEquals(root.toAbsolutePath().normalize(), PathSafety.assertSingleFileTarget(root.resolve("file.txt")))
    }

    @Test
    fun `a single-file target with no parent directory is refused`() {
        val fsRoot = Path.of("/").toAbsolutePath()
        assertFailsWith<SecurityException> { PathSafety.assertSingleFileTarget(fsRoot) }
    }

    @Test
    fun `deleteEmptyAncestorsContained removes nested empty parents up to the root`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("ticket/42"))
        Files.writeString(root.resolve("keep.txt"), "x")
        projectRoot.toFile().deleteRecursively()

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertFalse(Files.exists(root.resolve("ticket")), "empty parent should be removed")
        assertTrue(Files.exists(root.resolve("keep.txt")), "the workspace root survives")
    }

    @Test
    fun `deleteEmptyAncestorsContained stops at a parent holding a sibling directory`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("ticket/42"))
        Files.createDirectories(root.resolve("ticket/43"))
        projectRoot.toFile().deleteRecursively()

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertFalse(Files.exists(projectRoot))
        assertTrue(Files.exists(root.resolve("ticket/43")), "sibling run keeps the parent")
    }

    @Test
    fun `deleteEmptyAncestorsContained stops at a parent holding a file`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("ticket/42"))
        Files.writeString(root.resolve("ticket/marker"), "x")
        projectRoot.toFile().deleteRecursively()

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertTrue(Files.exists(root.resolve("ticket/marker")), "a file keeps the parent")
    }

    @Test
    fun `deleteEmptyAncestorsContained removes nothing for a flat workspace path`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("42"))
        Files.writeString(root.resolve("keep.txt"), "x")
        projectRoot.toFile().deleteRecursively()

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertTrue(Files.exists(root.resolve("keep.txt")))
    }

    @Test
    fun `deleteEmptyAncestorsContained climbs several empty ancestors and keeps the root`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("a/b/42"))
        Files.writeString(root.resolve("keep.txt"), "x")
        projectRoot.toFile().deleteRecursively()

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertFalse(Files.exists(root.resolve("a/b")), "the deepest empty parent is removed")
        assertFalse(Files.exists(root.resolve("a")), "the top empty parent is removed")
        assertTrue(Files.exists(root.resolve("keep.txt")), "the workspace root survives")
    }

    @Test
    fun `deleteEmptyAncestorsContained stops when a mid-chain ancestor is a symlink`(
        @TempDir root: Path,
        @TempDir outside: Path,
    ) {
        val target = Files.createDirectories(outside.resolve("real"))
        val link = Files.createSymbolicLink(root.resolve("a"), target)
        val projectRoot = Files.createDirectories(link.resolve("b/42"))
        projectRoot.toFile().deleteRecursively()

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertTrue(Files.isSymbolicLink(link), "the symlink mid-chain is not removed")
        assertTrue(Files.exists(target.resolve("b")), "nothing below the symlink is removed")
    }

    @Test
    fun `deleteProjectRootContained deletes the project root and then its empty ancestors`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("a/b/42"))
        Files.writeString(projectRoot.resolve("out.txt"), "x")
        Files.writeString(root.resolve("keep.txt"), "x")

        PathSafety.deleteProjectRootContained(root, projectRoot)

        assertFalse(Files.exists(root.resolve("a")), "the emptied parents are removed")
        assertTrue(Files.exists(root.resolve("keep.txt")), "the workspace root survives")
    }

    @Test
    fun `deleteEmptyAncestorsContained stops silently at an ancestor that is already gone`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("a/b/42"))
        projectRoot.toFile().deleteRecursively()
        root.resolve("a/b").toFile().deleteRecursively()

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertTrue(Files.exists(root.resolve("a")), "the walk stops at the missing ancestor without failing")
    }

    @Test
    fun `deleteEmptyAncestorsContained reports an ancestor delete failure through onFailure`(
        @TempDir root: Path,
    ) {
        val projectRoot = Files.createDirectories(root.resolve("a/42"))
        projectRoot.toFile().deleteRecursively()
        val failures = mutableListOf<Pair<String, Throwable>>()
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-x------"))
        try {
            PathSafety.deleteEmptyAncestorsContained(root, projectRoot) { rel, e -> failures.add(rel to e) }
        } finally {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        }

        val reported = failures.single()
        assertEquals("a", reported.first, "the failure names the root-relative path")
        assertEquals("AccessDeniedException", reported.second::class.simpleName)
    }

    @Test
    fun `deleteEmptyAncestorsContained ignores the root itself and paths outside it`(
        @TempDir root: Path,
        @TempDir outside: Path,
    ) {
        val outsideDir = Files.createDirectories(outside.resolve("a/b"))
        Files.writeString(root.resolve("keep.txt"), "x")

        PathSafety.deleteEmptyAncestorsContained(root, root)
        PathSafety.deleteEmptyAncestorsContained(root, outsideDir)

        assertTrue(Files.exists(root.resolve("keep.txt")), "the root is never removed")
        assertTrue(Files.exists(outside.resolve("a/b")), "path outside the root is untouched")
    }

    @Test
    fun `deleteEmptyAncestorsContained skips a symlink ancestor and leaves its target untouched`(
        @TempDir root: Path,
        @TempDir outside: Path,
    ) {
        val target = Files.createDirectories(outside.resolve("sub"))
        val link = Files.createSymbolicLink(root.resolve("ticket"), outside)
        val projectRoot = link.resolve("42")

        PathSafety.deleteEmptyAncestorsContained(root, projectRoot)

        assertTrue(Files.isSymbolicLink(link), "the symlink ancestor is not removed")
        assertTrue(Files.exists(target), "the symlink target is untouched")
    }

    @Test
    fun `deleteEmptyAncestorsContained reports a refused ancestor without leaking an absolute path`(
        @TempDir root: Path,
        @TempDir outside: Path,
    ) {
        val outsideDir = Files.createDirectories(outside.resolve("sub"))
        Files.createSymbolicLink(root.resolve("alias"), outside)
        val failures = mutableListOf<Pair<String, Throwable>>()

        PathSafety.deleteEmptyAncestorsContained(root, root.resolve("alias/sub/run")) { relative, failure ->
            failures += relative to failure
        }

        assertEquals(1, failures.size)
        val (relative, failure) = failures.single()
        assertEquals("alias/sub", relative)
        assertFalse(relative.contains(root.toString()), "the path is root-relative")
        assertEquals(SecurityException::class, failure::class)
        assertTrue(Files.exists(outsideDir), "nothing outside the root is removed")
    }
}
