package homer.app.services

import homer.app.exceptions.QueryParamValidationException
import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.fixtures.TestFixtures.firstText
import homer.app.infra.AgentInputResolver
import homer.app.models.Agent
import homer.app.models.AgentMcpConfig
import homer.app.models.McpServerConfig
import homer.app.models.Param
import homer.app.models.ParamSource
import homer.app.models.ParamType
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.RunStartRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The per-agent MCP tools: schema mapping, the exposure filter and the tool-call start path. See ADR-0018. */
class McpAgentToolsTest {
    private lateinit var agentsService: AgentsService
    private lateinit var agentRunStarter: AgentRunStarter
    private lateinit var processManager: ProcessManager
    private lateinit var artifactService: ArtifactService
    private lateinit var broadcaster: ProcessEventBroadcaster
    private var resolvedInputs: Map<String, String>? = null

    @BeforeEach
    fun setup() {
        agentsService = mockk(relaxed = true)
        every { agentsService.agents } returns emptyMap()
        agentRunStarter = mockk()
        coEvery { agentRunStarter.start(any(), any(), any(), any()) } coAnswers {
            resolvedInputs = firstArg<RunStartRequest>().resolveInputs.invoke()
            RUN_ID
        }
        processManager = mockk(relaxed = true)
        artifactService = mockk()
        broadcaster = ProcessEventBroadcaster()
        resolvedInputs = null
    }

    @AfterEach
    fun teardown() {
        unmockkAll()
    }

    private fun agentTools(config: McpServerConfig = McpServerConfig(enabled = true)) =
        McpAgentTools(
            agentsService = agentsService,
            agentInputResolver = AgentInputResolver(),
            agentRunStarter = agentRunStarter,
            runOutcome = McpRunOutcome(processManager, artifactService, broadcaster),
            mcpConfig = config,
            logger = TestFixtures.mockLogger(),
        )

    private fun request(arguments: JsonObject? = null) = CallToolRequest(CallToolRequestParams(name = "test", arguments = arguments))

    private fun optedInAgent(name: String) = AgentFixtures.simpleAgent(name = name).copy(mcp = AgentMcpConfig(enabled = true))

    // ========== toolSchemaFor ==========

    @Test
    fun `toolSchemaFor maps query and body params, excludes headers, injects _wait`() {
        val agent =
            AgentFixtures.simpleAgent(name = "schema_agent").copy(
                inputs =
                    listOf(
                        Param(paramName = "q", type = ParamType.STRING, src = ParamSource.QUERY),
                        Param(paramName = "n", type = ParamType.NUMBER, src = ParamSource.BODY, required = false),
                        Param(paramName = "secret", src = ParamSource.HEADER),
                    ),
            )

        val schema = agentTools().toolSchemaFor(agent)

        val properties = assertNotNull(schema.properties)
        assertEquals(setOf("q", "n", "_wait"), properties.keys)
        assertEquals("string", ((properties["q"] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("number", ((properties["n"] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals(listOf("q"), schema.required)
    }

    @Test
    fun `toolSchemaFor merges inputSchema properties and required`() {
        val inputSchema =
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("service") { put("type", "string") }
                }
                putJsonArray("required") { add(JsonPrimitive("service")) }
            }
        val agent = AgentFixtures.simpleAgent(name = "schema_merge").copy(inputSchema = inputSchema)

        val schema = agentTools().toolSchemaFor(agent)

        val properties = assertNotNull(schema.properties)
        assertEquals(setOf("service", "_wait"), properties.keys)
        assertEquals(listOf("service"), schema.required)
    }

    @Test
    fun `typed params map to real JSON schema types and constraints`() {
        val agent =
            AgentFixtures.simpleAgent(name = "typed_schema").copy(
                inputs =
                    listOf(
                        Param(
                            paramName = "environment",
                            type = ParamType.STR,
                            values = listOf("dev", "staging", "prod"),
                        ),
                        Param(
                            paramName = "count",
                            type = ParamType.INT,
                            min = 1.0,
                            max = 100.0,
                            required = false,
                            default = "10",
                        ),
                        Param(paramName = "ratio", type = ParamType.NUM, required = false),
                        Param(paramName = "dryRun", type = ParamType.BOOL, required = false),
                        Param(paramName = "ticket", type = ParamType.STR, pattern = "^[A-Z]+-[0-9]+$", required = false),
                    ),
            )
        val schema = agentTools().toolSchemaFor(agent)
        val props = assertNotNull(schema.properties)

        val env = props["environment"]!!.jsonObject
        assertEquals("string", env["type"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("dev", "staging", "prod"),
            env["enum"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val count = props["count"]!!.jsonObject
        assertEquals("integer", count["type"]!!.jsonPrimitive.content)
        assertEquals(1L, count["minimum"]!!.jsonPrimitive.long)
        assertEquals(100L, count["maximum"]!!.jsonPrimitive.long)
        assertEquals(10L, count["default"]!!.jsonPrimitive.long)

        assertEquals("number", props["ratio"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("boolean", props["dryRun"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            "^[A-Z]+-[0-9]+$",
            props["ticket"]!!.jsonObject["pattern"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `tool schema drops a secret input's default and values on every typed arm`() {
        // Any run-grant holder reads this schema. See ADR-0071.
        val agent =
            AgentFixtures.simpleAgent(name = "secret_schema").copy(
                inputs =
                    listOf(
                        Param(
                            paramName = "token",
                            type = ParamType.STR,
                            required = false,
                            secret = true,
                            values = listOf("abc", "def"),
                            default = "super-secret-default",
                        ),
                        Param(
                            paramName = "pin",
                            type = ParamType.INT,
                            required = false,
                            secret = true,
                            values = listOf("1234", "5678"),
                            default = "1234",
                        ),
                        Param(
                            paramName = "ratio",
                            type = ParamType.NUM,
                            required = false,
                            secret = true,
                            values = listOf("0.25", "0.5"),
                            default = "0.25",
                        ),
                        Param(
                            paramName = "count",
                            type = ParamType.INT,
                            required = false,
                            default = "10",
                        ),
                    ),
            )
        val props = assertNotNull(agentTools().toolSchemaFor(agent).properties)

        for (name in listOf("token", "pin", "ratio")) {
            val schema = props[name]!!.jsonObject
            assertFalse(schema.containsKey("default"), "secret $name default must not appear in the tool schema")
            assertFalse(schema.containsKey("enum"), "secret $name values must not appear as the tool schema's enum")
        }
        assertEquals(10L, props["count"]!!.jsonObject["default"]!!.jsonPrimitive.long)
    }

    @Test
    fun `tool schema still serves a non-secret integer input's values as enum`() {
        // The string arm's enum is covered by the typed-schema case above.
        val agent =
            AgentFixtures.simpleAgent(name = "enum_schema").copy(
                inputs =
                    listOf(
                        Param(
                            paramName = "level",
                            type = ParamType.INT,
                            required = false,
                            values = listOf("1", "2"),
                        ),
                    ),
            )
        val props = assertNotNull(agentTools().toolSchemaFor(agent).properties)

        assertEquals(
            listOf(1L, 2L),
            props["level"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.long },
        )
    }

    @Test
    fun `legacy param types keep the current schema mapping`() {
        val agent =
            AgentFixtures.simpleAgent(name = "legacy_schema").copy(
                inputs =
                    listOf(
                        Param(paramName = "n", type = ParamType.NUMBER),
                        Param(paramName = "s", type = ParamType.STRING, required = false),
                    ),
            )
        val props = assertNotNull(agentTools().toolSchemaFor(agent).properties)
        assertEquals("number", props["n"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("string", props["s"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `boolean default with non-lowercase casing maps to a schema default without throwing`() {
        val agent =
            AgentFixtures.simpleAgent(name = "bool_casing").copy(
                inputs =
                    listOf(
                        Param(paramName = "dryRun", type = ParamType.BOOL, required = false, default = "True"),
                    ),
            )
        val props = assertNotNull(agentTools().toolSchemaFor(agent).properties)
        val dryRun = props["dryRun"]!!.jsonObject
        assertEquals("boolean", dryRun["type"]!!.jsonPrimitive.content)
        assertEquals(true, dryRun["default"]!!.jsonPrimitive.boolean)
    }

    // ========== mcpAgents ==========

    @Test
    fun `mcpAgents exposes only opted-in agents and skips _wait collisions and bad names`() {
        val optedIn = AgentFixtures.simpleAgent(name = "good").copy(mcp = AgentMcpConfig(enabled = true))
        val optedOut = AgentFixtures.simpleAgent(name = "not_exposed")
        val collision =
            AgentFixtures.simpleAgent(name = "collides").copy(
                mcp = AgentMcpConfig(enabled = true),
                inputs = listOf(Param(paramName = "_wait")),
            )
        val badName =
            AgentFixtures.simpleAgent(name = "x".repeat(129)).copy(mcp = AgentMcpConfig(enabled = true))
        every { agentsService.agents } returns
            listOf(optedIn, optedOut, collision, badName).associateBy { it.name }

        val exposed = agentTools().mcpAgents()

        assertEquals(listOf("good"), exposed.map { it.name })
    }

    @Test
    fun `mcpAgents hides an ineligible agent for its own reason only`() {
        // Every ineligible agent sits next to a control that passes all the
        // filters, so hiding the wrong agent cannot pass for the right reason.
        val control = optedInAgent("control")
        val ineligible =
            listOf(
                optedInAgent("x".repeat(129)),
                optedInAgent("wait_collision").copy(inputs = listOf(Param(paramName = McpAgentTools.WAIT_ARG))),
                optedInAgent("required_header").copy(
                    inputs =
                        listOf(
                            Param(paramName = "X-Signature", envName = "SIGNATURE", src = ParamSource.HEADER, required = true),
                        ),
                ),
                AgentFixtures.simpleAgent(name = "mcp_disabled").copy(mcp = AgentMcpConfig(enabled = false)),
                AgentFixtures.simpleAgent(name = "mcp_absent"),
            )

        for (agent in ineligible) {
            every { agentsService.agents } returns mapOf(control.name to control, agent.name to agent)
            assertEquals(
                listOf("control"),
                agentTools().mcpAgents().map { it.name },
                "'${agent.name}' must be the only agent hidden",
            )
        }
    }

    @Test
    fun `agent with required header input is not exposed over MCP`() {
        val agent =
            AgentFixtures.simpleAgent(name = "req_header").copy(
                inputs =
                    listOf(
                        Param(paramName = "X-Signature", envName = "SIGNATURE", src = ParamSource.HEADER, required = true),
                    ),
                mcp = AgentMcpConfig(enabled = true),
            )
        every { agentsService.agents } returns mapOf(agent.name to agent)

        val exposed = agentTools().mcpAgents()

        assertTrue(exposed.isEmpty())
    }

    @Test
    fun `agent with optional header input is still exposed`() {
        val agent =
            AgentFixtures.simpleAgent(name = "opt_header").copy(
                inputs =
                    listOf(
                        Param(paramName = "X-Trace", envName = "TRACE", src = ParamSource.HEADER, required = false),
                    ),
                mcp = AgentMcpConfig(enabled = true),
            )
        every { agentsService.agents } returns mapOf(agent.name to agent)

        val exposed = agentTools().mcpAgents()

        assertEquals(1, exposed.size)
    }

    // ========== classifyToolArgs ==========

    @Test
    fun `classifyToolArgs routes query params to query, others to body, and drops _wait`() {
        val agent =
            AgentFixtures.simpleAgent(name = "classify").copy(
                inputs =
                    listOf(
                        Param(paramName = "q", src = ParamSource.QUERY),
                        Param(paramName = "b", src = ParamSource.BODY),
                    ),
            )

        val classified =
            agentTools().classifyToolArgs(
                agent,
                buildJsonObject {
                    put("q", "query-value")
                    put("b", "body-value")
                    put("extra", "extra-value")
                    put("_wait", 60)
                },
            )

        assertEquals("query-value", classified.queryParams["q"])
        assertNull(classified.queryParams["b"])
        assertNull(classified.queryParams["_wait"])
        val body = assertNotNull(classified.bodyJson)
        assertEquals(setOf("b", "extra"), body.keys)
        assertEquals("body-value", (body["b"] as JsonPrimitive).content)
        assertEquals("extra-value", (body["extra"] as JsonPrimitive).content)
    }

    @Test
    fun `classifyToolArgs returns null body when no body fields and no inputSchema`() {
        val agent =
            AgentFixtures.simpleAgent(name = "query_only").copy(
                inputs = listOf(Param(paramName = "q", src = ParamSource.QUERY)),
            )

        val classified =
            agentTools().classifyToolArgs(agent, buildJsonObject { put("q", "v") })

        assertNull(classified.bodyJson)
        assertEquals("v", classified.queryParams["q"])
    }

    @Test
    fun `classifyToolArgs returns empty body object when agent has inputSchema but no body fields`() {
        val inputSchema =
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("service") { put("type", "string") }
                }
            }
        val agent =
            AgentFixtures.simpleAgent(name = "schema_only").copy(
                inputs = listOf(Param(paramName = "q", src = ParamSource.QUERY)),
                inputSchema = inputSchema,
            )

        val classified =
            agentTools().classifyToolArgs(agent, buildJsonObject { put("q", "v") })

        val body = assertNotNull(classified.bodyJson)
        assertTrue(body.isEmpty())
    }

    // ========== callAgentTool ==========

    @Test
    fun `callAgentTool routes args to query vs body and returns runId immediately`() =
        runTest {
            val agent =
                AgentFixtures.simpleAgent(name = "router").copy(
                    inputs =
                        listOf(
                            Param(paramName = "q", envName = "Q_ENV", src = ParamSource.QUERY),
                            Param(paramName = "b", envName = "B_ENV", src = ParamSource.BODY),
                        ),
                )
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING

            val result =
                agentTools().callAgentTool(
                    agent,
                    request(
                        buildJsonObject {
                            put("q", "query-value")
                            put("b", "body-value")
                        },
                    ),
                    null,
                )

            assertNull(result.isError)
            assertEquals(mapOf("Q_ENV" to "query-value", "B_ENV" to "body-value"), resolvedInputs)
            val structured = assertNotNull(result.structuredContent)
            assertEquals(RUN_ID, (structured["runId"] as JsonPrimitive).content.toInt())
            assertEquals("WORKING", (structured["status"] as JsonPrimitive).content)
            coVerify {
                agentRunStarter.start(
                    match {
                        it.agent == agent &&
                            it.invocationChain.isEmpty() &&
                            it.source == "mcp"
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `callAgentTool stamps the MCP caller principal as the run owner`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "owned")
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING

            val result = agentTools().callAgentTool(agent, request(), "runner")

            assertNull(result.isError)
            coVerify {
                agentRunStarter.start(
                    match {
                        it.agent == agent &&
                            it.invocationChain.isEmpty() &&
                            it.source == "mcp" &&
                            it.owner == "runner"
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `callAgentTool returns isError when a required input is missing`() =
        runTest {
            val agent =
                AgentFixtures.simpleAgent(name = "strict").copy(
                    inputs = listOf(Param(paramName = "must", src = ParamSource.QUERY, required = true)),
                )

            val result = agentTools().callAgentTool(agent, request(), null)

            assertEquals(true, result.isError)
            assertTrue(firstText(result).contains("must"), "error text should name the missing param")
            assertTrue(
                firstText(result).contains(QueryParamValidationException::class.simpleName!!),
                "error text should carry the exception name",
            )
        }

    // ========== the _wait clamp ==========

    /** Mocks for a run that never finishes, so a waited call can only end on the clamp's timeout. */
    private fun runNeverFinishes(agent: Agent) {
        coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING
        coEvery { processManager.getProcessInfo(RUN_ID) } returns
            ProcessInfo(id = RUN_ID, status = ProcessStatus.WORKING, agentName = agent.name)
        coEvery { artifactService.listArtifacts(RUN_ID) } returns Result.failure(IllegalArgumentException("none"))
    }

    @Test
    fun `callAgentTool clamps _wait to maxWaitSec and reports the run still working`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "clamped")
            runNeverFinishes(agent)

            val result =
                agentTools(McpServerConfig(enabled = true, maxWaitSec = 1)).callAgentTool(
                    agent,
                    request(buildJsonObject { put("_wait", 9_999) }),
                    null,
                )

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals(RUN_ID, (structured["runId"] as JsonPrimitive).content.toInt())
            assertEquals("WORKING", (structured["status"] as JsonPrimitive).content)
            assertTrue(firstText(result).contains("still"), "text should say the run is still running")
            // Waited the 1 s cap, not the requested 9 999 s.
            assertEquals(1_000, currentTime)
        }

    @Test
    fun `callAgentTool treats a negative _wait as an immediate started result`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "negative")
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING

            val result =
                agentTools(McpServerConfig(enabled = true, maxWaitSec = 1)).callAgentTool(
                    agent,
                    request(buildJsonObject { put("_wait", -5) }),
                    null,
                )

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals(RUN_ID, (structured["runId"] as JsonPrimitive).content.toInt())
            assertEquals("WORKING", (structured["status"] as JsonPrimitive).content)
            assertTrue(firstText(result).contains("get_run_info"), "text should name the poll tool")
            assertEquals(0, currentTime)
        }

    @Test
    fun `callAgentTool treats a non-numeric or structural _wait as 0`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "unparseable")
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING

            val badWaits: List<JsonElement> =
                listOf(
                    JsonPrimitive("soon"),
                    buildJsonObject { put("seconds", 5) },
                )
            for (bad in badWaits) {
                val result =
                    agentTools(McpServerConfig(enabled = true, maxWaitSec = 1)).callAgentTool(
                        agent,
                        request(buildJsonObject { put("_wait", bad) }),
                        null,
                    )

                assertNull(result.isError, "_wait $bad must not error")
                val structured = assertNotNull(result.structuredContent)
                assertEquals(RUN_ID, (structured["runId"] as JsonPrimitive).content.toInt(), "_wait $bad must not wait")
            }
            assertEquals(0, currentTime)
        }

    @Test
    fun `callAgentTool never waits when maxWaitSec is 0`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "nowait")
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING

            val result =
                agentTools(McpServerConfig(enabled = true, maxWaitSec = 0)).callAgentTool(
                    agent,
                    request(buildJsonObject { put("_wait", 60) }),
                    null,
                )

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals(RUN_ID, (structured["runId"] as JsonPrimitive).content.toInt())
            assertEquals("WORKING", (structured["status"] as JsonPrimitive).content)
            assertEquals(0, currentTime)
        }

    companion object {
        private const val RUN_ID = 42
    }
}
