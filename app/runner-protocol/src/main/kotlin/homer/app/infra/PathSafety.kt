package homer.app.infra

import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** A path that passes through a dangling symlink; a [SecurityException], so existing catches still apply. */
class DanglingLinkException(
    message: String,
) : SecurityException(message)

// Contained only when both the lexical and the realpath view agree, else SecurityException. See ADR-0047.
object PathSafety {
    fun assertContained(
        root: Path,
        candidate: Path,
    ): Path {
        // Not-yet-existing paths fall back to canonicalizing the longest existing ancestor, so both
        // sides stay consistent (e.g. /tmp -> /private/tmp on macOS) and prefix symlink-escapes are still caught.
        val realRoot = if (Files.exists(root)) root.toRealPath() else resolveLongestExistingPrefix(root.toAbsolutePath().normalize())
        return assertContainedUnder(root, realRoot, candidate)
    }

    // Contained under [lexicalRoot] lexically and under the caller's [realRoot] by realpath, else SecurityException;
    // returns the realpath, or the lexical path while missing. [failOnDanglingLink] refuses a dangling link on the way.
    fun assertContainedUnder(
        lexicalRoot: Path,
        realRoot: Path,
        candidate: Path,
        failOnDanglingLink: Boolean = false,
    ): Path {
        val candidateExists = Files.exists(candidate)
        val lexicalCandidate = candidate.toAbsolutePath().normalize()
        val realCandidate =
            if (candidateExists) {
                candidate.toRealPath()
            } else {
                resolveLongestExistingPrefix(lexicalCandidate, failOnDanglingLink)
            }
        if (!lexicalCandidate.startsWith(lexicalRoot.toAbsolutePath().normalize()) || !realCandidate.startsWith(realRoot)) {
            throw SecurityException(
                "Path '$candidate' resolves outside root '$lexicalRoot' (resolved to '$realCandidate')",
            )
        }
        return if (candidateExists) realCandidate else lexicalCandidate
    }

    // Deletes [dir] only after re-asserting containment under [root]: stored paths are untrusted. See ADR-0047.
    @OptIn(ExperimentalPathApi::class)
    fun deleteContainedRecursively(
        root: Path,
        dir: Path,
    ) {
        val resolved = assertContained(root, dir)
        val normalizedRoot = root.toAbsolutePath().normalize()
        // assertContained accepts dir == root, but a persisted per-run projectRoot equal to the root
        // must not turn a cleanup into a wipe of the whole workspace root.
        if (resolved == normalizedRoot || dir.toAbsolutePath().normalize() == normalizedRoot) {
            throw SecurityException("Refusing to recursively delete the workspace root itself: $dir")
        }
        dir.deleteRecursively()
    }

    // Deletes [dir] as a run's projectRoot and then the empty ancestors the delete left: one entry point,
    // so a new delete path cannot take the recursive delete alone. See ADR-0048 (2026-12-16 amendment).
    fun deleteProjectRootContained(
        root: Path,
        dir: Path,
        onFailure: (rootRelativePath: String, failure: Throwable) -> Unit = { _, _ -> },
    ) {
        deleteContainedRecursively(root, dir)
        deleteEmptyAncestorsContained(root, dir, onFailure)
    }

    // Removes now-empty ancestors of [dir] below [root] via non-recursive delete; stops at the first
    // non-empty, missing, linked or failing ancestor. See ADR-0047, ADR-0048 (2026-12-16 amendment).
    fun deleteEmptyAncestorsContained(
        root: Path,
        dir: Path,
        onFailure: (rootRelativePath: String, failure: Throwable) -> Unit = { _, _ -> },
    ) {
        val normalizedRoot = root.toAbsolutePath().normalize()
        val normalizedDir = dir.toAbsolutePath().normalize()
        if (!normalizedDir.startsWith(normalizedRoot) || normalizedDir == normalizedRoot) return
        var current: Path? = normalizedDir.parent
        var remaining = normalizedRoot.relativize(normalizedDir).nameCount - 1
        while (remaining > 0 && current != null) {
            val ancestor = current
            if (ancestor == normalizedRoot || !deleteEmptyAncestor(root, ancestor, normalizedRoot, onFailure)) return
            current = ancestor.parent
            remaining--
        }
    }

    private fun deleteEmptyAncestor(
        root: Path,
        ancestor: Path,
        normalizedRoot: Path,
        onFailure: (rootRelativePath: String, failure: Throwable) -> Unit,
    ): Boolean {
        val relative = normalizedRoot.relativize(ancestor).toString()
        return try {
            if (Files.isSymbolicLink(ancestor)) return false
            assertContained(root, ancestor)
            assertNoSymlinkComponentsBelow(root, ancestor)
            Files.delete(ancestor)
            true
        } catch (expected: DirectoryNotEmptyException) {
            false
        } catch (expected: NoSuchFileException) {
            false
        } catch (e: IOException) {
            onFailure(relative, e)
            false
        } catch (e: SecurityException) {
            onFailure(relative, e)
            false
        }
    }

    // Rejects a symlink at any component below [root]; call after assertContained. See ADR-0053, ADR-0047.
    fun assertNoSymlinkComponentsBelow(
        root: Path,
        candidate: Path,
    ) {
        val normalizedRoot = root.toAbsolutePath().normalize()
        val normalizedCandidate = candidate.toAbsolutePath().normalize()
        if (normalizedCandidate == normalizedRoot) return
        // relativize is safe: assertContained already proved lexical containment.
        var current = normalizedRoot
        for (segment in normalizedRoot.relativize(normalizedCandidate)) {
            current = current.resolve(segment)
            if (Files.isSymbolicLink(current)) {
                throw SecurityException(
                    "workspace path component '$current' is a symlink; a per-run workspace path must not traverse symlinks",
                )
            }
        }
    }

    /** Opens that create or truncate a file and refuse a link at its own name, even one swapped in after a check (CWE-59). */
    val NOFOLLOW_WRITE: List<OpenOption> =
        listOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)

    /**
     * Refuses a single-file download [local] that leaves its own directory or is a link, live or dangling; returns that
     * directory. Open [local] with [NOFOLLOW_WRITE] after it. See ADR-0047 (amendment of 2026-09-30) and ADR-0055.
     */
    fun assertSingleFileTarget(local: Path): Path {
        val parent =
            local.toAbsolutePath().normalize().parent
                ?: throw SecurityException("Single-file download target '$local' has no parent directory")
        assertContained(parent, local)
        assertNoSymlinkComponentsBelow(parent, local)
        return parent
    }

    // Requires every hop of a dangling symlink chain to resolve inside [root], by realpath, never
    // normalized. See ADR-0047.
    fun assertDanglingLinkContained(
        root: Path,
        candidate: Path,
    ) {
        val realRoot = resolveLongestExistingPrefix(root.toAbsolutePath())
        var current = candidate.toAbsolutePath()
        var hops = 0
        while (Files.isSymbolicLink(current) && !Files.exists(current)) {
            if (++hops > MAX_LINK_HOPS) throw SecurityException("symlink chain at '$candidate' is too long")
            current = current.resolveSibling(Files.readSymbolicLink(current))
            if (!resolveLongestExistingPrefix(current).startsWith(realRoot)) {
                throw SecurityException("dangling symlink at '$candidate' leads outside '$root'")
            }
        }
    }

    // True when [path] exists but is not a single-name regular file; a read of a run's file refuses it. See AR-12.
    fun isLinkedOrSpecial(path: Path): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return true
        return isHardLinked(path)
    }

    // True when [path] has more than one link, so containment cannot be decided. See ADR-0047.
    fun isHardLinked(path: Path): Boolean {
        // `as? Number`: some views report nlink as a Long, which `as? Int` would read as unlinked.
        val nlink =
            runCatching {
                Files.readAttributes(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)["nlink"] as? Number
            }.getOrNull()
        return nlink != null && nlink.toLong() > 1
    }

    /** The kernel's own ELOOP bound on Linux. */
    private const val MAX_LINK_HOPS = 40

    // Where a write to [candidate] would land: its own dangling-symlink chain followed and its
    // intermediate symlink components resolved. Companion to [assertDanglingLinkContained].
    fun resolveDanglingLinkTarget(candidate: Path): Path {
        var current = candidate.toAbsolutePath()
        var hops = 0
        while (Files.isSymbolicLink(current) && !Files.exists(current)) {
            if (++hops > MAX_LINK_HOPS) break
            current = current.resolveSibling(Files.readSymbolicLink(current))
        }
        return resolveLongestExistingPrefix(current.toAbsolutePath().normalize())
    }

    private fun resolveLongestExistingPrefix(
        path: Path,
        failOnDanglingLink: Boolean = false,
    ): Path {
        val existing = longestExistingAncestor(path, if (failOnDanglingLink) NO_FOLLOW else FOLLOW) ?: return path
        // An unfollowed walk stops at a dangling link, which has no realpath to contain.
        if (failOnDanglingLink && !Files.exists(existing)) {
            throw DanglingLinkException("Path '$path' passes through the dangling symlink '$existing'")
        }
        val real = existing.toRealPath()
        val remainder = existing.relativize(path)
        return if (remainder.toString().isEmpty()) real else real.resolve(remainder).normalize()
    }

    private fun longestExistingAncestor(
        path: Path,
        options: Array<LinkOption>,
    ): Path? {
        var existing: Path? = path
        while (existing != null && !Files.exists(existing, *options)) {
            existing = existing.parent
        }
        return existing
    }

    private val FOLLOW = emptyArray<LinkOption>()
    private val NO_FOLLOW = arrayOf(LinkOption.NOFOLLOW_LINKS)
}
