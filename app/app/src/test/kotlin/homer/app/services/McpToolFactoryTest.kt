package homer.app.services

import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.fixtures.TestFixtures.firstText
import homer.app.infra.AgentInputResolver
import homer.app.infra.LocalFileOperations
import homer.app.models.Action
import homer.app.models.AgentMcpConfig
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.ExecutionInfo
import homer.app.models.Grant
import homer.app.models.McpServerConfig
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.Server
import homer.app.models.TokenConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `/mcp` server assembly: the four run tools and the per-principal tool set. See ADR-0018, ADR-0037. */
class McpToolFactoryTest {
    private lateinit var agentsService: AgentsService
    private lateinit var agentRunStarter: AgentRunStarter
    private lateinit var processManager: ProcessManager
    private lateinit var artifactService: ArtifactService
    private lateinit var broadcaster: ProcessEventBroadcaster

    @BeforeEach
    fun setup() {
        agentsService = mockk(relaxed = true)
        every { agentsService.agents } returns emptyMap()
        agentRunStarter = mockk()
        coEvery { agentRunStarter.start(any(), any(), any(), any()) } returns RUN_ID
        processManager = mockk(relaxed = true)
        artifactService = mockk()
        broadcaster = ProcessEventBroadcaster()
    }

    @AfterEach
    fun teardown() {
        unmockkAll()
    }

    private fun factory(
        config: McpServerConfig = McpServerConfig(enabled = true),
        authorizer: Authorizer = Authorizer(emptyMap(), emptyMap(), enabled = false),
    ) = McpToolFactory(
        authorizer = authorizer,
        agentTools =
            McpAgentTools(
                agentsService = agentsService,
                agentInputResolver = AgentInputResolver(),
                agentRunStarter = agentRunStarter,
                runOutcome = McpRunOutcome(processManager, artifactService, broadcaster),
                mcpConfig = config,
                logger = TestFixtures.mockLogger(),
            ),
        runTools = McpRunTools(processManager, artifactService, authorizer, config),
    )

    private fun request(arguments: JsonObject? = null) = CallToolRequest(CallToolRequestParams(name = "test", arguments = arguments))

    private fun optedInAgent(name: String) = AgentFixtures.simpleAgent(name = name).copy(mcp = AgentMcpConfig(enabled = true))

    // ========== management tools ==========

    @Test
    fun `get_run_info returns isError for unknown runId`() =
        runTest {
            coEvery { processManager.getProcessInfo(999) } returns null

            val result = factory().runTools.getRunInfo(request(buildJsonObject { put("runId", 999) }), null)

            assertEquals(true, result.isError)
            assertTrue(firstText(result).contains("999"))
        }

    @Test
    fun `get_run_info returns isError when runId is missing`() =
        runTest {
            val result = factory().runTools.getRunInfo(request(), null)

            assertEquals(true, result.isError)
            assertTrue(firstText(result).contains("runId"))
        }

    @Test
    fun `get_run_info returns status and cost`() =
        runTest {
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.FINISHED,
                    agentName = "an_agent",
                    costUsd = 0.5,
                    executions =
                        listOf(
                            ExecutionInfo(
                                label = "cmd",
                                start = 0,
                                end = 1,
                                resultCode = 0,
                                stdOut = null,
                                stdErr = null,
                                errMsg = null,
                            ),
                        ),
                )

            val result = factory().runTools.getRunInfo(request(buildJsonObject { put("runId", RUN_ID) }), null)

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals("FINISHED", (structured["status"] as JsonPrimitive).content)
            assertEquals(1, (structured["commands"] as JsonArray).size)
        }

    @Test
    fun `cancel_run kills a known run`() =
        runTest {
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.WORKING,
                    agentName = "an_agent",
                )
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.KILLED

            val result = factory().runTools.cancelRun(request(buildJsonObject { put("runId", RUN_ID) }), null)

            assertNull(result.isError)
            coVerify { processManager.killProcess(RUN_ID, any()) }
            assertEquals(
                "KILLED",
                ((result.structuredContent!!["status"]) as JsonPrimitive).content,
            )
        }

    // ========== management tools: visibility gate ==========

    /** "bob" holds READ on "other" only — no grant on "deploy", and isn't the run's owner. */
    private fun deniedReadAuthorizer(): Authorizer =
        Authorizer(
            mapOf("bob" to Authorizer.PrincipalGrants(admin = false, grants = listOf(Grant(listOf("other"), listOf(Action.READ))))),
            emptyMap(),
            enabled = true,
        )

    /** "bob" holds READ (but not CONTROL) on "deploy" — visible, but not controllable. */
    private fun readOnlyAuthorizer(): Authorizer =
        Authorizer(
            mapOf("bob" to Authorizer.PrincipalGrants(admin = false, grants = listOf(Grant(listOf("deploy"), listOf(Action.READ))))),
            emptyMap(),
            enabled = true,
        )

    @Test
    fun `get_run_info returns not-found for a run the principal cannot see`() =
        runTest {
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.WORKING,
                    agentName = "deploy",
                    owner = "alice",
                )

            val result =
                factory(
                    authorizer = deniedReadAuthorizer(),
                ).runTools.getRunInfo(request(buildJsonObject { put("runId", RUN_ID) }), "bob")

            assertEquals(true, result.isError)
            assertTrue(firstText(result).contains("not found"))
        }

    @Test
    fun `get_run_info succeeds for the run owner`() =
        runTest {
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.WORKING,
                    agentName = "deploy",
                    owner = "alice",
                )

            val result =
                factory(
                    authorizer = deniedReadAuthorizer(),
                ).runTools.getRunInfo(request(buildJsonObject { put("runId", RUN_ID) }), "alice")

            assertNull(result.isError)
        }

    @Test
    fun `list_artifacts returns not-found for a run the principal cannot see`() =
        runTest {
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.WORKING,
                    agentName = "deploy",
                    owner = "alice",
                )

            val result =
                factory(
                    authorizer = deniedReadAuthorizer(),
                ).runTools.listArtifacts(request(buildJsonObject { put("runId", RUN_ID) }), "bob")

            assertEquals(true, result.isError)
            assertTrue(firstText(result).contains("not found"))
            coVerify(exactly = 0) { artifactService.listArtifacts(any()) }
        }

    @Test
    fun `get_artifact returns not-found for a run the principal cannot see`() =
        runTest {
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.WORKING,
                    agentName = "deploy",
                    owner = "alice",
                )

            val result =
                factory(authorizer = deniedReadAuthorizer()).runTools.getArtifact(
                    request(
                        buildJsonObject {
                            put("runId", RUN_ID)
                            put("path", "out.txt")
                        },
                    ),
                    "bob",
                )

            assertEquals(true, result.isError)
            assertTrue(firstText(result).contains("not found"))
        }

    @Test
    fun `cancel_run is denied without control on the run`() =
        runTest {
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.WORKING,
                    agentName = "deploy",
                    owner = "alice",
                )

            val result =
                factory(
                    authorizer = readOnlyAuthorizer(),
                ).runTools.cancelRun(request(buildJsonObject { put("runId", RUN_ID) }), "bob")

            assertEquals(true, result.isError)
            assertTrue(firstText(result).contains("not found"))
            coVerify(exactly = 0) { processManager.killProcess(any(), any()) }
        }

    // ========== get_artifact ==========

    private fun artifactSetup(content: ByteArray): Path {
        val dir = Files.createTempDirectory("mcp-artifact-test")
        Files.write(dir.resolve("out.txt"), content)
        coEvery { processManager.getProcessInfo(RUN_ID) } returns
            ProcessInfo(
                id = RUN_ID,
                status = ProcessStatus.FINISHED,
                agentName = "an_agent",
                artifactsDir = dir,
            )
        artifactService =
            ArtifactService(
                processManager = processManager,
                fileOperations = LocalFileOperations(),
                logger = TestFixtures.mockLogger(),
            )
        return dir
    }

    @Test
    fun `get_artifact inlines small text artifacts completely`() =
        runTest {
            val dir = artifactSetup("hello artifact".toByteArray())
            try {
                val result =
                    factory().runTools.getArtifact(
                        request(
                            buildJsonObject {
                                put("runId", RUN_ID)
                                put("path", "out.txt")
                            },
                        ),
                        null,
                    )

                assertNull(result.isError)
                assertTrue(firstText(result).contains("hello artifact"))
                val structured = assertNotNull(result.structuredContent)
                assertFalse((structured["truncated"] as JsonPrimitive).content.toBoolean())
                // Clients that prefer structuredContent over the text block
                // must see the artifact body too, not just metadata.
                assertEquals("hello artifact", (structured["content"] as JsonPrimitive).content)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `get_artifact truncates artifacts above the inline cap`() =
        runTest {
            val dir = artifactSetup("A".repeat(100).toByteArray())
            try {
                val result =
                    factory(McpServerConfig(enabled = true, maxInlineArtifactBytes = 16)).runTools.getArtifact(
                        request(
                            buildJsonObject {
                                put("runId", RUN_ID)
                                put("path", "out.txt")
                            },
                        ),
                        null,
                    )

                assertNull(result.isError)
                val structured = assertNotNull(result.structuredContent)
                assertTrue((structured["truncated"] as JsonPrimitive).content.toBoolean())
                assertEquals(100, (structured["totalSize"] as JsonPrimitive).content.toInt())
                assertTrue(firstText(result).endsWith("A".repeat(16)))
                assertEquals("A".repeat(16), (structured["content"] as JsonPrimitive).content)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `get_artifact rejects binary artifacts`() =
        runTest {
            val dir = artifactSetup(byteArrayOf(0x68, 0x69, 0x00, 0x21))
            try {
                val result =
                    factory().runTools.getArtifact(
                        request(
                            buildJsonObject {
                                put("runId", RUN_ID)
                                put("path", "out.txt")
                            },
                        ),
                        null,
                    )

                assertEquals(true, result.isError)
                assertTrue(firstText(result).contains("binary"))
                assertTrue(firstText(result).contains("/api/v1/artifacts"))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `get_artifact rejects path traversal`() =
        runTest {
            val dir = artifactSetup("safe".toByteArray())
            try {
                val result =
                    factory().runTools.getArtifact(
                        request(
                            buildJsonObject {
                                put("runId", RUN_ID)
                                put("path", "../escape.txt")
                            },
                        ),
                        null,
                    )

                assertEquals(true, result.isError)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

    // ========== buildServer ==========

    private val managementToolNames = setOf("get_run_info", "list_artifacts", "get_artifact", "cancel_run")

    @Test
    fun `buildServer registers agent tools and management tools`() {
        val optedIn =
            AgentFixtures
                .simpleAgent(name = "exposed", description = "An exposed agent")
                .copy(mcp = AgentMcpConfig(enabled = true))
        every { agentsService.agents } returns mapOf("exposed" to optedIn)

        // addTools throws if the tools capability is missing; reaching here
        // with both tool sets registered is the assertion.
        factory().buildServer(null)
    }

    @Test
    fun `buildServer filters agent tools to those the principal holds a RUN grant for`() {
        val allowed = AgentFixtures.simpleAgent(name = "allowed").copy(mcp = AgentMcpConfig(enabled = true))
        val denied = AgentFixtures.simpleAgent(name = "denied").copy(mcp = AgentMcpConfig(enabled = true))
        every { agentsService.agents } returns mapOf("allowed" to allowed, "denied" to denied)
        val authorizer =
            Authorizer.from(
                AppConfig(
                    server =
                        Server(
                            apiAuth =
                                AuthConfig.Bearer(
                                    tokens =
                                        mapOf(
                                            "runner" to
                                                TokenConfig(
                                                    token = "t",
                                                    grants = listOf(Grant(listOf("allowed"), listOf(Action.RUN))),
                                                ),
                                        ),
                                ),
                        ),
                    agentsSearchPath = "unused",
                    workspaceRootPath = "unused",
                    databasePath = "unused",
                ),
            )

        val server = factory(authorizer = authorizer).buildServer("runner")

        assertEquals(setOf("allowed") + managementToolNames, server.tools.keys)
    }

    @Test
    fun `agent tools describe the agent by its description, falling back to its name`() {
        val described =
            AgentFixtures
                .simpleAgent(
                    name = "described",
                    description = "Runs the deploy",
                ).copy(mcp = AgentMcpConfig(enabled = true))
        val bare = optedInAgent("bare")
        every { agentsService.agents } returns mapOf(described.name to described, bare.name to bare)

        val tools = factory().buildServer(null).tools

        assertEquals("Runs the deploy", tools.getValue("described").tool.description)
        assertEquals("Homer agent 'bare'", tools.getValue("bare").tool.description)
    }

    @Test
    fun `buildServer keeps all opted-in agent tools when the authorizer is disabled`() {
        val allowed = AgentFixtures.simpleAgent(name = "allowed").copy(mcp = AgentMcpConfig(enabled = true))
        val denied = AgentFixtures.simpleAgent(name = "denied").copy(mcp = AgentMcpConfig(enabled = true))
        every { agentsService.agents } returns mapOf("allowed" to allowed, "denied" to denied)

        val server = factory().buildServer(null)

        assertEquals(setOf("allowed", "denied") + managementToolNames, server.tools.keys)
    }

    companion object {
        private const val RUN_ID = 42
    }
}
