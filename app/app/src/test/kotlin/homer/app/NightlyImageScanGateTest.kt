package homer.app

import homer.app.fixtures.repoRoot
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/** The nightly image scan survives a Maven Central `429` in its image builds (ADR-0113, amendment 2026-12-03). */
class NightlyImageScanGateTest {
    private val nightly = ".github/workflows/nightly.yml"

    @Test
    fun `every image the scan builds goes through the build retry with a backoff`() {
        val step =
            File(repoRoot, nightly)
                .readText()
                .substringAfter("- name: Build the images")
                .substringBefore("- name:")
                .lines()
                .map { it.trim() }
        assertTrue(
            step.containsAll(
                listOf(
                    "for attempt in 1 2 3; do",
                    "docker build \"\$@\" && return 0",
                    "[ \"\$attempt\" -lt 3 ] || return 1",
                    "sleep \$((attempt * 60))",
                ),
            ),
            "$nightly step `Build the images` no longer retries a failed build with a backoff; a single `429` " +
                "skips the scan again.",
        )
        val builds = step.filter { "docker build" in it || it.startsWith("build ") }
        assertTrue(
            builds.size == 4 && builds.drop(1).all { it.startsWith("build -f ") },
            "$nightly builds an image outside the retry: $builds",
        )
    }
}
