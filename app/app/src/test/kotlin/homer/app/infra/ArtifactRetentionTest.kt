package homer.app.infra

import homer.app.infra.ArtifactRetention.RetentionPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArtifactRetentionTest {
    /**
     * Builds `root/proj/{workdir/scratch.txt, .homer/bin/homer-ask, artifacts/{decision.json, summary.md, cmd_0.out,
     * sub/report.md}}`, the shape a finished run's workspace has before the retention sweep (sizes: 10B, 10B, 1KB,
     * 10B).
     */
    private class Layout(
        val projectRoot: Path,
        val artifactsDir: Path,
        val workdir: Path,
        val homerDir: Path,
        val decisionJson: Path,
        val summaryMd: Path,
        val cmdOut: Path,
        val reportMd: Path,
    )

    private fun buildLayout(
        root: Path,
        projectRoot: Path = root.resolve("proj"),
    ): Layout {
        val workdir = projectRoot.resolve("workdir")
        val homerDir = projectRoot.resolve(".homer/bin")
        val artifactsDir = projectRoot.resolve("artifacts")
        val subDir = artifactsDir.resolve("sub")
        Files.createDirectories(workdir)
        Files.createDirectories(homerDir)
        Files.createDirectories(subDir)
        Files.writeString(workdir.resolve("scratch.txt"), "scratch")
        Files.writeString(homerDir.resolve("homer-ask"), "#!/bin/sh")
        val decisionJson = artifactsDir.resolve("decision.json")
        Files.write(decisionJson, ByteArray(10))
        val summaryMd = artifactsDir.resolve("summary.md")
        Files.write(summaryMd, ByteArray(10))
        val cmdOut = artifactsDir.resolve("cmd_0.out")
        Files.write(cmdOut, ByteArray(1024))
        val reportMd = subDir.resolve("report.md")
        Files.write(reportMd, ByteArray(10))
        return Layout(projectRoot, artifactsDir, workdir, homerDir, decisionJson, summaryMd, cmdOut, reportMd)
    }

    @Test
    fun `keeps matched files in place and deletes everything else`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("decision.json", "sub/*.md"), Long.MAX_VALUE),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 2, truncated = false), result)
        assertTrue(Files.exists(layout.decisionJson), "decision.json should remain at its original path")
        assertTrue(Files.exists(layout.reportMd), "sub/report.md should remain at its original path")
        assertFalse(Files.exists(layout.workdir), "workdir should be gone")
        assertFalse(Files.exists(layout.homerDir), ".homer should be gone")
        assertFalse(Files.exists(layout.summaryMd), "summary.md should be gone (unmatched)")
        assertFalse(Files.exists(layout.cmdOut), "cmd_0.out should be gone (unmatched)")
        assertTrue(Files.exists(layout.artifactsDir), "artifacts dir should remain")
        assertTrue(Files.exists(layout.reportMd.parent), "sub/ should remain")
    }

    @Test
    fun `glob order wins the byte budget and overflow sets truncated`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                // Exactly fits decision.json (10B) + summary.md (10B), not cmd_0.out (1KB).
                policy = RetentionPolicy(listOf("decision.json", "*.md", "cmd_0.out"), 20),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 2, truncated = true), result)
        assertTrue(Files.exists(layout.decisionJson))
        assertTrue(Files.exists(layout.summaryMd))
        assertFalse(Files.exists(layout.cmdOut), "cmd_0.out overflowed the budget and should be deleted")
    }

    @Test
    fun `no match falls back to full workspace delete`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("nothing-matches-*"), Long.MAX_VALUE),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = false), result)
        assertFalse(Files.exists(layout.projectRoot), "whole project dir should be gone")
    }

    @Test
    fun `symlink in artifacts dir is never retained and never followed`(
        @TempDir root: Path,
        @TempDir outside: Path,
    ) {
        val layout = buildLayout(root)
        val outsideTarget = outside.resolve("host-secret.json")
        Files.write(outsideTarget, ByteArray(5))
        val link = layout.artifactsDir.resolve("link.json")
        Files.createSymbolicLink(link, outsideTarget)

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("*.json"), Long.MAX_VALUE),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 1, truncated = false), result)
        assertTrue(Files.exists(layout.decisionJson), "the real decision.json should be kept")
        assertFalse(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS), "the symlink itself should be deleted")
        assertTrue(Files.exists(outsideTarget), "the symlink's target outside the workspace must be untouched")
    }

    @Test
    fun `oversized artifacts tree retains nothing and flags truncated`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("*.json"), 1_000_000, maxWalkEntries = 3),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = true), result)
        assertFalse(Files.exists(layout.projectRoot), "whole project dir should be gone")
    }

    @Test
    fun `prune at exactly the walk cap retains the kept set`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        // artifacts/, decision.json, summary.md, cmd_0.out, sub/, sub/report.md: exactly the cap.
        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("*.json", "sub/*.md"), Long.MAX_VALUE, maxWalkEntries = 6),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 2, truncated = false), result)
        assertTrue(Files.exists(layout.decisionJson), "decision.json should remain at its original path")
        assertTrue(Files.exists(layout.reportMd), "sub/report.md should remain at its original path")
        assertFalse(Files.exists(layout.summaryMd), "summary.md should be gone (unmatched)")
        assertFalse(Files.exists(layout.cmdOut), "cmd_0.out should be gone (unmatched)")
        assertFalse(Files.exists(layout.workdir), "workdir should be gone")
        assertFalse(Files.exists(layout.homerDir), ".homer should be gone")
    }

    @Test
    fun `prune one entry over the walk cap retains nothing and flags truncated`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)
        Files.writeString(layout.artifactsDir.resolve("extra.txt"), "extra")

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("*.json", "sub/*.md"), Long.MAX_VALUE, maxWalkEntries = 6),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = true), result)
        assertFalse(Files.exists(layout.projectRoot), "whole project dir should be gone")
    }

    @Test
    fun `deleteUnkept keeps kept files and their ancestor dirs and deletes their siblings`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)
        val deepDir = layout.artifactsDir.resolve("sub/deep")
        Files.createDirectories(deepDir)
        Files.writeString(deepDir.resolve("x.txt"), "x")

        val deleted = ArtifactRetention.deleteUnkept(layout.artifactsDir, setOf(layout.reportMd), maxWalkEntries = 16)

        assertTrue(deleted)
        assertTrue(Files.exists(layout.reportMd), "the kept file should remain")
        assertTrue(Files.exists(layout.reportMd.parent), "sub/ holds the kept file and should remain")
        assertTrue(Files.exists(layout.artifactsDir), "the artifacts dir holds the kept file and should remain")
        assertFalse(Files.exists(layout.decisionJson), "the kept file's sibling should be gone")
        assertFalse(Files.exists(layout.summaryMd), "the kept file's sibling should be gone")
        assertFalse(Files.exists(layout.cmdOut), "the kept file's sibling should be gone")
        assertFalse(Files.exists(deepDir), "unkept nested dirs should be gone")
        assertTrue(Files.exists(layout.workdir.resolve("scratch.txt")), "paths outside the artifacts dir are untouched")
        assertTrue(Files.exists(layout.homerDir.resolve("homer-ask")), "paths outside the artifacts dir are untouched")
        assertTrue(Files.exists(layout.projectRoot), "the project root is untouched")
    }

    @Test
    fun `deleteUnkept deletes a symlinked dir inside the artifacts dir without touching its outside target`(
        @TempDir root: Path,
        @TempDir outside: Path,
    ) {
        val layout = buildLayout(root)
        val outsideFile = outside.resolve("host.txt")
        Files.writeString(outsideFile, "host")
        val link = layout.artifactsDir.resolve("escape")
        Files.createSymbolicLink(link, outside)

        val deleted = ArtifactRetention.deleteUnkept(layout.artifactsDir, setOf(layout.decisionJson), maxWalkEntries = 16)

        assertTrue(deleted)
        assertFalse(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS), "the symlink itself should be deleted")
        assertTrue(Files.exists(outside), "the symlink's target outside the workspace must be untouched")
        assertTrue(Files.exists(outsideFile), "the symlink target's file outside the workspace must be untouched")
    }

    @Test
    fun `the delete walk over a tree grown past the walk cap deletes nothing and reports it`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        val deleted = ArtifactRetention.deleteUnkept(layout.artifactsDir, setOf(layout.decisionJson), maxWalkEntries = 3)

        assertFalse(deleted)
        assertTrue(Files.exists(layout.cmdOut), "nothing is deleted past the cap")
        assertTrue(Files.exists(layout.reportMd), "nothing is deleted past the cap")
    }

    @Test
    fun `a tree grown past the walk cap before the delete walk retains nothing and flags truncated`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        // artifacts/, decision.json, summary.md, cmd_0.out, sub/, sub/report.md: exactly the cap.
        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("*.json"), 1_000_000, maxWalkEntries = 6),
                beforeDeleteWalk = { Files.writeString(layout.artifactsDir.resolve("late.txt"), "late") },
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = true), result)
        assertFalse(Files.exists(layout.projectRoot), "whole project dir should be gone")
    }

    @Test
    fun `the delete walk at exactly the walk cap still prunes`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)

        // artifacts/, decision.json, summary.md, cmd_0.out, sub/, sub/report.md
        val deleted = ArtifactRetention.deleteUnkept(layout.artifactsDir, setOf(layout.decisionJson), maxWalkEntries = 6)

        assertTrue(deleted)
        assertTrue(Files.exists(layout.decisionJson))
        assertFalse(Files.exists(layout.cmdOut))
        assertFalse(Files.exists(layout.reportMd.parent))
    }

    @Test
    fun `a huge workdir does not count against the artifacts walk budget`(
        @TempDir root: Path,
    ) {
        val projectRoot = root.resolve("proj")
        val workdir = projectRoot.resolve("workdir")
        val artifactsDir = projectRoot.resolve("artifacts")
        Files.createDirectories(workdir)
        Files.createDirectories(artifactsDir)
        for (i in 0 until 10) {
            Files.writeString(workdir.resolve("scratch-$i.txt"), "scratch")
        }
        val decisionJson = artifactsDir.resolve("decision.json")
        Files.write(decisionJson, ByteArray(10))

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = artifactsDir,
                policy = RetentionPolicy(listOf("decision.json"), Long.MAX_VALUE, maxWalkEntries = 5),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 1, truncated = false), result)
        assertTrue(Files.exists(decisionJson), "decision.json should remain at its original path")
        assertFalse(Files.exists(workdir), "workdir should be gone")
    }

    @Test
    fun `sibling delete survives a redundant path segment in artifactsDir`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)
        // `Path.equals` is structural, so "proj/./artifacts" differs from "proj/artifacts": the sibling-delete pass
        // must still recognize it as artifactsDir by file name, not stream-delete it as a sibling.
        val artifactsDirWithRedundantSegment = layout.projectRoot.resolve("./artifacts")

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = artifactsDirWithRedundantSegment,
                policy = RetentionPolicy(listOf("decision.json"), Long.MAX_VALUE),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 1, truncated = false), result)
        assertTrue(Files.exists(layout.decisionJson), "decision.json should remain, not be swept up as a false sibling")
        assertFalse(Files.exists(layout.workdir), "workdir should still be gone")
    }

    @Test
    fun `refuses to prune a dir outside the workspace root`(
        @TempDir narrowRoot: Path,
        @TempDir outside: Path,
    ) {
        val artifactsDir = outside.resolve("artifacts")
        Files.createDirectories(artifactsDir)
        Files.write(artifactsDir.resolve("decision.json"), ByteArray(10))

        assertFailsWith<SecurityException> {
            ArtifactRetention.prune(
                workspaceRoot = narrowRoot,
                artifactsDir = artifactsDir,
                policy = RetentionPolicy(listOf("*.json"), Long.MAX_VALUE),
            )
        }

        assertTrue(Files.exists(artifactsDir.resolve("decision.json")), "nothing outside the root should be deleted")
    }

    @Test
    fun `a missing artifacts dir deletes the whole project dir`(
        @TempDir root: Path,
    ) {
        val layout = buildLayout(root)
        layout.artifactsDir.toFile().deleteRecursively()

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("*.json"), Long.MAX_VALUE),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = false), result)
        assertFalse(Files.exists(layout.projectRoot), "whole project dir should be gone")
    }

    @Test
    fun `an artifacts dir without a parent prunes nothing`(
        @TempDir root: Path,
    ) {
        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = Path.of("artifacts"),
                policy = RetentionPolicy(listOf("*.json"), Long.MAX_VALUE),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = false), result)
    }

    private fun buildNestedLayout(root: Path): Layout = buildLayout(root, root.resolve("TICKET-1/proj"))

    @Test
    fun `missing artifacts dir fallback removes the empty parent folder`(
        @TempDir root: Path,
    ) {
        val layout = buildNestedLayout(root)
        layout.artifactsDir.toFile().deleteRecursively()

        ArtifactRetention.prune(
            workspaceRoot = root,
            artifactsDir = layout.artifactsDir,
            policy = RetentionPolicy(listOf("*.json"), Long.MAX_VALUE),
        )

        assertFalse(Files.exists(layout.projectRoot), "project dir should be gone")
        assertFalse(Files.exists(root.resolve("TICKET-1")), "empty parent should be gone")
    }

    @Test
    fun `walk cap fallback removes the empty parent folder`(
        @TempDir root: Path,
    ) {
        val layout = buildNestedLayout(root)

        ArtifactRetention.prune(
            workspaceRoot = root,
            artifactsDir = layout.artifactsDir,
            policy = RetentionPolicy(listOf("*.json"), 1_000_000, maxWalkEntries = 3),
        )

        assertFalse(Files.exists(layout.projectRoot), "project dir should be gone")
        assertFalse(Files.exists(root.resolve("TICKET-1")), "empty parent should be gone")
    }

    @Test
    fun `no-match fallback removes the empty parent folder`(
        @TempDir root: Path,
    ) {
        val layout = buildNestedLayout(root)

        ArtifactRetention.prune(
            workspaceRoot = root,
            artifactsDir = layout.artifactsDir,
            policy = RetentionPolicy(listOf("nothing-matches-*"), Long.MAX_VALUE),
        )

        assertFalse(Files.exists(layout.projectRoot), "project dir should be gone")
        assertFalse(Files.exists(root.resolve("TICKET-1")), "empty parent should be gone")
    }

    @Test
    fun `deleteUnkept failure fallback removes the empty parent folder`(
        @TempDir root: Path,
    ) {
        val layout = buildNestedLayout(root)

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("*.json"), 1_000_000, maxWalkEntries = 6),
                beforeDeleteWalk = { Files.writeString(layout.artifactsDir.resolve("late.txt"), "late") },
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = true), result)
        assertFalse(Files.exists(layout.projectRoot), "project dir should be gone")
        assertFalse(Files.exists(root.resolve("TICKET-1")), "empty parent should be gone")
    }

    @Test
    fun `kept files keep projectRoot and its parent`(
        @TempDir root: Path,
    ) {
        val layout = buildNestedLayout(root)

        val result =
            ArtifactRetention.prune(
                workspaceRoot = root,
                artifactsDir = layout.artifactsDir,
                policy = RetentionPolicy(listOf("decision.json"), Long.MAX_VALUE),
            )

        assertEquals(ArtifactRetention.PruneResult(keptFiles = 1, truncated = false), result)
        assertTrue(Files.exists(layout.projectRoot), "kept-files path keeps projectRoot")
        assertTrue(Files.exists(root.resolve("TICKET-1")), "kept-files path keeps the parent")
    }

    @Test
    fun `a parent that cannot be removed is reported and never fails the prune`(
        @TempDir root: Path,
    ) {
        val layout = buildNestedLayout(root)
        val failures = mutableListOf<Pair<String, Throwable>>()
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-x------"))
        try {
            val result =
                ArtifactRetention.prune(
                    workspaceRoot = root,
                    artifactsDir = layout.artifactsDir,
                    policy = RetentionPolicy(listOf("nothing-matches-*"), Long.MAX_VALUE),
                    onAncestorFailure = { relativePath, failure -> failures.add(relativePath to failure) },
                )

            assertEquals(ArtifactRetention.PruneResult(keptFiles = 0, truncated = false), result)
        } finally {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        }

        assertFalse(Files.exists(layout.projectRoot), "project dir should be gone")
        assertTrue(Files.exists(root.resolve("TICKET-1")), "the parent that could not be removed survives")
        val reported = failures.single()
        assertEquals("TICKET-1", reported.first, "the failure names the root-relative path")
        assertEquals("AccessDeniedException", reported.second::class.simpleName)
    }
}
