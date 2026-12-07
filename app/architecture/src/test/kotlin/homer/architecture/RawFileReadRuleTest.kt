package homer.architecture

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-0047 rules 2 and 4: a file a run, an agent or a runner can write is read only through
 * `FileOperations.readTextBounded`; the raw reads left are operator-owned or not filesystem paths,
 * and each is allowlisted here with its reason (CWE-400, CWE-59).
 */
class RawFileReadRuleTest {
    @Test
    fun `app and runner-protocol main code read a run file only through the bounded read`() {
        val sources =
            (Sources.appMain.files + Sources.main("runner-protocol").files)
                .associate { it.path to File(it.path).readText() }
        val violations =
            rawReadsOutsideAllowlist(
                sources,
                ALLOWLIST,
            ).map {
                Violation(
                    path = if (File(it.path).isAbsolute) Sources.repoPath(it.path) else it.path,
                    line = it.line,
                    text = "raw ${it.call}; read through FileOperations.readTextBounded instead (CWE-400, CWE-59, ADR-0047)",
                )
            }
        assertNoViolations("Raw reads of run-writable paths are bounded (ADR-0047 rules 2 and 4)", violations)
    }

    @Test
    fun `a raw read outside the allowlist is flagged`() {
        val flagged =
            rawReadsOutsideAllowlist(
                mapOf("/repo/app/src/main/kotlin/Foo.kt" to "val text = path.readText()\n"),
                emptyMap(),
            )

        assertEquals(listOf("Foo.kt"), flagged.map { it.file })
        assertEquals(1, flagged.single().line)
    }

    @Test
    fun `every raw-read shape is flagged`() {
        val flagged =
            rawReadsOutsideAllowlist(
                mapOf(
                    "/repo/app/src/main/kotlin/A.kt" to "val bytes = path.readAllBytes()\n",
                    "/repo/app/src/main/kotlin/B.kt" to "val text = Files.readString(path)\n",
                    "/repo/app/src/main/kotlin/C.kt" to "val more = stream.readBytes()\n",
                    "/repo/app/src/main/kotlin/D.kt" to "val lines = path.readLines()\n",
                    "/repo/app/src/main/kotlin/E.kt" to "val lines = Files.readAllLines(path)\n",
                ),
                emptyMap(),
            )

        assertEquals(listOf("A.kt", "B.kt", "C.kt", "D.kt", "E.kt"), flagged.map { it.file })
    }

    @Test
    fun `a raw read in a comment or a string is not flagged`() {
        val flagged =
            rawReadsOutsideAllowlist(
                mapOf(
                    "/repo/app/src/main/kotlin/D.kt" to
                        """
                        // path.readText() is banned here
                        /* Files.readString(path) too */
                        val label = "call readText(path) on a run file"
                        val bounded = ops.readTextBounded(path, 1024)
                        """.trimIndent(),
                ),
                emptyMap(),
            )

        assertEquals(emptyList(), flagged)
    }

    @Test
    fun `an allowlisted file is skipped, and one that no longer needs the entry is flagged`() {
        val allowed = mapOf("/repo/app/src/main/kotlin/Allowed.kt" to "val raw = path.readText()\n")

        assertEquals(emptyList(), rawReadsOutsideAllowlist(allowed, mapOf("Allowed.kt" to "operator-owned config")))
        assertEquals(
            listOf("Allowed.kt"),
            rawReadsOutsideAllowlist(
                mapOf("/repo/app/src/main/kotlin/Allowed.kt" to "val clean = ops.readTextBounded(path, 1024)\n"),
                mapOf("Allowed.kt" to "operator-owned config"),
            ).map { it.file },
        )
    }

    @Test
    fun `every allowlist entry carries a reason`() {
        ALLOWLIST.forEach { (file, reason) ->
            assertTrue(reason.isNotBlank(), "$file has no reason")
        }
    }

    private companion object {
        /**
         * The raw reads left in `:app` and `:runner-protocol` main, each with why it may stay. A read of
         * a run/agent/runner path never belongs here; a stale entry (one whose file no longer matches)
         * fails the rule.
         */
        val ALLOWLIST =
            mapOf(
                "AgentScanner.kt" to "agent-definition loader: operator-owned agents search path",
                "AgentSchemaValidator.kt" to "classpath schema resource, not a filesystem path",
                "QuestionsWorkspaceSetup.kt" to "classpath helper scripts, not a filesystem path",
                "ProcessGroupSupport.kt" to "/proc/<pid> reads, not files a run writes",
                "RunnerProtocolRoutes.kt" to "bounded request-body read over BoundedInputStream, not a file",
            )
    }
}

/** One raw read found in a source file: where it is and what it calls. */
internal data class RawRead(
    val path: String,
    val file: String,
    val line: Int,
    val call: String,
)

/** A `readText(`/`readLines(`/`readBytes(`/`readAllBytes(` call, or `Files.readString`/`Files.readAllLines`; `readTextBounded(` does not match. */
private val RAW_READ = Regex("""\b(readText|readLines|readBytes|readAllBytes)\s*\(|Files\s*\.\s*(readString|readAllLines)\b""")

/**
 * Raw reads in [sources] (path → source) outside [allowlist] (file name → one-line reason), plus an
 * entry per allowlist file that no longer matches, so the allowlist cannot rot (ADR-0047 rules 2 and 4).
 */
internal fun rawReadsOutsideAllowlist(
    sources: Map<String, String>,
    allowlist: Map<String, String>,
): List<RawRead> {
    val found = mutableListOf<RawRead>()
    val matched = mutableSetOf<String>()
    sources.forEach { (path, source) ->
        val file = File(path).name
        val code = KotlinText.codeOnly(source)
        RAW_READ.findAll(code).forEach { match ->
            if (file in allowlist) {
                matched += file
            } else {
                found += RawRead(path, file, lineOf(code, match.range.first), match.value.trim())
            }
        }
    }
    allowlist.keys.filterNot { it in matched }.forEach {
        found += RawRead(it, it, 1, "allowlisted, but no raw read remains")
    }
    return found
}
