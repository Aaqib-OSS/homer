package homer.app.services

import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.fixtures.TestFixtures.firstText
import homer.app.infra.AgentInputResolver
import homer.app.models.ArtifactEntry
import homer.app.models.ArtifactListingResponse
import homer.app.models.McpServerConfig
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.RunStartRequest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an MCP-started run reports back: the `_wait`-less result, and the waited one. See ADR-0018. */
class McpRunOutcomeTest {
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

    private fun outcome() = McpRunOutcome(processManager, artifactService, broadcaster)

    /** The tool the `_wait` cases drive, so the wait is exercised through the path a client calls. */
    private fun agentTools() =
        McpAgentTools(
            agentsService = agentsService,
            agentInputResolver = AgentInputResolver(),
            agentRunStarter = agentRunStarter,
            runOutcome = outcome(),
            mcpConfig = McpServerConfig(enabled = true),
            logger = TestFixtures.mockLogger(),
        )

    private fun request(arguments: JsonObject? = null) = CallToolRequest(CallToolRequestParams(name = "test", arguments = arguments))

    @Test
    fun `startedResult reports the run id and its current status with a poll hint`() =
        runTest {
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING

            val result = outcome().startedResult(AgentFixtures.simpleAgent(name = "started"), RUN_ID)

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals(RUN_ID, (structured["runId"] as JsonPrimitive).content.toInt())
            assertEquals("WORKING", (structured["status"] as JsonPrimitive).content)
            assertTrue(firstText(result).contains("get_run_info"), "text should name the poll tool")
            assertTrue(firstText(result).contains("_wait"), "text should name the wait argument")
        }

    @Test
    fun `finishedResult reports the terminal status, cost and artifacts`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "reported")
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.FINISHED
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(id = RUN_ID, status = ProcessStatus.FINISHED, agentName = agent.name, costUsd = 1.25)
            coEvery { artifactService.listArtifacts(RUN_ID) } returns
                Result.success(
                    ArtifactListingResponse(
                        processId = RUN_ID,
                        artifactsDir = "/tmp/a",
                        files = listOf(ArtifactEntry(path = "out.txt", size = 7, modified = 0)),
                    ),
                )

            val result = outcome().finishedResult(agent, RUN_ID, 60)

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals("FINISHED", (structured["status"] as JsonPrimitive).content)
            assertEquals(1.25, (structured["costUsd"] as JsonPrimitive).content.toDouble())
            val artifacts = structured["artifacts"] as JsonArray
            assertEquals(1, artifacts.size)
            assertEquals("out.txt", ((artifacts[0] as JsonObject)["path"] as JsonPrimitive).content)
            assertTrue(firstText(result).contains("1 artifact"), "text should count the artifacts")
        }

    @Test
    fun `callAgentTool with _wait returns final status after terminal event`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "waiter")
            var status = ProcessStatus.WORKING
            coEvery { processManager.getProcessStatus(RUN_ID) } answers { status }
            coEvery { processManager.getProcessInfo(RUN_ID) } answers {
                ProcessInfo(
                    id = RUN_ID,
                    status = status,
                    agentName = agent.name,
                    costUsd = 1.25,
                )
            }
            coEvery { artifactService.listArtifacts(RUN_ID) } returns
                Result.success(
                    ArtifactListingResponse(
                        processId = RUN_ID,
                        artifactsDir = "/tmp/a",
                        files = listOf(ArtifactEntry(path = "out.txt", size = 7, modified = 0)),
                    ),
                )

            val deferred =
                async {
                    agentTools().callAgentTool(
                        agent,
                        request(buildJsonObject { put("_wait", 60) }),
                        null,
                    )
                }
            testScheduler.runCurrent()
            status = ProcessStatus.FINISHED
            broadcaster.emit(
                ProcessEvent.StatusChanged(RUN_ID, ProcessStatus.FINISHED, agent.name),
            )
            val result = deferred.await()

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals("FINISHED", (structured["status"] as JsonPrimitive).content)
            assertEquals(1.25, (structured["costUsd"] as JsonPrimitive).content.toDouble())
            assertEquals(1, (structured["artifacts"] as JsonArray).size)
        }

    @Test
    fun `callAgentTool with _wait falls back to polling when the event is missed`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "poller")
            var status = ProcessStatus.WORKING
            coEvery { processManager.getProcessStatus(RUN_ID) } answers { status }
            coEvery { processManager.getProcessInfo(RUN_ID) } answers {
                ProcessInfo(id = RUN_ID, status = status, agentName = agent.name)
            }
            coEvery { artifactService.listArtifacts(RUN_ID) } returns Result.failure(IllegalArgumentException("none"))

            val deferred =
                async {
                    agentTools().callAgentTool(
                        agent,
                        request(buildJsonObject { put("_wait", 60) }),
                        null,
                    )
                }
            testScheduler.runCurrent()
            // No broadcaster event — only the 2 s poll fallback can observe this.
            status = ProcessStatus.FINISHED
            val result = deferred.await()

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals("FINISHED", (structured["status"] as JsonPrimitive).content)
        }

    @Test
    fun `callAgentTool with _wait times out and reports the run still working`() =
        runTest {
            val agent = AgentFixtures.simpleAgent(name = "slow")
            coEvery { processManager.getProcessStatus(RUN_ID) } returns ProcessStatus.WORKING
            coEvery { processManager.getProcessInfo(RUN_ID) } returns
                ProcessInfo(
                    id = RUN_ID,
                    status = ProcessStatus.WORKING,
                    agentName = agent.name,
                )
            coEvery { artifactService.listArtifacts(RUN_ID) } returns Result.failure(IllegalArgumentException("none"))

            val result =
                agentTools().callAgentTool(
                    agent,
                    request(buildJsonObject { put("_wait", 5) }),
                    null,
                )

            assertNull(result.isError)
            val structured = assertNotNull(result.structuredContent)
            assertEquals("WORKING", (structured["status"] as JsonPrimitive).content)
            assertTrue(firstText(result).contains("still"), "text should say the run is still running")
        }

    companion object {
        private const val RUN_ID = 42
    }
}
