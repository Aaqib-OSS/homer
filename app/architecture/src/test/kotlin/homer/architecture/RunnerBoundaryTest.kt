package homer.architecture

import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import com.lemonappdev.konsist.api.declaration.KoImportDeclaration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `:homer-runner` reaches `homer.app` code only through `:runner-protocol`, so its fat jar carries no
 * server, SQLite, Kubernetes or SSH classes (ADR-0119). The runner keeps the `homer.app.*` packages it
 * shares with `:app`, so the module boundary is checked on imports, not on package names.
 */
class RunnerBoundaryTest {
    @Test
    fun `the runner imports no homer app code the runner protocol module does not declare`() {
        val declared = declaredFqns(Sources.main(PROTOCOL))
        assertTrue(
            "homer.app.runners.TarStreams" in declared,
            "the $PROTOCOL scope resolved to ${declared.size} declarations; the module's sources were not read",
        )
        val imports =
            runnerScopes()
                .flatMap { it.files }
                .flatMap { file -> file.imports.map { file to it } }
        assertTrue(
            imports.any { (_, import) -> import.name.startsWith(HOMER_APP) },
            "the rule found no $HOMER_APP import in :homer-runner; the runner scope did not resolve",
        )
        val violations =
            imports
                .filter { (_, import) -> import.name.startsWith(HOMER_APP) && import.name !in declared }
                .map { (file, import) -> violation(import, outsideBoundary(file, import)) }
        assertNoViolations(
            ":homer-runner depends on :runner-protocol for homer.app code (ADR-0119, app/CLAUDE.md \"Layered architecture\")",
            violations,
        )
    }

    @Test
    fun `an import from another module is outside the boundary and a moved one is not`() {
        val declared = setOf("homer.app.runners.TarStreams", "homer.app.models.isHttpsOrLoopbackHttpUrl")

        assertEquals(emptyList(), outsideProtocolImports(listOf("homer.app.runners.TarStreams"), declared))
        assertEquals(
            listOf("homer.app.models.AppConfig", "homer.app.services.ProcessManager"),
            outsideProtocolImports(
                listOf("homer.app.models.AppConfig", "io.ktor.server.engine.embeddedServer", "homer.app.services.ProcessManager"),
                declared,
            ),
        )
    }
}

private const val PROTOCOL = "runner-protocol"
private const val HOMER_APP = "homer.app."

private fun runnerScopes(): List<KoScope> = listOf(Sources.main("homer-runner"), Sources.test("homer-runner"))

/** The `homer.app.*` imports of [imports] that no declaration of the protocol module provides. */
internal fun outsideProtocolImports(
    imports: List<String>,
    declared: Set<String>,
): List<String> = imports.filter { it.startsWith(HOMER_APP) && it !in declared }

/** Every fully-qualified name the main sources of [scope] declare, top-level declarations only. */
internal fun declaredFqns(scope: KoScope): Set<String> =
    scope.files
        .flatMap { file ->
            val pkg = file.packagee?.name ?: return@flatMap emptyList()
            val names =
                file.classes().map { it.name } +
                    file.interfaces().map { it.name } +
                    file.objects().map { it.name } +
                    file.functions().map { it.name } +
                    file.properties().map { it.name }
            names.map { "$pkg.$it" }
        }.toSet()

private fun outsideBoundary(
    file: KoFileDeclaration,
    import: KoImportDeclaration,
): String = "${file.name} imports ${import.name}; :homer-runner may use homer.app code only from :runner-protocol (ADR-0119)"
