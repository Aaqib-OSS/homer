package homer.app.runners

import homer.app.infra.PathSafety
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * [UploadWalk] over generated trees of directories, files, hard links and symlinks (to the root, ancestors, each other,
 * outside the root, dangling): the tree is agent-written (CWE-59, CWE-835), so no file handed on may resolve outside.
 */
class UploadWalkPropertyTest {
    @TempDir
    lateinit var tmp: Path

    private var created = 0

    /** A symlink in directory [at] to target [target], both indexes into what exists when it is made. */
    private data class LinkSpec(
        val at: Int,
        val target: Int,
        val relative: Boolean,
    )

    private data class TreeSpec(
        val dirs: List<String>,
        val files: List<Int>,
        val hardLinks: List<Int>,
        val links: List<LinkSpec>,
    )

    private val trees =
        Arb.bind(
            Arb.list(Arb.element("a", "a/b", "a/b/c", "d", "d/e"), 0..5),
            Arb.list(Arb.int(0..20), 0..5),
            Arb.list(Arb.int(0..20), 0..2),
            Arb.list(Arb.bind(Arb.int(0..60), Arb.int(0..60), Arb.boolean(), ::LinkSpec), 0..10),
            ::TreeSpec,
        )

    /** Builds [spec] under a fresh directory, beside an outside directory holding [SECRET]; returns the upload root. */
    private fun build(spec: TreeSpec): Path {
        val base = tmp.resolve("t${created++}").createDirectories()
        val root = base.resolve("root").createDirectories()
        val outside = base.resolve("outside").createDirectories()
        val secret = outside.resolve("secret.txt").also { it.writeText(SECRET) }
        val dirs = listOf(root) + spec.dirs.distinct().map { root.resolve(it).createDirectories() }
        val files = spec.files.mapIndexed { i, at -> dirs[at % dirs.size].resolve("f$i.txt").also { it.writeText("inside") } }
        spec.hardLinks.forEachIndexed { i, at -> Files.createLink(dirs[at % dirs.size].resolve("h$i.txt"), secret) }
        val targets = (dirs + files + listOf(outside, secret, base, root.resolve("missing"), outside.resolve("missing"))).toMutableList()
        spec.links.forEachIndexed { i, link ->
            val at = dirs[link.at % dirs.size]
            val target = targets[link.target % targets.size]
            val text = if (link.relative) at.relativize(target).takeIf { it.toString().isNotEmpty() } ?: Path.of(".") else target
            targets.add(Files.createSymbolicLink(at.resolve("l$i"), text))
        }
        return root
    }

    @Test
    fun `the walk terminates and hands on no file resolving outside the root, hard-linked or outside's content`() =
        runTest {
            checkAll(trees) { spec ->
                val root = build(spec)
                val realRoot = root.toRealPath()

                val entries = assertTimeoutPreemptively(Duration.ofSeconds(10)) { UploadWalk.entries(root).toList() }

                // Each directory is walked at most once by name and once through a link.
                val onDisk = Files.walk(root).use { it.count() }
                assertTrue(entries.size <= 2 * onDisk, "${entries.size} entries from $onDisk paths: $entries")
                entries.filterIsInstance<UploadEntry.File>().forEach { file ->
                    assertTrue(file.source.toRealPath().startsWith(realRoot), "$file resolves outside $realRoot")
                    assertFalse(PathSafety.isHardLinked(file.source), "$file is hard-linked")
                    assertNotEquals(SECRET, file.source.readText(), "$file carries the outside file's content")
                }
            }
        }

    private companion object {
        const val SECRET = "SECRET"
    }
}
