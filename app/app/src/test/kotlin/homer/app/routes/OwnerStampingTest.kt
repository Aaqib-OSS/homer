package homer.app.routes

import homer.app.apiJson
import homer.app.buildBearerProvider
import homer.app.configureStatusPages
import homer.app.executors.ProcessExecutor
import homer.app.executors.ProcessFactory
import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.fixtures.replayRouteDeps
import homer.app.fixtures.routeAgentRunStarter
import homer.app.infra.AgentInputResolver
import homer.app.models.Agent
import homer.app.models.AuthConfig
import homer.app.models.ProcessCreationResult
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.TokenConfig
import homer.app.services.AgentRunStarter
import homer.app.services.Authorizer
import homer.app.services.ProcessManager
import homer.app.services.RunPreflight
import homer.app.services.StartAdmission
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Direct process-creation entry points stamp the real caller: execute and debug from the principal, retry from
 * the RETRYING caller, deliberately not the source run's owner. The production bearer provider is mounted so
 * `call.principalName()` runs through the real Authentication pipeline.
 */
class OwnerStampingTest {
    private fun Application.installBearerAuth(tokenToPrincipal: Map<String, String>) {
        val tokens = tokenToPrincipal.entries.associate { (token, principal) -> principal to TokenConfig(token = token) }
        install(Authentication) { buildBearerProvider(AuthConfig.Bearer(tokens = tokens)) }
        configureStatusPages()
    }

    @Test
    fun `POST agent stamps owner from the authenticated principal`() =
        testApplication {
            val agent = AgentFixtures.simpleAgent(name = "echo")
            val agentInputResolver = AgentInputResolver()
            val mockProcessFactory = mockk<ProcessFactory>(relaxed = true)
            val mockProcessExecutor = mockk<ProcessExecutor>(relaxed = true)
            coEvery { mockProcessExecutor.execute(any(), any()) } returns ProcessCreationResult(processId = 1)
            val agentRunStarter =
                AgentRunStarter(
                    serverId = "test-server",
                    processExecutor = mockProcessExecutor,
                    processFactory = mockProcessFactory,
                    telemetryService = TestFixtures.mockTelemetryService(),
                    preflight =
                        RunPreflight(
                            maxInvocationDepth = 5,
                            costMeter = mockk(relaxed = true),
                            cooldownGate = mockk(relaxed = true),
                        ),
                    admission = StartAdmission(maintenanceGate = mockk(relaxed = true), processReads = mockk(relaxed = true)),
                )

            application {
                install(ContentNegotiation) { json(apiJson) }
                installBearerAuth(mapOf("run-token" to "ci"))
                routing {
                    authenticate("auth-bearer") {
                        post("/api/v1/agent/{agentName}") {
                            handleAgentExecution(call, agent, agentInputResolver, agentRunStarter)
                        }
                    }
                }
            }

            val response =
                client.post("/api/v1/agent/echo") {
                    header(HttpHeaders.Authorization, "Bearer run-token")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            verify(exactly = 1) {
                mockProcessFactory.create(
                    match {
                        it.agent == agent &&
                            it.invocationChain == listOf("echo") &&
                            it.owner == "ci"
                    },
                )
            }
        }

    @Test
    fun `POST agents debug stamps owner from the authenticated principal`() =
        testApplication {
            val agent = AgentFixtures.simpleAgent(name = "debug-agent")
            val agentInputResolver = AgentInputResolver()
            val mockProcessFactory = mockk<ProcessFactory>(relaxed = true)
            val mockProcessExecutor = mockk<ProcessExecutor>(relaxed = true)
            coEvery { mockProcessExecutor.execute(any(), any()) } returns ProcessCreationResult(processId = 7)

            application {
                install(ContentNegotiation) { json(apiJson) }
                installBearerAuth(mapOf("debug-token" to "dana"))
                routing {
                    authenticate("auth-bearer") {
                        post("/api/v1/agents/{agentName}/debug") {
                            DirectStartDeps(
                                agentInputResolver = agentInputResolver,
                                agentRunStarter =
                                    routeAgentRunStarter(
                                        processFactory = mockProcessFactory,
                                        processExecutor = mockProcessExecutor,
                                        telemetryService = TestFixtures.mockTelemetryService(),
                                    ),
                            ).handleAgentDebug(call, agent)
                        }
                    }
                }
            }

            val response =
                client.post("/api/v1/agents/debug-agent/debug") {
                    header(HttpHeaders.Authorization, "Bearer debug-token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"commandIndex":0,"env":{},"queryParams":{},"headers":{}}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            verify(exactly = 1) {
                mockProcessFactory.create(
                    match {
                        it.agent.name == "debug-agent" &&
                            it.queryParams.isEmpty() &&
                            it.commandIndices == listOf(0) &&
                            it.owner == "dana"
                    },
                )
            }
        }

    @Test
    fun `POST retry stamps owner from the retrying caller, not the source process owner`() =
        testApplication {
            val agent = AgentFixtures.simpleAgent(name = "deploy")
            val sourceProcess =
                ProcessInfo(
                    id = 42,
                    status = ProcessStatus.FINISHED,
                    agentName = "deploy",
                    inputParams = emptyMap(),
                    owner = "alice",
                )
            val agentInputResolver = AgentInputResolver()
            val mockProcessFactory = mockk<ProcessFactory>(relaxed = true)
            val mockProcessExecutor = mockk<ProcessExecutor>(relaxed = true)
            coEvery { mockProcessExecutor.execute(any(), any()) } returns ProcessCreationResult(processId = 99)

            application {
                install(ContentNegotiation) { json(apiJson) }
                installBearerAuth(mapOf("bob-token" to "bob"))
                routing {
                    authenticate("auth-bearer") {
                        post("/api/v1/processes/{id}/retry") {
                            replayRouteDeps(
                                DirectStartDeps(
                                    agentInputResolver = agentInputResolver,
                                    agentRunStarter =
                                        routeAgentRunStarter(
                                            processFactory = mockProcessFactory,
                                            processExecutor = mockProcessExecutor,
                                            telemetryService = TestFixtures.mockTelemetryService(),
                                        ),
                                ),
                            ).handleRetry(call, sourceProcess, agent)
                        }
                    }
                }
            }

            val response =
                client.post("/api/v1/processes/42/retry") {
                    header(HttpHeaders.Authorization, "Bearer bob-token")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            verify(exactly = 1) {
                mockProcessFactory.create(
                    match {
                        it.agent == agent &&
                            it.queryParams.isEmpty() &&
                            it.owner == "bob"
                    },
                )
            }
        }
}
