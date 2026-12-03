package homer.app.runners

import homer.app.infra.PathSafety
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** One entry an [UploadWalk] hands its sink; [relative] is its `/`-joined name below the upload root. */
internal sealed interface UploadEntry {
    val relative: String

    /** A directory resolving inside the root; [descends] is false where the depth cap or the visited set stops the walk. */
    data class Dir(
        override val relative: String,
        val descends: Boolean,
    ) : UploadEntry

    /** A regular file, not hard-linked; [source] is the checked path to open, a contained symlink's realpath. */
    data class File(
        override val relative: String,
        val source: Path,
    ) : UploadEntry
}

// The one upload walk the tar pack and the ssh SFTP upload share; the tree is agent-written, so it owns
// containment (CWE-59), the depth cap (CWE-674) and the visited set (CWE-835). See ADR-0042, ADR-0047.
internal object UploadWalk {
    private val logger = LoggerFactory.getLogger(UploadWalk::class.java)

    /** Directory nesting the walk descends (ADR-0047 rule 4, CWE-674); the ssh download stops at it too. */
    const val MAX_DEPTH = 64

    // Realpath of an operator-configured upload source, so the sinks' symlink refusal does not break a
    // legitimate link; never call on an agent-written path (ADR-0047 rule 2, CWE-59). See ADR-0042.
    fun resolvedUploadSource(local: Path): Path = runCatching { local.toRealPath() }.getOrDefault(local)

    /**
     * The contents of directory [root], minus [excludes], lazily in walk order: real entries before symlinks, each by name.
     * The root's realpath is resolved before this returns, so a missing root fails before the sink acts.
     */
    fun entries(
        root: Path,
        excludes: List<String> = emptyList(),
    ): Sequence<UploadEntry> {
        val walk = Walk(root.toRealPath(), excludes)
        return sequence { with(walk) { walkDir(Frame(walk.realRoot, "", 0, viaLink = false)) } }.constrainOnce()
    }

    /** One directory of the walk: its checked realpath, its name below the root, its depth, and whether a link led here. */
    private data class Frame(
        val dir: Path,
        val prefix: String,
        val depth: Int,
        val viaLink: Boolean,
    )

    private class Walk(
        val realRoot: Path,
        private val excludes: List<String>,
    ) {
        private val visited = mutableSetOf(realRoot)

        suspend fun SequenceScope<UploadEntry>.walkDir(frame: Frame) {
            for ((entry, relative) in listed(frame)) {
                // A contained symlink is walked at its checked realpath, so re-pointing the link changes nothing.
                val source = containedSource(entry)
                when {
                    source == null -> logger.warn("Skipping symlink '{}' escaping the upload root", entry)
                    source.isDirectory() -> dir(frame, entry, source, relative)
                    source.isRegularFile() -> file(entry, source, relative)?.let { yield(it) }
                }
            }
        }

        // Descend on the realpath checked here, never the entry's name: a link repointed after its
        // check would lead out of the root (CWE-59). See ADR-0047's 2026-09-23 amendment.
        private suspend fun SequenceScope<UploadEntry>.dir(
            frame: Frame,
            entry: Path,
            source: Path,
            relative: String,
        ) {
            val real = realPathInside(source)
            if (real == null) {
                logger.warn("Skipping '{}': does not resolve inside the upload root", entry)
                return
            }
            val throughLink = frame.viaLink || real != entry
            val descends = descends(frame, entry, real, throughLink)
            yield(UploadEntry.Dir(relative, descends))
            if (descends) walkDir(Frame(real, relative, frame.depth + 1, throughLink))
        }

        // A real directory is always descended; only a link to a visited one is skipped (ADR-0042).
        private fun descends(
            frame: Frame,
            entry: Path,
            real: Path,
            throughLink: Boolean,
        ): Boolean =
            when {
                frame.depth >= MAX_DEPTH -> {
                    logger.warn("Skipping '{}': upload nesting exceeds {} levels", entry, MAX_DEPTH)
                    false
                }

                // Always add: a real directory's realpath must stop a later link to it.
                !visited.add(real) && throughLink -> {
                    logger.warn("Skipping '{}': already walked as another path", entry)
                    false
                }

                else -> {
                    true
                }
            }

        // A hard link's other name may be outside the root and containment cannot be decided, so it is
        // skipped, not refused: pnpm and Nix dedupe legitimate ones (CWE-59).
        private fun file(
            entry: Path,
            source: Path,
            relative: String,
        ): UploadEntry.File? {
            if (PathSafety.isHardLinked(source)) {
                logger.warn("Skipping '{}': hard-linked file, its other name may be outside the upload root", entry)
                return null
            }
            return UploadEntry.File(relative, source)
        }

        // Names are joined on the way down, never `relativize`d: below a link the directory is a realpath
        // whose absolute form can differ from the root's (ADR-0042).
        private fun listed(frame: Frame): List<Pair<Path, String>> =
            frame.dir
                .listDirectoryEntries()
                // The symlink flag is read once so a flip mid-sort cannot break the comparator; it pins
                // only the order, and handling re-stats each entry safely either way.
                .map { it to Files.isSymbolicLink(it) }
                .sortedWith(compareBy({ it.second }, { it.first.name }))
                .map { (entry, _) -> entry to if (frame.prefix.isEmpty()) entry.name else "${frame.prefix}/${entry.name}" }
                .filterNot { (entry, relative) -> isExcluded(relative, entry.name) }

        // A `/`-prefixed exclude matches that root-anchored path, any other the bare name.
        private fun isExcluded(
            relative: String,
            name: String,
        ): Boolean =
            excludes.any {
                if (it.startsWith("/")) {
                    it.length == relative.length + 1 && it.regionMatches(1, relative, 0, relative.length)
                } else {
                    it == name
                }
            }

        /** What the walk reads for [entry]: the entry, or a symlink's realpath inside the root; null when it escapes. */
        private fun containedSource(entry: Path): Path? = if (Files.isSymbolicLink(entry)) realPathInside(entry) else entry

        /** [path]'s realpath when it resolves inside the root; null when it resolves outside or not at all. */
        private fun realPathInside(path: Path): Path? = runCatching { path.toRealPath() }.getOrNull()?.takeIf { it.startsWith(realRoot) }
    }
}
