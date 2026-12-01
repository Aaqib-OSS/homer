package homer.e2e

import homer.e2e.support.Awaits
import homer.e2e.support.CreateAgentResponse
import homer.e2e.support.E2e
import homer.e2e.support.E2eTestBase
import homer.e2e.support.FileContent
import homer.e2e.support.FileList
import homer.e2e.support.HomerApi
import homer.e2e.support.ReloadResult
import homer.e2e.support.SchemaErrorBody
import homer.e2e.support.SseCollector
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AgentCatalogTest : E2eTestBase() {
    @Test
    fun `agents list contains every fixture agent`() =
        runBlocking {
            val names =
                HomerApi
                    .agents()
                    .agents
                    .map { it.name }
                    .toSet()
            val fixtures =
                setOf(
                    "echo",
                    "fail",
                    "sleeper",
                    "multi-step",
                    "lock-wait",
                    "lock-skip",
                    "lock-kill",
                    "cooldown-lock-skip",
                    "cooldown-key",
                    "parallel-reject",
                    "lock-subject",
                    "lock-queue-cap",
                    "lock-unresolved-placeholder",
                    "inputs",
                    "schema-guard",
                    "artifact-writer",
                    "artifact-name-template",
                    "workspace-clean",
                    "workspace-keep",
                    "asker",
                    "dispatcher",
                    "secret-dispatcher",
                    "secret-echo",
                    "group-dispatcher",
                    "conditional",
                    "timeout-cmd",
                    "parent",
                    "orphan-parent",
                    "maintenance-parent",
                    "continuer",
                    "continued",
                    "json-emitter",
                    "join-refused",
                    "join-cooldown-sub",
                    "runnercmd-local",
                    "runnercmd-check-fail",
                    "runnercmd-external",
                    "nested-parent",
                    // Nested inside nested-parent's own directory: nesting is layout only.
                    "nested-analysis",
                    "file-links",
                    "langgraph-inspect",
                    "langgraph-too-big",
                )
            assertTrue(names.containsAll(fixtures), "missing fixture agents: ${fixtures - names}")
            val echo = HomerApi.agents().agents.first { it.name == "echo" }
            assertTrue(!echo.description.isNullOrBlank())
        }

    @Test
    fun `agents list serves the group of a grouped fixture and null for an ungrouped one`() =
        runBlocking {
            val agents = HomerApi.agents().agents.associateBy { it.name }

            assertEquals("core", agents.getValue("echo").group, "the echo fixture declares `group: core`")
            assertEquals(null, agents.getValue("fail").group, "a fixture without a group must report null")
        }

    @Test
    fun `agents list omits a secret input's default and values but keeps a non-secret default`() =
        runBlocking {
            val inputs =
                HomerApi
                    .agents()
                    .agents
                    .first { it.name == "inputs" }
                    .inputs
                    .orEmpty()
                    .associateBy { it.paramName }

            val apiKey = assertNotNull(inputs["apiKey"], "the inputs fixture must declare an apiKey param")
            assertTrue(apiKey.secret, "the fixture apiKey param must be secret")
            assertEquals(
                null,
                apiKey.default,
                "a secret input's default must not be served by GET /api/v1/agents",
            )
            assertEquals(
                null,
                apiKey.values,
                "a secret input's values must not be served by GET /api/v1/agents",
            )

            val count = assertNotNull(inputs["count"], "the inputs fixture must declare a count param")
            assertEquals("10", count.default, "a non-secret input's default must still be served")
        }

    @Test
    fun `a nested child agent loads and runs independently of its parent`() =
        runBlocking {
            val parent = HomerApi.startRun("nested-parent")
            assertEquals("FINISHED", Awaits.awaitTerminal(parent).status)
            assertTrue(HomerApi.artifact(parent, "cmd_0.out").bodyAsText().contains("nested-parent-ran"))

            val child = HomerApi.startRun("nested-analysis")
            assertEquals("FINISHED", Awaits.awaitTerminal(child).status)
            assertTrue(HomerApi.artifact(child, "cmd_0.out").bodyAsText().contains("nested-analysis-ran"))
        }

    @Test
    fun `files listing omits a symlink escaping the agent directory and keeps a contained one`() =
        runBlocking {
            // CWE-59: file-links ships inside-link -> notes.txt and outside-link -> ../echo/agent.yaml
            // (cp -a in the compose fixtures-init keeps both as links).
            val listing: FileList = HomerApi.decode(E2e.client.get("/api/v1/agents/file-links/files"))
            val paths = listing.entries.map { it.path }.toSet()

            assertTrue("notes.txt" in paths, "the plain file must be listed; got $paths")
            val notes = listing.entries.first { it.path == "notes.txt" }
            val inside =
                assertNotNull(
                    listing.entries.firstOrNull { it.path == "inside-link" },
                    "a symlink resolving inside the agent directory must stay listed; got $paths",
                )
            assertEquals(notes.size, inside.size, "a contained link reports its checked target's size")
            assertTrue("outside-link" !in paths, "a symlink escaping the agent directory must be omitted; got $paths")
        }

    @Test
    fun `agent JSON schema is served`() =
        runBlocking {
            val response = E2e.client.get("/api/v1/schemas/agent")
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("\"properties\""), "response should be the agent JSON schema")
        }

    @Test
    fun `agent create duplicate and invalid names map to 201 409 400`() =
        runBlocking {
            val name = uniqueAgentName("created")
            val created = createAgent(name)
            assertEquals(HttpStatusCode.Created, created.status)
            assertEquals(name, HomerApi.decode<CreateAgentResponse>(created).name)
            // create() writes a template agent.yaml and reloads — visible immediately.
            assertTrue(HomerApi.agents().agents.any { it.name == name })

            assertEquals(HttpStatusCode.Conflict, createAgent("echo").status)
            assertEquals(HttpStatusCode.BadRequest, createAgent("has spaces").status)
        }

    @Test
    fun `files API writes validates deletes and refuses to drop the definition`() =
        runBlocking {
            val name = uniqueAgentName("files")
            assertEquals(HttpStatusCode.Created, createAgent(name).status)

            val listing: FileList = HomerApi.decode(E2e.client.get("/api/v1/agents/$name/files"))
            assertTrue(listing.entries.any { it.path == "agent.yaml" }, "created agent must have a template agent.yaml")

            val template: FileContent = HomerApi.decode(E2e.client.get("/api/v1/agents/$name/files/agent.yaml"))
            assertTrue(template.content.contains(name))

            val invalid = putFile(name, "agent.yaml", "name: $name\ncommands: not-a-list\n")
            assertEquals(HttpStatusCode.UnprocessableEntity, invalid.status)
            val schemaError = E2e.json.decodeFromString<SchemaErrorBody>(invalid.bodyAsText())
            assertTrue(schemaError.errors.isNotEmpty())

            val valid =
                putFile(
                    name,
                    "agent.yaml",
                    """
                    name: $name
                    description: written by the E2E suite
                    commands:
                      - !<cmd>
                        cmd: [echo, created-agent-ran]
                    """.trimIndent() + "\n",
                )
            assertEquals(HttpStatusCode.OK, valid.status)

            assertEquals(HttpStatusCode.OK, putFile(name, "notes.txt", "scratch\n").status)
            assertEquals(HttpStatusCode.NoContent, E2e.client.delete("/api/v1/agents/$name/files/notes.txt").status)

            val refused = E2e.client.delete("/api/v1/agents/$name/files/agent.yaml")
            assertEquals(HttpStatusCode.Forbidden, refused.status)

            // Refused as 400 before any disk touch; a plain file under the same hidden directory
            // still passes. The chain is the 10-segment file-API cap (ADR-0068, SERVER.md).
            val overDeep = (1..10).joinToString("/") { "s$it" } + "/agent.yaml"
            val validDef =
                """
                name: $name
                description: written by the E2E suite
                commands:
                  - !<cmd>
                    cmd: [echo, created-agent-ran]
                """.trimIndent() + "\n"
            assertEquals(HttpStatusCode.BadRequest, putFile(name, overDeep, validDef).status)
            // 8 dirs + agent.yaml = 9 segments: under the 10-segment cap, past
            // MAX_DEPTH — refused only by the new definition-reach gate.
            val underCapOverDeep = (1..8).joinToString("/") { "s$it" } + "/agent.yaml"
            assertEquals(HttpStatusCode.BadRequest, putFile(name, underCapOverDeep, validDef).status)
            assertEquals(HttpStatusCode.BadRequest, putFile(name, ".hidden/tool/agent.yaml", validDef).status)
            assertEquals(
                HttpStatusCode.OK,
                putFile(name, ".hidden/tool/notes.txt", "scratch\n").status,
                "the refusal is definition-only: a plain file under a hidden directory is still writable",
            )
        }

    @Test
    fun `reload emits an SSE event and a rewritten agent is runnable`() =
        runBlocking {
            val name = uniqueAgentName("runnable")
            assertEquals(HttpStatusCode.Created, createAgent(name).status)
            val valid =
                putFile(
                    name,
                    "agent.yaml",
                    """
                    name: $name
                    commands:
                      - !<cmd>
                        cmd: [echo, created-agent-ran]
                    """.trimIndent() + "\n",
                )
            assertEquals(HttpStatusCode.OK, valid.status)

            SseCollector.open("/api/v1/stream/agents").use { sse ->
                val reload: ReloadResult = HomerApi.decode(E2e.client.post("/api/v1/agents/reload"))
                assertFalse(
                    reload.errors.any { name in it },
                    "reload must not report a load error naming the agent it just loaded: ${reload.errors}",
                )
                sse.awaitEvent("agent.reload after POST /agents/reload") { it.event == "agent.reload" }
            }

            val processId = HomerApi.startRun(name)
            val info = Awaits.awaitTerminal(processId)
            assertEquals("FINISHED", info.status)
            assertTrue(HomerApi.artifact(processId, "cmd_0.out").bodyAsText().contains("created-agent-ran"))
        }

    @Test
    fun `files API refuses a definition naming an unlisted host variable and runs one naming a listed one`() =
        runBlocking {
            val name = uniqueAgentName("sysenv")
            assertEquals(HttpStatusCode.Created, createAgent(name).status)

            // JAVA_OPTS is set on the backend but not in the fixture config's agentSysEnvAllowlist.
            val refused = putFile(name, "agent.yaml", hostRefDefinition(name, "JAVA_OPTS"))
            assertEquals(HttpStatusCode.UnprocessableEntity, refused.status)
            val errors = E2e.json.decodeFromString<SchemaErrorBody>(refused.bodyAsText()).errors
            assertTrue(errors.any { "'JAVA_OPTS'" in it }, "the refusal must name the variable: $errors")
            assertFalse(errors.any { "-Xmx" in it }, "the refusal must not carry the variable's value: $errors")

            val listed = putFile(name, "agent.yaml", hostRefDefinition(name, "CONFIG_PATH"))
            assertEquals(HttpStatusCode.OK, listed.status)
            val processId = HomerApi.startRun(name)
            assertEquals("FINISHED", Awaits.awaitTerminal(processId).status)
            assertTrue(HomerApi.artifact(processId, "cmd_0.out").bodyAsText().contains("config/config.json"))
        }

    private fun hostRefDefinition(
        name: String,
        variable: String,
    ) = "name: $name\nenv:\n  HOST_VALUE: \"@SYSENV:$variable\"\ncommands:\n  - !<script>\n    content: printenv HOST_VALUE\n"

    @Test
    fun `reload refuses an agent whose onStop holds a runnerCmd the load rules reject`() =
        runBlocking {
            val name = uniqueAgentName("stopdeny")
            assertEquals(HttpStatusCode.Created, createAgent(name).status)
            try {
                // A local onStop runnerCmd loads: the stop phase gets no extra rejection.
                assertEquals(HttpStatusCode.OK, putFile(name, "agent.yaml", stopRunnerCmdDef(name, "local")).status)
                var reload: ReloadResult = HomerApi.decode(E2e.client.post("/api/v1/agents/reload"))
                // The catalog always holds load-error-sysenv, so the reload is never error-free:
                // the local onStop runnerCmd must simply add no error of its own.
                assertFalse(
                    reload.errors.any { name in it },
                    "a local onStop runnerCmd must load: ${reload.errors}",
                )
                assertTrue(HomerApi.agents().agents.any { it.name == name })

                // An absolute syncToRemote path on an onStop runnerCmd is denied at load, naming the path.
                assertEquals(
                    HttpStatusCode.OK,
                    putFile(name, "agent.yaml", stopRunnerCmdDef(name, "local", syncToRemote = "/etc/passwd")).status,
                )
                reload = HomerApi.decode(E2e.client.post("/api/v1/agents/reload"))
                assertTrue(
                    reload.errors.any { name in it && "invalid runnerCmd sync path '/etc/passwd'" in it },
                    "the denial must name the agent and the sync path: ${reload.errors}",
                )

                // An unknown runner alias on an onStop runnerCmd is denied at load, naming the alias.
                assertEquals(HttpStatusCode.OK, putFile(name, "agent.yaml", stopRunnerCmdDef(name, "ghost")).status)
                reload = HomerApi.decode(E2e.client.post("/api/v1/agents/reload"))
                assertTrue(
                    reload.errors.any { name in it && "references unknown runner 'ghost' in a runnerCmd" in it },
                    "the denial must name the unknown alias: ${reload.errors}",
                )

                // The local-only rule keys on the agent's own runner filter, not the step's runner:.
                assertEquals(HttpStatusCode.OK, putFile(name, "agent.yaml", offLocalStopRunnerCmdDef(name)).status)
                reload = HomerApi.decode(E2e.client.post("/api/v1/agents/reload"))
                assertTrue(
                    reload.errors.any { name in it && "contains a runnerCmd command but uses runner 'e2e-ext'" in it },
                    "the denial must name the agent's runner: ${reload.errors}",
                )
            } finally {
                // A directory that failed to load stays in the catalog as the stale agent, so its
                // definition stays writable: repair it, or every later reload reports the scan error.
                putFile(name, "agent.yaml", stopRunnerCmdDef(name, "local"))
            }
        }

    private fun stopRunnerCmdDef(
        name: String,
        runner: String,
        syncToRemote: String? = null,
    ) = """
        name: $name
        description: written by the E2E suite
        commands:
          - !<cmd>
            cmd: [echo, created-agent-ran]
        onStop:
          - !<runnerCmd>
            runner: $runner
            execute: echo stop-done
        """.trimIndent() +
        (syncToRemote?.let { "\n    syncToRemote:\n      - $it" } ?: "") +
        "\n"

    private fun offLocalStopRunnerCmdDef(name: String) =
        """
        name: $name
        description: written by the E2E suite
        runner: e2e-ext
        commands:
          - !<cmd>
            cmd: [echo, created-agent-ran]
        onStop:
          - !<runnerCmd>
            runner: local
            execute: echo stop-done
        """.trimIndent() + "\n"

    private var counter = 0

    /** Unique per run: agent dirs persist in the volume between suite runs without `down -v`. */
    private fun uniqueAgentName(prefix: String): String {
        counter += 1
        return "e2e-$prefix-${System.currentTimeMillis()}-$counter"
    }

    private suspend fun createAgent(name: String): HttpResponse =
        E2e.client.post("/api/v1/agents") {
            setBody(TextContent("""{"name":${E2e.json.encodeToString(name)}}""", ContentType.Application.Json))
        }

    private suspend fun putFile(
        agent: String,
        path: String,
        content: String,
    ): HttpResponse =
        E2e.client.put("/api/v1/agents/$agent/files/$path") {
            setBody(TextContent("""{"content":${E2e.json.encodeToString(content)}}""", ContentType.Application.Json))
        }
}
