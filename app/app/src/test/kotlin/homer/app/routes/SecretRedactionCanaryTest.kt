package homer.app.routes

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.ResetDrainingExtension
import homer.app.auth.oidc.withOidc
import homer.app.configureServer
import homer.app.fixtures.eventually
import homer.app.fixtures.send
import homer.app.infra.PasswordVerifier
import homer.app.infra.RunLineage
import homer.app.infra.SecretRedactor
import homer.app.infra.WorkspaceConfigFactory
import homer.app.models.Action
import homer.app.models.Agent
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.DispatchRegistration
import homer.app.models.Grant
import homer.app.models.LangfuseConfig
import homer.app.models.LockStrategy
import homer.app.models.McpServerConfig
import homer.app.models.NewRunRecord
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import homer.app.models.OidcSettings
import homer.app.models.OpenTelemetryExport
import homer.app.models.PasswordUserConfig
import homer.app.models.ProcessStatus
import homer.app.models.RateLimitConfig
import homer.app.models.RunnerConfig
import homer.app.models.Server
import homer.app.models.TagValidation
import homer.app.models.TokenConfig
import homer.app.services.AgentsService
import homer.app.services.ContinuationRegistration
import homer.app.services.ContinuationService
import homer.app.services.DispatchRecordService
import homer.app.services.ProcessEvent
import homer.app.services.ProcessEventBroadcaster
import homer.app.services.ProcessManager
import homer.app.services.QuestionsService
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.koin.ktor.ext.get
import org.slf4j.LoggerFactory
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import ch.qos.logback.classic.Logger as LogbackLogger
import java.util.logging.Handler as JulHandler
import java.util.logging.Level as JulLevel
import java.util.logging.LogRecord as JulLogRecord
import java.util.logging.Logger as JulLogger

/**
 * The redaction canary: one run with a canary secret input and a `@SYSENV`-backed global, then every response
 * body and SSE frame it can produce, read back and asserted canary-free. Payloads come from [CANARY_ROUTES]; a
 * new stop marker ([sseStop]) or driver event ([drive]) is added here (app/CLAUDE.md, "Adding a new HTTP endpoint").
 */
@ExtendWith(ResetDrainingExtension::class)
class SecretRedactionCanaryTest {
    @TempDir
    lateinit var dir: File

    private lateinit var app: Application

    private val json = Json { ignoreUnknownKeys = true }

    private val secretCanary = "HMR-CANARY-SECRET-${UUID.randomUUID()}"

    private val sysEnvCanary = "HMR-CANARY-SYSENV-${UUID.randomUUID()}"

    private val canaries get() = listOf(secretCanary, sysEnvCanary)

    /** The seeded canary run and the pending resources the sweep probes. */
    private class Canary(
        val processId: Int,
        val watchedId: Int,
        val questionId: String,
        val dispatchId: Int,
        val continuationId: Int,
        /** The dispatch-bound question whose answer is the canary under the target's `secret: true` input. */
        val answeredQuestionId: String,
        /** The asking run's callback token, which the two `RUN_CALLBACK` rows probe with. */
        val callbackToken: String,
    )

    @Test
    fun `every registered route has exactly one canary row and every row names a registered route`() =
        testApplication {
            boot()
            val rows = CANARY_ROUTES.map { it.route }
            assertEquals(rows.distinct(), rows, "a route has more than one canary row")
            val registered = registeredRoutes(app)
            assertEquals(registered.distinct(), registered, "a route is registered twice")
            assertEquals(
                emptySet<String>(),
                rows.toSet() - registered.toSet(),
                "a canary row names a route that is not registered",
            )
            assertEquals(
                emptySet<String>(),
                registered.toSet() - rows.toSet(),
                "a registered route has no canary row: add one to CANARY_ROUTES (app/CLAUDE.md, " +
                    "'Adding a new HTTP endpoint')",
            )
        }

    @Test
    fun `every exempt row states a reason`() {
        val exempt = CANARY_ROUTES.filter { it.payload == null }
        assertTrue(exempt.isNotEmpty(), "a table with no exempt row would make this test vacuous")
        assertEquals(
            emptyList<String>(),
            exempt.filter { it.note.isBlank() }.map { it.route },
            "an exempt row must say why the route carries no run data",
        )
        assertEquals(
            emptyList<String>(),
            CANARY_ROUTES.filter { it.payload != null && it.note.isBlank() }.map { it.route },
            "a served row must say what its body is",
        )
    }

    @Test
    fun `no served response body or log line carries the secret-input or SYSENV canary`() =
        testApplication {
            val canary = seedCanaryRun()
            val served = CANARY_ROUTES.filter { it.payload != null && it.payload != CanaryPayload.SSE }
            assertTrue(served.isNotEmpty(), "the sweep must probe something")
            // The probes are what the server writes to the log, so the capture brackets them alone.
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val root = LoggerFactory.getLogger(LogbackLogger.ROOT_LOGGER_NAME) as LogbackLogger
            root.addAppender(appender)
            val failures =
                try {
                    served.mapNotNull { row -> probe(row, canary) }
                } finally {
                    root.detachAppender(appender)
                    appender.stop()
                }
            assertTrue(failures.isEmpty(), failures.joinToString("\n"))
            val log = appender.list.joinToString("\n") { it.formattedMessage }
            assertTrue(canaries.none { it in log }, "the server log leaked a canary: ${preview(log)}")
        }

    @Test
    fun `the load-errors route serves the scan's messages without either canary value`() =
        testApplication {
            boot()

            val (status, body) = send("GET", "/api/v1/agents/load-errors", ADMIN_TOKEN, readBody = true)
            val served = body.orEmpty()

            assertEquals(200, status, "the load errors must be readable: ${preview(served)}")
            assertTrue("load-error-sysenv" in served, "the refused agent must be reported: ${preview(served)}")
            assertTrue("'$SYSENV_KEY'" in served, "the refusal must name the variable: ${preview(served)}")
            assertTrue("load-error-hostile" in served, "the unparseable definition must be reported: ${preview(served)}")
            assertTrue(canaries.none { it in served }, "the load errors must carry no canary value: ${preview(served)}")
        }

    @Test
    fun `no SSE frame of the four streams carries either canary`() =
        testApplication {
            val canary = seedCanaryRun()
            val streams = CANARY_ROUTES.filter { it.payload == CanaryPayload.SSE }
            assertEquals(
                listOf(
                    "GET /api/v1/stream/processes",
                    "GET /api/v1/stream/processes/{id}/logs",
                    "GET /api/v1/stream/processes/{id}/llm-events",
                    "GET /api/v1/stream/agents",
                ),
                streams.map { it.route },
                "all four streams must be covered",
            )
            val failures = streams.mapNotNull { row -> sseProbe(row, canary) }
            assertTrue(failures.isEmpty(), failures.joinToString("\n"))
        }

    @Test
    fun `the canary run holds both canaries in its stored inputs and its output is real and canary-free`() =
        testApplication {
            val canary = seedCanaryRun()
            val info = app.get<ProcessManager>().getProcessInfo(canary.processId)
            requireNotNull(info) { "the canary run must still have a row" }
            assertEquals(secretCanary, info.inputParams["CANARY_IN"], "the run's stored secret input must hold the canary")
            assertEquals(secretCanary, info.inputParams["TAGGED_IN"], "the run's stored tag input must hold the canary")
            assertEquals(setOf("CANARY_IN"), info.secretInputKeys, "the run's secret-input snapshot is taken at start")
            assertTrue(
                info.tags.any { secretCanary in it },
                "the stored run must carry the canary in a tag, or the screen has nothing to drop: " +
                    preview(info.tags.toString()),
            )

            // The SYSENV canary reaches no route of its own: its only surface is the run's env, so
            // this is the proof that it is a live needle rather than a config line nothing read.
            val workspace =
                app.get<WorkspaceConfigFactory>().createWorkspaceConfig(
                    lineage = RunLineage(processId = canary.processId),
                    agent = Agent(name = "canary", commands = emptyList(), lockStrategy = LockStrategy(key = "lock")),
                    queryParams = emptyMap(),
                )
            assertEquals(sysEnvCanary, workspace.env[SYSENV_KEY], "the SYSENV canary must reach the run's env")
            assertTrue(SYSENV_KEY in workspace.secretEnvNames, "an @SYSENV-backed global declares its value secret")
            assertEquals(
                SecretRedactor.REDACTED,
                SecretRedactor
                    .from(
                        workspace.env,
                        workspace.secretEnvNames,
                        hostEnv = { null },
                        minNeedleLength = TagValidation.SECRET_NEEDLE_MIN_LENGTH,
                    ).redact(sysEnvCanary),
                "the run's screen must mask the SYSENV canary",
            )

            val artifacts = requireNotNull(info.artifactsDir) { "the canary run must have an artifacts dir" }
            val stdOut = artifacts.resolve("cmd_0.out").toFile().readText()
            assertTrue("hi" in stdOut, "the canary run's stdout must be its own real output: ${preview(stdOut)}")
            assertTrue(canaries.none { it in stdOut }, "the never-masked stdout tail must hold no canary: ${preview(stdOut)}")
            val written = artifacts.resolve("out.txt").toFile().readText()
            assertTrue("there" in written, "the canary run must really write into its artifacts dir: ${preview(written)}")
        }

    // ---------- the failed run ----------

    /**
     * A step whose exception quotes both canaries — its fake CLI echoes the run's env onto stdout,
     * which the fail-closed parse quotes back — must leave neither in the status body, the server log
     * or the exported spans. The exception event itself is pinned in the executors' own tests.
     */
    @Test
    fun `a failed run's status body, log and exported spans carry neither canary`() =
        testApplication {
            writeFailingAgent()
            boot()
            // Attached after boot so the capture is the run's own output, not the boot's.
            val exported = mutableListOf<String>()
            val exporterLogger = JulLogger.getLogger(LOGGING_EXPORTER_LOGGER)
            val handler =
                object : JulHandler() {
                    override fun publish(record: JulLogRecord) {
                        exported += record.message
                    }

                    override fun flush() {}

                    override fun close() {}
                }
            exporterLogger.addHandler(handler)
            // An earlier test in the same JVM can leave the JUL logger silenced; pin the level for the capture.
            exporterLogger.level = JulLevel.ALL
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val root = LoggerFactory.getLogger(LogbackLogger.ROOT_LOGGER_NAME) as LogbackLogger
            root.addAppender(appender)
            try {
                val started =
                    send(
                        "POST",
                        "/api/v1/agent/$FAILING_AGENT",
                        ADMIN_TOKEN,
                        FAILING_START_BODY.replace("{canary}", secretCanary),
                        readBody = true,
                    )
                assertEquals(200, started.first, "the failing run must start: ${preview(started.second.orEmpty())}")
                val processId =
                    parseJsonObject("the failing run's start", started.second!!)
                        .getValue("processId")
                        .jsonPrimitive.int
                awaitStatus(processId, ProcessStatus.FAILED)

                val (status, body) = send("GET", "/api/v1/status/$processId", ADMIN_TOKEN, readBody = true)
                assertEquals(200, status, "the failing run's status must be readable: ${preview(body.orEmpty())}")
                val errMsg =
                    parseJsonObject("the failing run's status", body!!)
                        .getValue("executions")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("errMsg")
                        .jsonPrimitive.content
                // The step's exception quoted both canaries, so the mask is the proof the screen ran.
                assertTrue("stdout line is not valid JSON" in errMsg, "the step's own reason must be served: ${preview(errMsg)}")
                assertTrue(SecretRedactor.REDACTED in errMsg, "the served reason must be screened: ${preview(errMsg)}")
                assertTrue(canaries.none { it in errMsg }, "the served reason leaked a canary: ${preview(errMsg)}")

                eventually(timeout = 30.seconds) {
                    val log = appender.list.joinToString("\n") { it.formattedMessage }
                    assertTrue(
                        "MalformedLlmOutputException" in log,
                        "the run's failure must reach the log: ${preview(log)}",
                    )
                    assertTrue(canaries.none { it in log }, "the server log leaked a canary: ${preview(log)}")
                }
                // The batch processor exports on its own schedule, so the lines are awaited.
                eventually(timeout = 30.seconds) {
                    val spans = exported.joinToString("\n")
                    assertTrue(spans.isNotEmpty(), "the logging exporter wrote no span line")
                    assertTrue(canaries.none { it in spans }, "the exported spans leaked a canary: ${preview(spans)}")
                }
            } finally {
                root.detachAppender(appender)
                appender.stop()
                exporterLogger.removeHandler(handler)
                exporterLogger.level = null
            }
        }

    // ---------- the canary run ----------

    /** Boots the server, starts the canary run, flips the agent, then seeds the pending resources. */
    private suspend fun ApplicationTestBuilder.seedCanaryRun(): Canary {
        boot()
        val started =
            send(
                "POST",
                "/api/v1/agent/$CANARY_AGENT",
                ADMIN_TOKEN,
                CANARY_START_BODY.replace("{canary}", secretCanary),
                readBody = true,
            )
        assertEquals(200, started.first, "the canary run must start: ${preview(started.second.orEmpty())}")
        val processId =
            parseJsonObject("the canary run's start", started.second!!)
                .getValue("processId")
                .jsonPrimitive.int
        awaitStatus(processId, ProcessStatus.FINISHED)
        // The response above echoed `TAGGED_IN` in the clear, as a declared non-secret input should; every read below
        // follows the flip, so the sweep asserts what the API serves for this run now (ADR-0052).
        flipCanaryAgentToSecretTagged()

        // The pending resources hang off runs created after the reload: `/agents/reload` kills the CREATED runs of an
        // agent it updated, so a run made before the flip would be gone by the time they are probed.
        val processes = app.get<ProcessManager>()
        val watched = processes.obtainProcessId(NewRunRecord(CANARY_AGENT, owner = ADMIN))
        val questions = app.get<QuestionsService>()
        val callbackToken = questions.registerProcess(watched, CANARY_AGENT)
        val question = questions.ask(watched, "Proceed?")
        val dispatch =
            app
                .get<DispatchRecordService>()
                .create(
                    DispatchRegistration(watched, CANARY_AGENT, "answer", mapOf("canary" to secretCanary), null),
                    "Pick?",
                    emptyList(),
                )
        // A dispatch-bound answer that becomes the target's `secret: true` input: the questions list must
        // serve it masked, or the canary reaches the sweep through this row (ADR-0052).
        val answered =
            app
                .get<DispatchRecordService>()
                .create(
                    DispatchRegistration(watched, CANARY_AGENT, "canary", emptyMap(), null),
                    "Which token?",
                    emptyList(),
                )
        questions.answer(answered.questionId, secretCanary)
        val watchedToo = processes.obtainProcessId(NewRunRecord(CANARY_AGENT, owner = ADMIN))
        val continuation =
            app
                .get<ContinuationService>()
                .create(
                    ContinuationRegistration(
                        watched,
                        CANARY_AGENT,
                        mapOf("canary" to secretCanary),
                        "result",
                        null,
                    ),
                    watchedToo,
                    null,
                )
        return Canary(processId, watched, question.id, dispatch.dispatchId, continuation, answered.questionId, callbackToken)
    }

    /**
     * Rewrites the canary agent so its tag input is secret too, and reloads. A `tags.fromInputs` tag may only name a
     * non-secret input, so this flip after the first reads makes the tag assertion non-vacuous (ADR-0052, ADR-0060).
     * The reload also kills the CREATED runs of the agent, so the seeded resources are created afterwards.
     */
    private suspend fun ApplicationTestBuilder.flipCanaryAgentToSecretTagged() {
        writeAgent(phaseOne = false)
        val (status, body) = send("POST", "/api/v1/agents/reload", ADMIN_TOKEN, readBody = true)
        assertEquals(200, status, "the canary agent must reload: ${preview(body.orEmpty())}")
        assertEquals(
            setOf("CANARY_IN", "TAGGED_IN"),
            app
                .get<AgentsService>()
                .agents
                .getValue(CANARY_AGENT)
                .secretEnvNames,
            "the flip must leave both canary inputs secret, or the sweep below proves nothing",
        )
    }

    private suspend fun ApplicationTestBuilder.boot() {
        writeAgent(phaseOne = true)
        writeLoadErrorAgents()
        application {
            configureServer(config().withOidc(oidcSettings()))
            app = this
        }
        startApplication()
    }

    /**
     * OIDC wiring so the canary boot mounts every optional surface the routes know (the two OIDC
     * handshake routes among them, whose CANARY_ROUTES rows then name registered routes). The issuer
     * is unreachable on purpose: the sweep never drives a login, and discovery backs off in the background.
     */
    private fun oidcSettings(): OidcSettings =
        OidcSettings(
            issuer = "http://localhost:1",
            clientId = "canary-oidc-client",
            clientSecret = "canary-oidc-client-secret",
            redirectUri = "http://localhost:3000/api/v1/auth/oidc/callback",
            access = OidcAccessRule("groups", listOf("member")),
            mappings = listOf(OidcMapping("groups", "member", grants = listOf(Grant(listOf("*"), listOf(Action.READ))))),
            sessionSecret = "canary-oidc-session-secret-aaaaaaaaaa",
            cookieSecure = false,
        )

    /**
     * Two directories every scan fails, so `/agents/load-errors` serves real messages: one whose `env` references
     * the `@SYSENV`-backed [SYSENV_KEY] (refused by name, never by value), and one whose definition holds
     * [secretCanary] above a malformed tail — the source snippet a YAML parse error echoes stays near its mark.
     */
    private fun writeLoadErrorAgents() {
        val refused = File(dir, "agents/load-error-sysenv").apply { mkdirs() }
        File(refused, "agent.yaml").writeText(
            "name: load-error-sysenv\nenv:\n  TOKEN: \"@SYSENV:$SYSENV_KEY\"\ncommands:\n  - !<cmd>\n    cmd: echo hi\n",
        )
        val hostile = File(dir, "agents/load-error-hostile").apply { mkdirs() }
        File(hostile, "agent.yaml").writeText(
            buildString {
                append("name: load-error-hostile\n")
                append("description: $secretCanary\n")
                repeat(40) { append("# filler line $it\n") }
                append("commands: [\n")
            },
        )
    }

    /** Waits for the canary run to reach [status]; the run is local and its script is trivial. */
    private suspend fun ApplicationTestBuilder.awaitStatus(
        processId: Int,
        status: ProcessStatus,
    ) {
        eventually(timeout = 30.seconds) {
            val (code, body) = send("GET", "/api/v1/status/$processId", ADMIN_TOKEN, readBody = true)
            assertEquals(200, code, "the canary run's status must be readable")
            assertEquals(
                status.name,
                parseJsonObject("the canary run's status", body!!)
                    .getValue("status")
                    .jsonPrimitive.content,
            )
        }
    }

    // ---------- the sweep ----------

    /** What is wrong with [row]'s answer to the admin, or null when it is expected and canary-free. */
    private suspend fun ApplicationTestBuilder.probe(
        row: CanaryRoute,
        canary: Canary,
    ): String? {
        val bearer = if (row.auth == CanaryAuth.RUN_CALLBACK) canary.callbackToken else ADMIN_TOKEN
        val (status, body) =
            send(
                row.route.substringBefore(' '),
                fill(row.target ?: row.route.substringAfter(' '), canary),
                bearer,
                row.body?.let { fill(it, canary) },
                readBody = true,
            )
        if (status != row.expect) return "${row.route}: expected ${row.expect}, got $status ${preview(body.orEmpty())}"
        if (mcpToolFailed(body.orEmpty())) return "${row.route}: the MCP tool call failed: ${preview(body.orEmpty())}"
        val served = body.orEmpty() + (if (row.startsRun) storedRowOfStartedRun(body.orEmpty()) else "")
        val leaked = canaries.count { it in served }
        return "${row.route}: leaks $leaked canary value(s) in ${preview(served)}".takeIf { leaked > 0 }
    }

    /**
     * The status row of the run a start response's [body] reports, read once the run finished: a run of
     * the canary agent must not outlive the test, and its stored inputs are where the canaries rest.
     */
    private suspend fun ApplicationTestBuilder.storedRowOfStartedRun(body: String): String {
        val started = startedProcessId(body)
        awaitStatus(started, ProcessStatus.FINISHED)
        val (status, stored) = send("GET", "/api/v1/status/$started", ADMIN_TOKEN, readBody = true)
        assertTrue(
            status == 200 && "CANARY_IN" in stored.orEmpty(),
            "run $started must read back with its stored inputs: $status ${preview(stored.orEmpty())}",
        )
        return stored.orEmpty()
    }

    @Test
    fun `the MCP guard fails a probe answered with a JSON-RPC error or an isError result`() {
        assertTrue(mcpToolFailed("""{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"bad"}}"""))
        assertTrue(mcpToolFailed("""{"jsonrpc":"2.0","id":1,"result":{"isError":true}}"""))
        assertFalse(mcpToolFailed("""{"jsonrpc":"2.0","id":1,"result":{"content":[]}}"""))
        assertFalse(mcpToolFailed("""{"id":1,"error":"a stored run error"}"""))
        // `/mcp/questions` answers in SSE mode: a failure framed inside the `data:` envelope is one too.
        assertTrue(
            mcpToolFailed(
                """event: message
data: {"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"bad"}}

: heartbeat

""",
            ),
        )
        assertTrue(mcpToolFailed("""data: {"jsonrpc":"2.0","id":1,"result":{"isError":true}}"""))
        assertFalse(
            mcpToolFailed(
                """event: message
data: {"jsonrpc":"2.0","id":1,"result":{"content":[]}}

""",
            ),
        )
        // A reply split across two `data:` lines of one frame is still one message.
        assertTrue(
            mcpToolFailed(
                """data: {"jsonrpc":"2.0","id":1,
data: "error":{"code":-32602,"message":"bad"}}

""",
            ),
        )
    }

    /**
     * Whether [body] is a JSON-RPC `error` reply or a tool result flagged `isError`; both still answer `200`.
     * The `/mcp/questions` row answers in SSE mode, so its `data:` frames are unwrapped first — otherwise a
     * failure reply framed as SSE parses as nothing and the guard passes without having read the answer.
     */
    private fun mcpToolFailed(body: String): Boolean = sseJsonMessages(body).any(::jsonRpcReplyFailed)

    /** [body]'s JSON-RPC messages: one per SSE frame's `data:` lines when it is SSE-framed, else the body alone. */
    private fun sseJsonMessages(body: String): List<String> {
        val messages =
            body.trim().split(Regex("\n\r?\n")).mapNotNull { frame ->
                frame
                    .lineSequence()
                    .filter { it.startsWith("data:") }
                    .joinToString("\n") { it.removePrefix("data:").trim() }
                    .takeIf { it.isNotEmpty() }
            }
        return messages.ifEmpty { listOf(body.trim()) }
    }

    /** Whether [message] is a JSON-RPC `error` reply or a tool result flagged `isError`. */
    private fun jsonRpcReplyFailed(message: String): Boolean {
        val reply = runCatching { json.parseToJsonElement(message).jsonObject }.getOrNull() ?: return false
        val flagged = (reply["result"] as? JsonObject)?.get("isError")?.jsonPrimitive?.boolean == true
        return flagged || ("jsonrpc" in reply && "error" in reply)
    }

    /** The run a start response's [body] reports. */
    private fun startedProcessId(body: String): Int =
        parseJsonObject("a run-start response", body)
            .getValue("processId")
            .jsonPrimitive.int

    /**
     * [body] as a JSON object, for a caller that asserts on its fields. A non-JSON or non-object
     * answer (`[]`, a string, `null`) is rethrown with the parse error alone: both messages embed
     * the raw body, and a failure message names the route, never the value ([preview]).
     */
    private fun parseJsonObject(
        route: String,
        body: String,
    ): JsonObject =
        try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: SerializationException) {
            throw AssertionError("$route answered something other than JSON: ${preview(e.message.orEmpty())}")
        } catch (e: IllegalArgumentException) {
            // `.jsonObject` on a valid-JSON non-object throws this, its message embedding the element.
            throw AssertionError("$route answered something other than a JSON object: ${preview(e.message.orEmpty())}")
        }

    /** What is wrong with [row]'s stream, or null when it ended on its own marker and carried no canary. */
    private suspend fun ApplicationTestBuilder.sseProbe(
        row: CanaryRoute,
        canary: Canary,
    ): String? {
        val frames = readFrames(row, fill(row.target ?: row.route.substringAfter(' '), canary), canary)
        val stop = sseStop(row.route)
        if (stop !in frames) return "${row.route}: the stream never reached its $stop marker in ${preview(frames)}"
        val leaked = canaries.count { it in frames }
        return "${row.route}: leaks $leaked canary value(s) in ${preview(frames)}".takeIf { leaked > 0 }
    }

    /**
     * The frames [row]'s stream writes, read up to the marker its own end carries: `log.end` /
     * `llm.end` for the two tails, a sentinel event for the two broadcast streams. The read is
     * bounded, so a stream that never reaches its marker is a failure ([sseProbe]) rather than a hang.
     */
    private suspend fun ApplicationTestBuilder.readFrames(
        row: CanaryRoute,
        target: String,
        canary: Canary,
    ): String {
        val stop = sseStop(row.route)
        val frames = StringBuilder()
        client
            .prepareGet(target) {
                header(HttpHeaders.Authorization, "Bearer $ADMIN_TOKEN")
                header(HttpHeaders.Accept, "text/event-stream")
            }.execute { response ->
                assertEquals(200, response.status.value, "${row.route} must open")
                coroutineScope {
                    // Repeats: an event emitted before the subscriber attached is dropped (the flow
                    // keeps no replay), so a single shot would race the handshake.
                    val trigger =
                        launch {
                            delay(300)
                            while (true) {
                                drive(row, canary)
                                delay(100)
                            }
                        }
                    try {
                        withTimeoutOrNull(20_000) {
                            val channel = response.bodyAsChannel()
                            while (true) {
                                val line = channel.readLine() ?: break
                                frames.append(line).append('\n')
                                if (stop in line) break
                            }
                        }
                    } finally {
                        trigger.cancel()
                    }
                }
            }
        return frames.toString()
    }

    /** Emits the event [row]'s broadcast stream needs to write a frame; the tails need no driver. */
    private fun drive(
        row: CanaryRoute,
        canary: Canary,
    ) {
        val broadcaster = app.get<ProcessEventBroadcaster>()
        when (sseStop(row.route)) {
            PROCESS_SENTINEL -> {
                broadcaster.emit(ProcessEvent.StatusChanged(canary.processId, ProcessStatus.FINISHED, CANARY_AGENT))
                broadcaster.emit(ProcessEvent.QuestionAsked(canary.processId, PROCESS_SENTINEL, CANARY_AGENT))
            }

            AGENT_SENTINEL -> {
                broadcaster.emit(ProcessEvent.AgentsReloaded(listOf(AGENT_SENTINEL), emptyList(), emptyList()))
            }

            // The two tails end on their own file, so they need no event to drive them.
            else -> {
                return
            }
        }
    }

    /** The line [route]'s stream stops on, which doubles as the key naming the event that drives it. */
    private fun sseStop(route: String): String =
        when {
            route.endsWith("/logs") -> "log.end"
            route.endsWith("/llm-events") -> "llm.end"
            route.endsWith("/stream/processes") -> PROCESS_SENTINEL
            else -> AGENT_SENTINEL
        }

    // ---------- requests, samples and config ----------

    /** [template] with every placeholder the canary run fills; an unfilled one is a broken row. */
    private fun fill(
        template: String,
        canary: Canary,
    ): String {
        val values =
            mapOf(
                "{processId}" to "${canary.processId}",
                "{watchedId}" to "${canary.watchedId}",
                "{questionId}" to canary.questionId,
                "{answeredQuestionId}" to canary.answeredQuestionId,
                "{dispatchId}" to "${canary.dispatchId}",
                "{continuationId}" to "${canary.continuationId}",
                "{agentName}" to CANARY_AGENT,
                "{canary}" to secretCanary,
            )
        val filled = values.entries.fold(template) { acc, (key, value) -> acc.replace(key, value) }
        check(!PLACEHOLDER.containsMatchIn(filled)) { "No sample for a placeholder in '$template'" }
        return filled
    }

    /**
     * [text] as a failure message may carry it: every canary replaced by `<canary>`, then cut short.
     * A body that leaks is the finding, so the message must name the route, never the value.
     */
    private fun preview(text: String): String = canaries.fold(text) { acc, canary -> acc.replace(canary, "<canary>") }.take(200)

    /** The canary agent as phase one (its tag input is not secret) or phase two (it is). */
    private fun writeAgent(phaseOne: Boolean) {
        val agentDir = File(dir, "agents/$CANARY_AGENT").apply { mkdirs() }
        File(agentDir, "agent.yaml").writeText(agentYaml(phaseOne))
    }

    /**
     * The failing agent and the harness CLI it runs: a shell script that echoes the run's own env —
     * both canaries — onto stdout, which is no JSON object, so the step fails on the quoted line.
     * The script lives outside `agents/`, which only holds agent definitions.
     */
    private fun writeFailingAgent() {
        val cli = File(dir, "fake-claude.sh")
        cli.writeText("#!/bin/sh\necho \"\$CANARY_IN \$CANARY_TOKEN\"\n")
        cli.setExecutable(true)
        val agentDir = File(dir, "agents/$FAILING_AGENT").apply { mkdirs() }
        File(agentDir, "agent.yaml").writeText(failingAgentYaml(cli.absolutePath))
    }

    private fun failingAgentYaml(cli: String): String =
        buildString {
            append("name: $FAILING_AGENT\n")
            append("inputs:\n")
            append("  - paramName: canary\n    envName: CANARY_IN\n    src: body\n    type: string\n    required: true\n    secret: true\n")
            append("commands:\n  - !<claude>\n    cmd: \"$cli\"\n    prompt: !<prompt>\n      prompt: hi\n    options: {}\n")
        }

    private fun agentYaml(phaseOne: Boolean): String =
        buildString {
            append("name: $CANARY_AGENT\n")
            append("dispatch:\n  enabled: true\n")
            append("inputs:\n")
            append("  - paramName: canary\n    envName: CANARY_IN\n    src: body\n    type: string\n    required: true\n    secret: true\n")
            append("  - paramName: tagged\n    envName: TAGGED_IN\n    src: body\n    type: string\n    required: false\n")
            if (!phaseOne) append("    secret: true\n")
            if (phaseOne) append("tags:\n  fromInputs:\n    - tagged\n")
            // No canary in the output: /logs and /artifacts are never masked (ADR-0070), so the
            // script's own output is what proves the run really ran, and nothing else.
            append("commands:\n  - !<script>\n    content: |\n      echo hi\n      echo there > \"\$HMR_ARTIFACTS_DIR/out.txt\"\n")
        }

    private fun config(): AppConfig {
        val operators = AuthConfig.Bearer(tokens = mapOf(ADMIN to TokenConfig(token = ADMIN_TOKEN, role = "admin")))
        val password =
            AuthConfig.Password(
                users = mapOf("carol" to PasswordUserConfig(passwordHash = PasswordVerifier().hash("pw", cost = 4), role = "admin")),
                sessionSecret = "canary-session-secret-aaaaaaaaaaaa",
                cookieSecure = false,
                bcryptCost = 4,
            )
        val roomy = RateLimitConfig(limit = 10_000, refillPeriod = 60)
        return AppConfig(
            server =
                Server(
                    apiAuth = AuthConfig.Combined(listOf(operators, password)),
                    mcp = McpServerConfig(enabled = true),
                    corsAllowedOrigins = listOf("http://localhost:3000"),
                    rateLimit = roomy,
                    perCallerRateLimit = roomy,
                    loginRateLimit = roomy,
                ),
            agentsSearchPath = File(dir, "agents").absolutePath,
            workspaceRootPath = File(dir, "workspace").absolutePath,
            databasePath = File(dir, "homer.db").absolutePath,
            // The operator's `@SYSENV`-backed global; `configureServer` does not re-resolve it, so the value is
            // the run's. Its name set (`SysEnvResolver.secretNamesFor`) makes it a needle in every screen.
            globalEnv = mapOf(SYSENV_KEY to sysEnvCanary),
            sysEnvBackedGlobalEnvNames = setOf(SYSENV_KEY),
            // The tag the canary run carries, so `GET /costs/by-tag` screens its values on read.
            costTrackedTagKeys = listOf(TAG_KEY),
            langfuse = LangfuseConfig(serverUrl = "http://localhost:9", publicKey = "pk-test", secretKey = "sk-test"),
            openTelemetryExport = OpenTelemetryExport.LOG,
            runners =
                mapOf(
                    "workers" to RunnerConfig.External(token = RUNNER_TOKEN),
                    "others" to RunnerConfig.External(token = OTHER_RUNNER_TOKEN),
                ),
        )
    }

    private companion object {
        const val ADMIN = "ops"
        const val ADMIN_TOKEN = "canary-admin-token-aaaaaaaaaaaaaaaaa"
        const val RUNNER_TOKEN = "canary-runner-domain-token-aaaaaaaaaaaaaaaaaaa"
        const val OTHER_RUNNER_TOKEN = "canary-other-runner-domain-token-aaaaaaaaaaaa"
        const val CANARY_AGENT = "canary-agent"
        const val FAILING_AGENT = "canary-fail-agent"
        const val SYSENV_KEY = "CANARY_TOKEN"
        const val TAG_KEY = "tagged"
        const val PROCESS_SENTINEL = "canary-sweep-question"
        const val AGENT_SENTINEL = "canary-sweep-agent"

        /** The JUL logger `LoggingSpanExporter` writes each exported batch to. */
        const val LOGGING_EXPORTER_LOGGER = "io.opentelemetry.exporter.logging.LoggingSpanExporter"

        /** The failing run's start body: one declared secret input, the same one the canary agent takes. */
        const val FAILING_START_BODY = """{"canary":"{canary}"}"""
        val PLACEHOLDER = Regex("""\{[A-Za-z.]+}""")
    }
}
