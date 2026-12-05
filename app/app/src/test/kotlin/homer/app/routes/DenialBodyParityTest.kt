package homer.app.routes

import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.authorizerFor
import homer.app.fixtures.installGrantsApp
import homer.app.models.Action
import homer.app.models.AppConfig
import homer.app.models.Grant
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.TokenConfig
import homer.app.services.AgentsService
import homer.app.services.ArtifactService
import homer.app.services.Authorizer
import homer.app.services.ProcessManager
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * ADR-0039 and ADR-0047 rule 3 on every converted route family: a run the caller may not see answers the
 * same status, headers and body bytes as an id that does not exist, so a denial is not an existence oracle.
 */
class DenialBodyParityTest {
    private val run = ProcessInfo(id = 42, status = ProcessStatus.FAILED, agentName = "deploy", owner = "alice")
    private val absentId = 999

    // Authenticated but granted on another agent only: a stranger to "deploy".
    private val foreignToken =
        TokenConfig(token = "foreign-token", grants = listOf(Grant(listOf("other"), listOf(Action.READ, Action.CONTROL, Action.RUN))))

    // READ on "deploy": sees the run but may not control it.
    private val readToken = TokenConfig(token = "read-token", grants = listOf(Grant(listOf("deploy"), listOf(Action.READ))))

    // Owns the run without a RUN grant: sees it but may not retry it.
    private val ownerToken = TokenConfig(token = "owner-token")

    /** One request to probe: the method, and the path its process id goes into. */
    private class Probe(
        val method: HttpMethod,
        val path: (Int) -> String,
    )

    private fun deps(authorizer: Authorizer): ApiDeps {
        val agents = mockk<AgentsService>(relaxed = true)
        every { agents.agents } returns
            mapOf("deploy" to AgentFixtures.simpleAgent(name = "deploy"), "other" to AgentFixtures.simpleAgent(name = "other"))
        val processManager = mockk<ProcessManager>(relaxed = true)
        coEvery { processManager.getProcessInfo(run.id) } returns run
        coEvery { processManager.getProcessInfo(absentId) } returns null
        val artifactService = mockk<ArtifactService>(relaxed = true)
        every { artifactService.validateRelativePath(any()) } returns Result.success("cmd_0.out")
        return mockk(relaxed = true) {
            every { config } returns AppConfig(agentsSearchPath = "unused", workspaceRootPath = "unused", databasePath = "unused")
            every { this@mockk.authorizer } returns authorizer
            every { this@mockk.agentsService } returns agents
            every { this@mockk.processManager } returns processManager
            every { this@mockk.artifactService } returns artifactService
        }
    }

    /**
     * Every [probes] entry answers the hidden run and the absent id the same status, headers and body bytes; [bare]
     * further asserts both answers are a bodyless 404, no Content-Type, as the stream contract requires (ADR-0039).
     */
    private fun assertSameDenial(
        tokens: Map<String, TokenConfig>,
        bearer: String,
        probes: List<Probe>,
        bare: Boolean = false,
    ) = testApplication {
        application { installGrantsApp(tokens, deps(authorizerFor(tokens))) }
        probes.forEach { probe ->
            val hidden = client.probe(probe, run.id, bearer)
            val absent = client.probe(probe, absentId, bearer)
            val where = "${probe.method.value} ${probe.path(run.id)}"
            assertEquals(HttpStatusCode.NotFound, hidden.status, where)
            assertEquals(hidden.status, absent.status, where)
            assertEquals(hidden.headers[HttpHeaders.ContentType], absent.headers[HttpHeaders.ContentType], where)
            assertEquals(hidden.bodyAsText(), absent.bodyAsText(), where)
            if (bare) {
                assertEquals("", hidden.bodyAsText(), where)
                assertEquals("", absent.bodyAsText(), where)
                assertNull(hidden.headers[HttpHeaders.ContentType], where)
                assertNull(absent.headers[HttpHeaders.ContentType], where)
            }
        }
    }

    private suspend fun HttpClient.probe(
        probe: Probe,
        id: Int,
        bearer: String,
    ): HttpResponse =
        request(probe.path(id)) {
            method = probe.method
            header(HttpHeaders.Authorization, "Bearer $bearer")
        }

    @Test
    fun `a foreign caller gets the same 404 on every process route family`() =
        assertSameDenial(
            mapOf("mallory" to foreignToken),
            "foreign-token",
            listOf(
                Probe(HttpMethod.Get) { "/api/v1/status/$it" },
                Probe(HttpMethod.Delete) { "/api/v1/kill/$it" },
                Probe(HttpMethod.Get) { "/api/v1/artifacts?processId=$it&path=cmd_0.out" },
                Probe(HttpMethod.Get) { "/api/v1/artifacts/list?processId=$it" },
                Probe(HttpMethod.Get) { "/api/v1/status/$it/messages" },
                Probe(HttpMethod.Post) { "/api/v1/status/$it/messages" },
                Probe(HttpMethod.Post) { "/api/v1/processes/$it/retry" },
                Probe(HttpMethod.Post) { "/api/v1/processes/$it/resume" },
                Probe(HttpMethod.Get) { "/api/v1/processes/$it/langgraph" },
            ),
        )

    @Test
    fun `a caller who may see but not control or retry the run gets the same 404 as for an absent one`() {
        assertSameDenial(
            mapOf("reader" to readToken),
            "read-token",
            listOf(
                Probe(HttpMethod.Delete) { "/api/v1/kill/$it" },
                Probe(HttpMethod.Post) { "/api/v1/status/$it/messages" },
            ),
        )
        // The owner lacks RUN: the denial is the canRetry branch both replays share, so both are probed.
        assertSameDenial(
            mapOf("alice" to ownerToken),
            "owner-token",
            listOf(
                Probe(HttpMethod.Post) { "/api/v1/processes/$it/retry" },
                Probe(HttpMethod.Post) { "/api/v1/processes/$it/resume" },
            ),
        )
    }

    @Test
    fun `the SSE streams answer a hidden run the same bodyless 404 as an absent one`() =
        assertSameDenial(
            mapOf("mallory" to foreignToken),
            "foreign-token",
            listOf(
                Probe(HttpMethod.Get) { "/api/v1/stream/processes/$it/logs?cmd=0&stream=out" },
                Probe(HttpMethod.Get) { "/api/v1/stream/processes/$it/llm-events?cmd=0" },
            ),
            bare = true,
        )
}
