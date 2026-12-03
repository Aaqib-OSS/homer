package homer.app

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import homer.app.fixtures.DockerfileStages
import homer.app.fixtures.repoRoot
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CI's defences against a Maven Central `429` stay wired (ADR-0084, amendments 2026-12-02 and 2026-12-03); each breaks silently. */
class E2eGradleCacheGateTest {
    private val ci = ".github/workflows/ci.yml"
    private val override = "docker-compose.e2e.gradle-home.yml"
    private val yaml = Yaml(configuration = YamlConfiguration(anchorsAndAliases = AnchorsAndAliases.Permitted()))

    private fun text(path: String) = File(repoRoot, path).readText()

    private fun YamlMap.child(key: String): YamlNode? = entries.entries.firstOrNull { it.key.content == key }?.value

    private fun YamlNode?.path(vararg keys: String): YamlNode? = keys.fold(this) { node, key -> (node as? YamlMap)?.child(key) }

    private fun services(path: String): Map<String, YamlNode> =
        (yaml.parseToYamlNode(text(path)).path("services") as YamlMap).entries.entries.associate { it.key.content to it.value }

    @Test
    fun `gradle properties raise the dependency retries as system properties, the only form Gradle reads`() {
        val props = Properties().apply { File(repoRoot, "app/gradle.properties").reader().use(::load) }
        val attempts = props.getProperty("systemProp.org.gradle.internal.repository.max.tentatives")?.toIntOrNull()
        val backoff = props.getProperty("systemProp.org.gradle.internal.repository.initial.backoff")?.toIntOrNull()
        assertTrue(attempts != null && attempts > 3, "Dependency downloads are back to Gradle's default of 3 attempts.")
        assertTrue(backoff != null && backoff >= 1000, "Dependency downloads are back to Gradle's default 1 s first wait.")
        val inert = props.stringPropertyNames().filter { it.startsWith("org.gradle.internal.repository.") }
        assertEquals(emptyList(), inert, "Without `systemProp.` Gradle never reads these: $inert")
    }

    @Test
    fun `every image the E2E stack builds starts from its half of CI's Gradle seed`() {
        val seeded = services(override)
        for ((name, service) in services("docker-compose.e2e.yml")) {
            val dockerfile = (service.path("build", "dockerfile") as? YamlScalar)?.content ?: continue
            val half = if (dockerfile == "app/e2e/Dockerfile") "/e2e" else "/app"
            val context = (seeded[name].path("build", "additional_contexts", "gradle-home") as? YamlScalar)?.content
            assertTrue(
                context != null && context.startsWith("\${E2E_GRADLE_HOME:?") && context.endsWith(half),
                "$override does not pass service `$name` (built from $dockerfile) the `$half` seed: $context",
            )
        }
    }

    @Test
    fun `the E2E Dockerfile starts from an empty gradle-home unless a build passes one`() {
        val dockerfile = DockerfileStages(text("app/e2e/Dockerfile"))
        val seed = dockerfile.stage("gradle-home")
        assertTrue(seed.base == "scratch" && seed.instructions.isEmpty(), "app/e2e/Dockerfile stage `gradle-home` is no longer empty.")
        val runner = dockerfile.stages.last().instructions
        val copy = runner.indexOf("COPY --from=gradle-home / /root/.gradle/")
        val firstGradle = runner.indexOfFirst { it.startsWith("RUN ") && "./gradlew" in it }
        assertTrue(copy in 0 until firstGradle, "app/e2e/Dockerfile runs Gradle before it copies the seed in.")
    }

    @Test
    fun `the E2E job builds through the override, and only a push to main saves the seed`() {
        val workflow = text(ci)
        assertTrue(
            "COMPOSE_FILE: docker-compose.e2e.yml:$override" in workflow,
            "$ci job `homer-e2e` no longer layers $override, so its image builds start cold.",
        )
        val export = workflow.substringAfter("id: gradle-home-export").substringBefore("run:")
        assertTrue(
            "github.event_name == 'push'" in export && "github.ref == 'refs/heads/main'" in export,
            "$ci exports a Gradle seed outside a push to main; a pull request could plant one that main reuses.",
        )
        val exportRun = workflow.substringAfter("id: gradle-home-export").substringAfter("run:").substringBefore("- uses:")
        assertTrue(
            "tools/ci/gradle-home.sh export " in exportRun && "tools/ci/gradle-home.sh copy " in exportRun,
            "$ci builds its seed without tools/ci/gradle-home.sh, the one recipe release.yml shares.",
        )
        val saves = Regex("""uses: actions/cache/save@[^\n]*\n((?:\s{8,}.*\n)+)""").findAll(workflow).map { it.groupValues[1] }.toList()
        assertTrue(saves.isNotEmpty(), "$ci has no seed save; move this guard with it.")
        for (save in saves) {
            assertTrue(
                "steps.gradle-home-export.outcome == 'success'" in save,
                "$ci saves a cache without the main-only export having run:\n$save",
            )
            assertTrue("continue-on-error: true" in save, "$ci's seed save no longer tolerates a lost race:\n$save")
        }
    }

    @Test
    fun `no setup-gradle step cleans the cache it saves, which would drop the POMs verification reads`() {
        val setupGradle = Regex("""uses: gradle/actions/setup-gradle@[^\n]*\n((?:\s{8,}.*\n)*)""")
        val workflows = File(repoRoot, ".github/workflows").listFiles { f -> f.extension in setOf("yml", "yaml") }!!.sorted()
        assertTrue(workflows.any { setupGradle.containsMatchIn(it.readText()) }, "No workflow runs setup-gradle; move this guard with it.")
        for (file in workflows) {
            for (step in setupGradle.findAll(file.readText())) {
                assertTrue(
                    step.groupValues[1].lines().any { it.trim() == "cache-cleanup: never" },
                    ".github/workflows/${file.name} runs setup-gradle with its cache cleanup, which deletes the POMs " +
                        "dependency verification downloads again on every run:\n${step.value}",
                )
            }
        }
    }
}
