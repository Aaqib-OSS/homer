package homer.architecture

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR-0047 rule 3: in `homer/app/routes/` a process-info lookup goes through `authorizedProcess`, so a
 * missing and a denied run cannot drift apart. app/CLAUDE.md "Architecture tests".
 */
class ProcessLookupTest {
    @Test
    fun `the route tree looks a process up only through the helper and its allowlisted sites`() {
        val sources = ProcessLookups.routesSources()

        assertNoViolations("Process lookups go through authorizedProcess (ADR-0047 rule 3)", ProcessLookups.violations(sources))
        assertEquals(emptyList(), ProcessLookups.staleAllowlist(sources).map { it.text }, "an allowlist entry no longer names a call site")
    }

    @Test
    fun `a route that looks a process up directly is a named violation`() {
        val fixture =
            mapOf(
                "RunRoutes.kt" to
                    """
                    package homer.app.routes

                    private suspend fun replayableAgent(call: ApplicationCall, processManager: ProcessManager) {
                        val info = processManager.getProcessInfo(7)
                        call.respond(info)
                    }
                    """.trimIndent(),
            )

        val violations = ProcessLookups.violations(fixture)

        assertEquals(1, violations.size)
        assertEquals(4, violations.single().line)
        assertEquals("replayableAgent calls getProcessInfo outside authorizedProcess", violations.single().text)
    }

    @Test
    fun `the helper and the allowlisted sites pass`() {
        val fixture =
            mapOf(
                "RouteHelpers.kt" to
                    """
                    internal suspend fun authorizedProcess(id: Int): ProcessInfo? {
                        val info = processManager.getProcessInfo(id)
                        return info
                    }
                    """.trimIndent(),
                "QuestionRoutes.kt" to
                    """
                    private fun questionAnswerRoute() {
                        val askingInfo = processManager.getProcessInfo(question.processId)
                    }
                    """.trimIndent(),
                "StreamingRoutes.kt" to
                    """
                    private fun processEventsStreamRoute() {
                        val info = processManager.getProcessInfo(pid)
                    }
                    """.trimIndent(),
            )

        assertEquals(emptyList(), ProcessLookups.violations(fixture).map { it.text })
    }

    @Test
    fun `an allowlisted site with no lookup is stale`() {
        val fixture =
            mapOf(
                "QuestionRoutes.kt" to "package homer.app.routes\n\nfun questionAnswerRoute() = Unit\n",
                "StreamingRoutes.kt" to
                    """
                    package homer.app.routes

                    private fun processEventsStreamRoute() {
                        val info = processManager.getProcessInfo(pid)
                    }
                    """.trimIndent(),
            )

        val stale = ProcessLookups.staleAllowlist(fixture)

        assertEquals(1, stale.size)
        assertTrue("questionAnswerRoute" in stale.single().text, "the stale entry is named: ${stale.single().text}")
    }
}

/** One `getProcessInfo` call site: the routes file it is in and the function whose body holds it. */
internal data class ProcessLookupSite(
    val file: String,
    val function: String,
)

/**
 * The `getProcessInfo` call sites of `homer/app/routes/`, the one helper allowed to make them and the
 * allowlist beside it. app/CLAUDE.md "Architecture tests".
 */
internal object ProcessLookups {
    /** The lookup token; [KotlinText.codeOnly] has already blanked the comments and strings around it. */
    private const val CALL = "getProcessInfo("

    /** A call outside any block-bodied function, reported against the file so nothing escapes the rule. */
    private const val FILE_SCOPE = "<file>"

    /** The one function allowed to look a process up: the shared load-and-authorize helper. */
    val HELPER = ProcessLookupSite("RouteHelpers.kt", "authorizedProcess")

    /** Sites that look a process up without answering for it, each with why it is not the helper. */
    val ALLOWED: Map<ProcessLookupSite, String> =
        mapOf(
            ProcessLookupSite("QuestionRoutes.kt", "questionAnswerRoute") to
                "the asking run may be purged, so the question's own agentName is the fallback; the 404 it sends is the question's",
            ProcessLookupSite("StreamingRoutes.kt", "processEventsStreamRoute") to
                "a per-event visibility filter on the broadcast stream; it sends no response",
        )

    /** Every `getProcessInfo` call of [sources] (routes file name → source), as its site and line. */
    fun sites(sources: Map<String, String>): List<Pair<ProcessLookupSite, Int>> =
        sources.flatMap { (file, source) ->
            val code = KotlinText.codeOnly(source)
            offsets(code).map { offset -> ProcessLookupSite(file, enclosingFunction(code, offset)) to lineOf(code, offset) }
        }

    /** The calls outside [HELPER] and [ALLOWED], one finding each. */
    fun violations(sources: Map<String, String>): List<Violation> =
        sites(sources)
            .filter { (site, _) -> site != HELPER && site !in ALLOWED }
            .map { (site, line) ->
                violation(routesPath(site.file), line, "${site.function} calls getProcessInfo outside authorizedProcess")
            }

    /** One finding per [ALLOWED] entry [sources] no longer holds, so the allowlist cannot outlive its sites. */
    fun staleAllowlist(sources: Map<String, String>): List<Violation> {
        val found = sites(sources).map { it.first }.toSet()
        return ALLOWED.keys
            .filterNot { it in found }
            .map { site ->
                violation(routesPath(site.file), 1, "allowlisted site ${site.function} no longer calls getProcessInfo; drop it")
            }
    }

    /** The real `homer/app/routes/` sources by file name. */
    fun routesSources(): Map<String, String> =
        routesDir()
            .listFiles { file -> file.extension == "kt" }
            .orEmpty()
            .sortedBy { it.name }
            .associate { it.name to it.readText() }

    private fun routesDir() = File(Sources.repoRoot, "app/app/src/main/kotlin/homer/app/routes")

    private fun routesPath(name: String) = File(routesDir(), name).path

    /** The indices of every [CALL] in [code]. */
    private fun offsets(code: String): List<Int> =
        generateSequence(code.indexOf(CALL).takeIf { it >= 0 }) { code.indexOf(CALL, it + 1).takeIf { next -> next >= 0 } }.toList()

    /**
     * The name of the innermost function whose block body holds [offset] in [code] (already
     * [KotlinText.codeOnly]), or [FILE_SCOPE] when no function does.
     */
    private fun enclosingFunction(
        code: String,
        offset: Int,
    ): String {
        var name: String? = null
        var start = -1
        FUN.findAll(code).forEach { match ->
            val body = KotlinText.bodyStart(code, match.range.last) ?: return@forEach
            if (code[body] != '{') return@forEach
            val end = KotlinText.closingBrace(code, body)
            if (offset in (body + 1) until end && body > start) {
                name = match.groupValues[1]
                start = body
            }
        }
        return name ?: FILE_SCOPE
    }

    /** A `fun` declaration; group 1 is the name, receivers and generics skipped. */
    private val FUN = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]*?\.)?(\w+)\s*\(""")
}
