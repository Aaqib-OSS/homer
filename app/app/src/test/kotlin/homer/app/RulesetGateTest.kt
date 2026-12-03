package homer.app

import com.charleskorn.kaml.AnchorsAndAliases
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import homer.app.fixtures.repoRoot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every check the tracked `main` ruleset requires is one a pull request still reports (ADR-0084, amendment 2026-12-03). */
class RulesetGateTest {
    private val ruleset = ".github/rulesets/main-pull-requests.json"
    private val githubActionsApp = "15368"
    private val pullRequestTriggers = setOf("pull_request", "pull_request_target")

    /** Required statuses no workflow job reports, each with what posts it. */
    private val externalStatuses = mapOf("homer-ai-review" to "the AI review's commit status (ADR-0091)")

    private val yaml = Yaml(configuration = YamlConfiguration(anchorsAndAliases = AnchorsAndAliases.Permitted()))

    private class PullRequestJob(
        val name: String,
        val matrix: Boolean,
    )

    private fun YamlMap.child(key: String): YamlNode? = entries.entries.firstOrNull { it.key.content == key }?.value

    private fun YamlNode.triggers(): Set<String> =
        when (val on = (this as YamlMap).child("on")) {
            is YamlScalar -> {
                setOf(on.content)
            }

            is YamlList -> {
                on.items.map { (it as YamlScalar).content }.toSet()
            }

            is YamlMap -> {
                on.entries.keys
                    .map { it.content }
                    .toSet()
            }

            else -> {
                emptySet()
            }
        }

    private val pullRequestWorkflows: List<String> =
        File(repoRoot, ".github/workflows")
            .listFiles { f -> f.name.endsWith(".yml") || f.name.endsWith(".yaml") }!!
            .sorted()
            .map { it.readText() }
            .filter { yaml.parseToYamlNode(it).triggers().any { trigger -> trigger in pullRequestTriggers } }

    private val pullRequestJobs: List<PullRequestJob> =
        pullRequestWorkflows.flatMap { text ->
            ((yaml.parseToYamlNode(text) as YamlMap).child("jobs") as YamlMap).entries.map { (key, job) ->
                val name = ((job as YamlMap).child("name") as? YamlScalar)?.content ?: key.content
                PullRequestJob(name, matrix = (job.child("strategy") as? YamlMap)?.child("matrix") != null)
            }
        }

    private val rules =
        Json
            .parseToJsonElement(File(repoRoot, ruleset).readText())
            .jsonObject["rules"]!!
            .jsonArray
            .map { it.jsonObject }

    private fun rule(type: String): JsonObject = rules.single { it["type"]!!.jsonPrimitive.content == type }["parameters"]!!.jsonObject

    @Test
    fun `every required check from GitHub Actions is a job a pull request runs, under that exact name`() {
        val required =
            rule("required_status_checks")["required_status_checks"]!!
                .jsonArray
                .map { it.jsonObject }
                .filter { it["integration_id"]?.jsonPrimitive?.content == githubActionsApp }
                .map { it["context"]!!.jsonPrimitive.content }
        assertTrue(required.isNotEmpty(), "$ruleset requires no GitHub Actions check; move this guard with the rule.")
        for (context in required) {
            val jobs = pullRequestJobs.filter { it.name == context }
            assertTrue(
                jobs.isNotEmpty(),
                "$ruleset requires `$context`, but no job of a pull-request workflow (`pull_request` or `pull_request_target`, `*.yml` or `*.yaml`) has that name.",
            )
            assertTrue(
                jobs.none { it.matrix },
                "$ruleset requires `$context`, a matrix job: its legs report as `$context (…)`, so the check never arrives.",
            )
        }
    }

    @Test
    fun `every required status outside GitHub Actions is one the list names`() {
        val external =
            rule("required_status_checks")["required_status_checks"]!!
                .jsonArray
                .map { it.jsonObject }
                .filter { it["integration_id"]?.jsonPrimitive?.content != githubActionsApp }
                .map { it["context"]!!.jsonPrimitive.content }
        assertEquals(externalStatuses.keys, external.toSet(), "$ruleset requires statuses no workflow job reports.")
    }

    @Test
    fun `the code scanning tool the ruleset waits for is one a pull request runs`() {
        val tools = rule("code_scanning")["code_scanning_tools"]!!.jsonArray.map { it.jsonObject["tool"]!!.jsonPrimitive.content }
        assertEquals(listOf("CodeQL"), tools, "$ruleset waits for a code scanning tool this guard does not know.")
        assertTrue(
            pullRequestWorkflows.any { "github/codeql-action/analyze@" in it },
            "$ruleset waits for CodeQL results, but no pull-request workflow runs github/codeql-action/analyze.",
        )
    }
}
