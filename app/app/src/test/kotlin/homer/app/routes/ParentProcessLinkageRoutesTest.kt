package homer.app.routes

import homer.app.EnvConstants
import homer.app.HomerHeaders
import homer.app.apiJson
import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.authorizerFor
import homer.app.fixtures.installGrantsApp
import homer.app.fixtures.mountApiV1Routes
import homer.app.models.Action
import homer.app.models.ErrorResponse
import homer.app.models.Grant
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.RunStartRequest
import homer.app.models.TokenConfig
import homer.app.services.AgentRunStarter
import homer.app.services.AgentsService
import homer.app.services.Authorizer
import homer.app.services.ProcessManager
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Parent/child run linkage at the HTTP boundary (ADR-0058): the `X-Homer-Parent-Process-Id` header, the
 * `parentProcessId` / `rootProcessId` / roots-only filters on `GET /status/all`, and both fields on status
 * responses. An unknown parent and one the caller cannot see are indistinguishable (ADR-0047 rule 3).
 */
class ParentProcessLinkageRoutesTest {
    private lateinit var processManager: ProcessManager
    private lateinit var agentRunStarter: AgentRunStarter
    private lateinit var agentsService: AgentsService

    private val agent = AgentFixtures.simpleAgent(name = "echo")

    /** A flow root: no parent, and so no root of its own. */
    private val root =
        ProcessInfo(
            id = 7,
            status = ProcessStatus.FINISHED,
            agentName = "root",
            owner = "alice",
        )

    /** A segment of root 7's flow: parented to 3, whose flow root is still 7. */
    private val segment = root.copy(id = 9, parentProcessId = 3, rootProcessId = 7)

    @BeforeEach
    fun setup() {
        processManager = mockk(relaxed = true)
        coEvery { processManager.getProcessInfo(7) } returns root
        coEvery { processManager.getProcessInfo(9) } returns segment
        coEvery { processManager.getProcessInfo(404) } returns null
        coEvery {
            processManager.getAllProcesses(any())
        } returns
            ProcessManager.ProcessListResult(processes = emptyList(), total = 0)
        agentRunStarter = mockk()
        coEvery { agentRunStarter.start(any(), any(), any(), any()) } returns 42
        agentsService = mockk(relaxed = true)
        every { agentsService.agents } returns mapOf("echo" to agent)
    }

    @AfterEach
    fun teardown() {
        unmockkAll()
    }

    private fun ApplicationTestBuilder.mount(authorizer: Authorizer? = null) {
        val pm = processManager
        val starter = agentRunStarter
        val agents = agentsService
        mountApiV1Routes {
            every { processManager } returns pm
            every { agentRunStarter } returns starter
            every { agentsService } returns agents
            if (authorizer != null) every { this@mountApiV1Routes.authorizer } returns authorizer
        }
    }

    private fun expectedBody(msg: String): String = apiJson.encodeToString(ErrorResponse(msg = msg))

    // --- POST /api/v1/agent/{name} + X-Homer-Parent-Process-Id ---

    @Test
    fun `run request without the header starts an unlinked run`() =
        testApplication {
            mount()

            val response = client.post("/api/v1/agent/echo")

            assertEquals(HttpStatusCode.OK, response.status)
            coVerify {
                agentRunStarter.start(
                    match {
                        it.source == "http" &&
                            it.parentProcessId == null
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `run request with a visible parent links the run to it`() =
        testApplication {
            mount()

            val response = client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, " 7 ") }

            assertEquals(HttpStatusCode.OK, response.status)
            coVerify {
                agentRunStarter.start(
                    match {
                        it.source == "http" &&
                            it.parentProcessId == 7
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `run request with an unknown parent is refused with 422 and starts nothing`() =
        testApplication {
            mount()

            val response = client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, "404") }

            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            assertEquals(expectedBody("Parent process 404 not found"), response.bodyAsText())
            coVerify(exactly = 0) { agentRunStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `run request with a parent the caller cannot see gets the same 422 as an unknown one`() =
        testApplication {
            val authorizer =
                mockk<Authorizer> {
                    every { hasAction(any(), Action.RUN, "echo") } returns true
                    every { anyGrant(any(), "echo") } returns true
                    every { canSee(any(), any(), any()) } returns false
                }
            mount(authorizer)

            val response = client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, "7") }

            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            assertEquals(expectedBody("Parent process 7 not found"), response.bodyAsText())
            coVerify(exactly = 0) { agentRunStarter.start(any(), any(), any(), any()) }
        }

    /** The status, `Content-Type` and body [tokens]'s caller gets for parent [parentId]; [arrange] may restub the store. */
    private fun parentResponse(
        tokens: Map<String, TokenConfig>,
        parentId: String,
        arrange: () -> Unit = {},
    ): Triple<HttpStatusCode, String?, String> {
        lateinit var answer: Triple<HttpStatusCode, String?, String>
        testApplication {
            arrange()
            val pm = processManager
            val starter = agentRunStarter
            val agents = agentsService
            val deps =
                mockk<ApiDeps>(relaxed = true) {
                    every { authorizer } returns authorizerFor(tokens)
                    every { processManager } returns pm
                    every { agentsService } returns agents
                    every { agentRunStarter } returns starter
                }
            application { installGrantsApp(tokens, deps) }

            val response =
                client.post("/api/v1/agent/echo") {
                    header(HttpHeaders.Authorization, "Bearer carol-token")
                    header(HomerHeaders.PARENT_PROCESS_ID, parentId)
                }
            answer = Triple(response.status, response.headers[HttpHeaders.ContentType], response.bodyAsText())
        }
        return answer
    }

    @Test
    fun `a parent that exists but is hidden answers the same 422 as a missing one`() {
        // Carol may run "echo" but holds no grant on the parent's agent, so the parent row exists but is invisible.
        val tokens = mapOf("carol" to TokenConfig(token = "carol-token", grants = listOf(Grant(listOf("echo"), listOf(Action.RUN)))))

        val hidden = parentResponse(tokens, parentId = "7")
        // The same id, now absent from the store: the two responses must be byte-identical (ADR-0047 rule 3).
        val missing = parentResponse(tokens, parentId = "7") { coEvery { processManager.getProcessInfo(7) } returns null }

        assertEquals(HttpStatusCode.UnprocessableEntity, hidden.first)
        assertEquals(hidden, missing)
    }

    @Test
    fun `run request with an empty or blank parent header starts an unlinked run`() =
        testApplication {
            mount()

            // An absent link and an empty one are the same request: a blank header must not reach the
            // positive-integer check and answer 400.
            for (value in listOf("", "   ")) {
                val response = client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, value) }

                assertEquals(HttpStatusCode.OK, response.status, "value '$value'")
                coVerify(exactly = 0) { processManager.getProcessInfo(any()) }
            }
            coVerify(exactly = 2) {
                agentRunStarter.start(
                    match {
                        it.source == "http" &&
                            it.parentProcessId == null &&
                            it.rootProcessId == null
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `run request with a malformed parent header is a 400`() =
        testApplication {
            mount()

            for (value in listOf("abc", "0", "-3", "1.5")) {
                val response = client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, value) }
                assertEquals(HttpStatusCode.BadRequest, response.status, "value '$value'")
                assertEquals(
                    expectedBody("Invalid ${HomerHeaders.PARENT_PROCESS_ID} header. Must be a positive integer"),
                    response.bodyAsText(),
                )
            }
            coVerify(exactly = 0) { agentRunStarter.start(any(), any(), any(), any()) }
        }

    // --- GET /api/v1/status/all?parentProcessId= ---

    @Test
    fun `status all forwards a valid parentProcessId filter`() =
        testApplication {
            mount()

            val response = client.get("/api/v1/status/all?parentProcessId=7")

            assertEquals(HttpStatusCode.OK, response.status)
            coVerify {
                processManager.getAllProcesses(match { it.parentProcessId == 7 })
            }
        }

    @Test
    fun `status all rejects a non-positive or non-numeric parentProcessId with 400`() =
        testApplication {
            mount()

            for (value in listOf("abc", "0", "-1")) {
                val response = client.get("/api/v1/status/all?parentProcessId=$value")
                assertEquals(HttpStatusCode.BadRequest, response.status, "value '$value'")
                assertEquals(
                    expectedBody("Invalid parentProcessId parameter. Must be a positive integer"),
                    response.bodyAsText(),
                )
            }
            coVerify(exactly = 0) {
                processManager.getAllProcesses(any())
            }
        }

    // --- GET /api/v1/status/{id} ---

    @Test
    fun `status response carries the parent id, null at the root`() =
        testApplication {
            coEvery { processManager.getProcessInfo(8) } returns root.copy(id = 8, agentName = "echo", parentProcessId = 7)
            mount()

            val child = Json.parseToJsonElement(client.get("/api/v1/status/8").bodyAsText()).jsonObject
            assertEquals("7", child["parentProcessId"]?.jsonPrimitive?.content)

            val root = Json.parseToJsonElement(client.get("/api/v1/status/7").bodyAsText()).jsonObject
            assertEquals("null", root["parentProcessId"].toString())
        }

    // --- root propagation (ADR-0058) ---

    @Test
    fun `run request with a visible parent inherits that parent's root`() =
        testApplication {
            mount()

            val response = client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, "9") }

            assertEquals(HttpStatusCode.OK, response.status)
            coVerify {
                agentRunStarter.start(
                    match {
                        it.source == "http" &&
                            it.parentProcessId == 9 &&
                            it.rootProcessId == 7
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `run request with a parent that is itself a segment reuses the flow root`() =
        testApplication {
            // The root comes from the parent's `rootProcessId`, not its id, which keeps a chain of external hops in one
            // flow.
            coEvery { processManager.getProcessInfo(404) } returns
                root.copy(id = 404, parentProcessId = 9, rootProcessId = 7)
            mount()

            assertEquals(HttpStatusCode.OK, client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, "404") }.status)

            coVerify { agentRunStarter.start(match { it.rootProcessId == 7 }, any(), any(), any()) }
        }

    @Test
    fun `run request with a parent that is itself the root links to it as the root`() =
        testApplication {
            mount()

            assertEquals(HttpStatusCode.OK, client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, "7") }.status)

            // A parent with no root of its own IS the root, so the child's root is the parent.
            coVerify { agentRunStarter.start(match { it.rootProcessId == 7 }, any(), any(), any()) }
        }

    @Test
    fun `run request whose parent's flow root the caller cannot see is stamped rootless`() =
        testApplication {
            // CWE-200: the foreign flow root must not be published through the new run (env, span); the child is
            // stored rootless instead of mis-rooted.
            val authorizer =
                mockk<Authorizer> {
                    every { hasAction(any(), Action.RUN, "echo") } returns true
                    every { anyGrant(any(), "echo") } returns true
                    // The parent row runs "echo" (visible to the caller); its flow root runs "root" (not visible), else
                    // the header would be refused outright.
                    every { canSee(any(), "carol", "echo") } returns true
                    every { canSee(any(), "alice", "root") } returns false
                }
            // The parent is carol's echo run, itself a segment of alice's flow rooted at 7.
            coEvery { processManager.getProcessInfo(9) } returns
                root.copy(id = 9, agentName = "echo", owner = "carol", parentProcessId = 3, rootProcessId = 7)
            mount(authorizer)

            assertEquals(HttpStatusCode.OK, client.post("/api/v1/agent/echo") { header(HomerHeaders.PARENT_PROCESS_ID, "9") }.status)

            coVerify {
                agentRunStarter.start(match { it.rootProcessId == null }, any(), any(), any())
            }
        }

    // --- GET /api/v1/status/all?rootProcessId= / ?roots= ---

    @Test
    fun `status all forwards a valid rootProcessId filter`() =
        testApplication {
            mount()

            val response = client.get("/api/v1/status/all?rootProcessId=7")

            assertEquals(HttpStatusCode.OK, response.status)
            coVerify {
                processManager.getAllProcesses(match { it.rootProcessId == 7 && it.rootsOnly == false })
            }
        }

    @Test
    fun `status all rejects a non-positive or non-numeric rootProcessId with 400`() =
        testApplication {
            mount()

            for (value in listOf("abc", "0", "-1")) {
                val response = client.get("/api/v1/status/all?rootProcessId=$value")
                assertEquals(HttpStatusCode.BadRequest, response.status, "value '$value'")
                assertEquals(
                    expectedBody("Invalid rootProcessId parameter. Must be a positive integer"),
                    response.bodyAsText(),
                )
            }
            coVerify(exactly = 0) {
                processManager.getAllProcesses(any())
            }
        }

    @Test
    fun `status all forwards the roots-only filter`() =
        testApplication {
            mount()

            val response = client.get("/api/v1/status/all?roots=true")

            assertEquals(HttpStatusCode.OK, response.status)
            coVerify {
                processManager.getAllProcesses(match { it.rootProcessId == null && it.rootsOnly == true })
            }
        }

    @Test
    fun `status response carries the root id, null at the root`() =
        testApplication {
            coEvery { processManager.getProcessInfo(8) } returns
                root.copy(id = 8, agentName = "echo", parentProcessId = 3, rootProcessId = 7)
            mount()

            val descendant = Json.parseToJsonElement(client.get("/api/v1/status/8").bodyAsText()).jsonObject
            assertEquals("7", descendant["rootProcessId"]?.jsonPrimitive?.content)

            val rootBody = Json.parseToJsonElement(client.get("/api/v1/status/7").bodyAsText()).jsonObject
            assertEquals("null", rootBody["rootProcessId"].toString())
        }
}
