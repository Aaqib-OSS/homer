package homer.app.fixtures

import homer.app.apiJson
import homer.app.buildBearerProvider
import homer.app.configureStatusPages
import homer.app.executors.ProcessExecutor
import homer.app.executors.ProcessFactory
import homer.app.infra.TelemetryService
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.Server
import homer.app.models.TokenConfig
import homer.app.routes.ApiDeps
import homer.app.routes.DirectStartDeps
import homer.app.routes.RunRouteDeps
import homer.app.routes.apiV1Routes
import homer.app.routes.callbackDeps
import homer.app.routes.callbackRoutes
import homer.app.services.AgentRunStarter
import homer.app.services.Authorizer
import homer.app.services.CooldownGate
import homer.app.services.CostMeter
import homer.app.services.DispatchRecordService
import homer.app.services.MaintenanceModeService
import homer.app.services.ProcessManager
import homer.app.services.QuestionsService
import homer.app.services.RunPreflight
import homer.app.services.StartAdmission
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.AuthenticationStrategy
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

/**
 * Mounts the production [apiV1Routes] in a `testApplication` with a relaxed [ApiDeps] mock; [stubDeps] wires the
 * real dependencies a test needs. ContentNegotiation is installed routing-scoped with the production [apiJson].
 */
internal fun ApplicationTestBuilder.mountApiV1Routes(stubDeps: ApiDeps.() -> Unit = {}): ApiDeps {
    val deps =
        mockk<ApiDeps>(relaxed = true) {
            // Unauthenticated, no grants, as in unsecured-mode production: every Authorizer check passes.
            // Tests of grants enforcement stub `authorizer` themselves.
            every { authorizer } returns Authorizer(emptyMap(), emptyMap(), enabled = false)
            // The questions list masks through this service; a bare relaxed mock would blank every answer.
            // Tests of masking stub a real one.
            every { dispatchRecordService } returns passthroughDispatchRecordService()
            stubDeps()
        }
    application {
        // Matches production wiring: handlers signal error statuses by
        // throwing HomerException subclasses (e.g. QuestionNotFound → 404).
        configureStatusPages()
        routing {
            install(ContentNegotiation) { json(apiJson) }
            apiV1Routes(deps)
        }
    }
    return deps
}

/**
 * Same shape as [mountApiV1Routes] for the token-authenticated
 * [callbackRoutes]. StatusPages is installed because the handlers signal
 * 404/409/429 via HomerException subclasses, matching production wiring.
 */
internal fun ApplicationTestBuilder.mountCallbackRoutes(stubDeps: ApiDeps.() -> Unit = {}): ApiDeps {
    val deps =
        mockk<ApiDeps>(relaxed = true) {
            // The answer poll masks through this service; a bare relaxed mock would blank every answer.
            every { dispatchRecordService } returns passthroughDispatchRecordService()
            stubDeps()
        }
    application {
        configureStatusPages()
        routing {
            install(ContentNegotiation) { json(apiJson) }
            callbackRoutes(deps.callbackDeps())
        }
    }
    return deps
}

/**
 * A [DispatchRecordService] whose answer masking is the identity: the question's own answer, what a plain
 * question is served with. Route tests that do not exercise dispatch masking stub the service this way
 * instead of building a real one.
 */
internal fun passthroughDispatchRecordService(): DispatchRecordService =
    mockk(relaxed = true) {
        coEvery { maskedAnswer(any<QuestionsService.Question>()) } answers { firstArg<QuestionsService.Question>().answer }
        every { maskedAnswer(any<QuestionsService.Question>(), any()) } answers { firstArg<QuestionsService.Question>().answer }
    }

/** The production [Authorizer] for a bearer-only config holding [tokens]. */
internal fun authorizerFor(tokens: Map<String, TokenConfig>): Authorizer =
    Authorizer.from(
        AppConfig(
            server = Server(apiAuth = AuthConfig.Bearer(tokens = tokens)),
            agentsSearchPath = "unused",
            workspaceRootPath = "unused",
            databasePath = "unused",
        ),
    )

/**
 * The status of [method] [target] sent as JSON, with [bearer] when it holds one, and the body —
 * read whenever the caller asked for it or the status was not `200`, so a failure case never
 * returns a body the caller cannot assert on. Shared by the matrix and canary sweeps.
 */
internal suspend fun ApplicationTestBuilder.send(
    method: String,
    target: String,
    bearer: String?,
    body: String? = null,
    readBody: Boolean = false,
): Pair<Int, String?> =
    client
        .prepareRequest(target) {
            this.method = HttpMethod.parse(if (method == "*") "GET" else method)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            bearer?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            body?.let {
                contentType(ContentType.Application.Json)
                setBody(it)
            }
        }.execute { response ->
            val status = response.status.value
            status to (if (readBody || status != 200) response.bodyAsText() else null)
        }

/**
 * Mounts the production [apiV1Routes] behind the production bearer provider (`buildBearerProvider`) for [tokens],
 * nested in `authenticate(...)` as `configureRouting` does, so grants tests run the real authentication path.
 */
internal fun Application.installGrantsApp(
    tokens: Map<String, TokenConfig>,
    deps: ApiDeps,
) {
    install(Authentication) { buildBearerProvider(AuthConfig.Bearer(tokens = tokens)) }
    configureStatusPages()
    routing {
        install(ContentNegotiation) { json(apiJson) }
        authenticate("auth-bearer", strategy = AuthenticationStrategy.FirstSuccessful) {
            apiV1Routes(deps)
        }
    }
}

/**
 * The [RunRouteDeps] a retry or resume handler reads, grants off unless [authorizer] is given; the collaborators
 * neither handler touches are relaxed mocks.
 */
internal fun replayRouteDeps(
    directStart: DirectStartDeps,
    processManager: ProcessManager = mockk(relaxed = true),
    authorizer: Authorizer = Authorizer(emptyMap(), emptyMap(), enabled = false),
): RunRouteDeps =
    RunRouteDeps(
        authorizer = authorizer,
        processManager = processManager,
        agentsService = mockk(relaxed = true),
        langGraphRunStatusService = mockk(relaxed = true),
        agentRunStarter = directStart.agentRunStarter,
        directStart = directStart,
    )

/**
 * The [AgentRunStarter] a route test drives: the real preflight and start sequence over [processFactory] and
 * [processExecutor], with the gates the test does not exercise left as relaxed mocks.
 */
internal fun routeAgentRunStarter(
    processFactory: ProcessFactory,
    processExecutor: ProcessExecutor,
    telemetryService: TelemetryService,
    costMeter: CostMeter = mockk(relaxed = true),
    cooldownGate: CooldownGate = mockk(relaxed = true),
    maintenanceGate: MaintenanceModeService = mockk(relaxed = true),
    maxInvocationDepth: Int = 5,
): AgentRunStarter =
    AgentRunStarter(
        serverId = "test-server",
        processExecutor = processExecutor,
        processFactory = processFactory,
        telemetryService = telemetryService,
        preflight = RunPreflight(maxInvocationDepth = maxInvocationDepth, costMeter = costMeter, cooldownGate = cooldownGate),
        admission = StartAdmission(maintenanceGate = maintenanceGate, processReads = mockk(relaxed = true)),
    )
