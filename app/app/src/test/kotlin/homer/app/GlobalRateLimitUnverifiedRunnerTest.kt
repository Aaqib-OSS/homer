package homer.app

import homer.app.auth.SessionLimitVerifier
import homer.app.fixtures.PersistenceTestSupport
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.LangfuseConfig
import homer.app.models.OpenTelemetryExport
import homer.app.models.PasswordUserConfig
import homer.app.models.RateLimitConfig
import homer.app.models.RunnerConfig
import homer.app.models.Server
import homer.app.models.TokenConfig
import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.ascii
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A runner-protocol request whose domain token does not verify is charged to one aggregate unverified-runner bucket,
 * never to the global bucket operator requests ride; the same holds for an operator or callback credential that does
 * not verify (ADR-0014). Each test asserts a denial path (ADR-0047 rule 8).
 */
@ExtendWith(ResetDrainingExtension::class)
class GlobalRateLimitUnverifiedRunnerTest {
    @TempDir
    lateinit var agentsDir: File

    @TempDir
    lateinit var workspaceDir: File

    private fun config(globalLimit: Int) =
        AppConfig(
            server =
                Server(
                    apiAuth = AuthConfig.Bearer(tokens = mapOf("operator" to TokenConfig(token = OPERATOR_TOKEN, role = "admin"))),
                    rateLimit = RateLimitConfig(limit = globalLimit, refillPeriod = 60),
                ),
            agentsSearchPath = agentsDir.absolutePath,
            workspaceRootPath = workspaceDir.absolutePath,
            databasePath = File(workspaceDir, "homer.db").absolutePath,
            langfuse = LangfuseConfig(serverUrl = "http://localhost:9", publicKey = "pk-test", secretKey = "sk-test"),
            openTelemetryExport = OpenTelemetryExport.LOG,
            runners = mapOf("workers" to RunnerConfig.External(token = WORKERS_TOKEN)),
        )

    private suspend fun ApplicationTestBuilder.register(token: String?): HttpResponse =
        client.post("/api/v1/runner/register") {
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            contentType(ContentType.Application.Json)
            setBody("""{"name":"host-1","concurrency":1}""")
        }

    private suspend fun ApplicationTestBuilder.operatorHeartbeat(): HttpResponse =
        client.get("/api/v1/heartbeat") { header(HttpHeaders.Authorization, "Bearer $OPERATOR_TOKEN") }

    @Test
    fun `an invalid runner token flood is shed on its own bucket and never 429s an operator request (CWE-770, CWE-799)`() =
        testApplication {
            application { configureServer(config(globalLimit = 3)) }

            // The flood is refused by the route while its bucket lasts, then shed with 429.
            repeat(2) { assertEquals(HttpStatusCode.Unauthorized, register(null).status) }
            assertEquals(HttpStatusCode.Unauthorized, register("not-the-workers-token-0123456789ab").status)
            assertEquals(HttpStatusCode.TooManyRequests, register("not-the-workers-token-0123456789ab").status)
            assertEquals(HttpStatusCode.TooManyRequests, register(null).status, "unverified runner traffic must stay bounded")

            // The operators' global bucket is untouched: all three of its requests are served.
            repeat(3) {
                val heartbeat = operatorHeartbeat()
                assertEquals(HttpStatusCode.OK, heartbeat.status, heartbeat.bodyAsText())
            }
            // A valid domain token still registers from its own domain's bucket.
            assertEquals(HttpStatusCode.Created, register(WORKERS_TOKEN).status)
        }

    @Test
    fun `a drained global bucket leaves an unverified runner request refused 401, not let through`() =
        testApplication {
            application { configureServer(config(globalLimit = 1)) }

            assertEquals(HttpStatusCode.OK, operatorHeartbeat().status)
            assertEquals(HttpStatusCode.TooManyRequests, operatorHeartbeat().status)

            assertEquals(HttpStatusCode.Unauthorized, register("not-the-workers-token-0123456789ab").status)
        }

    @Test
    fun `no runner token or path can name a limiter key outside the bounded set`() =
        runTest {
            val domains = listOf(RunnerDomainToken("workers", WORKERS_TOKEN))
            val bounded =
                setOf(PROBE_LIMIT_KEY, LOGIN_LIMIT_KEY, GLOBAL_LIMIT_KEY, RUNNER_UNVERIFIED_LIMIT_KEY, RunnerDomainLimitKey("workers"))
            val prefixes = Arb.element("/api/v1/runner/", "/api/v1/", "/", "/api/v1/runnerx/", "/api/v1/auth/")
            val text = Arb.string(0..48, Codepoint.ascii())
            val methods = Arb.element(HttpMethod.Get, HttpMethod.Post, HttpMethod.Put)
            checkAll(prefixes, text, text.orNull(), methods) { prefix, rest, token, method ->
                val key = globalRateLimitKey(method, prefix + rest, token, domains, loginMounted = true)
                assertTrue(key in bounded, "key $key for $prefix$rest is outside the bounded set")
                if (prefix == "/api/v1/runner/" && token != WORKERS_TOKEN) assertEquals(RUNNER_UNVERIFIED_LIMIT_KEY, key)
            }
        }

    @Test
    fun `a flood of unverifiable credentials is shed on the shared bucket while a verified principal is served`() =
        testApplication {
            application { configureServer(config(globalLimit = 3)) }

            // Three unverifiable requests — no token, a wrong operator bearer, a wrong callback token — spend the
            // shared bucket; the fourth is shed.
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/heartbeat").status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/agents") { header(HttpHeaders.Authorization, "Bearer not-an-operator-token-0123456") }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/callback/whoami") { header(HomerHeaders.CALLBACK_TOKEN, "not-a-callback-token") }.status,
            )
            assertEquals(
                HttpStatusCode.TooManyRequests,
                client.get("/api/v1/callback/whoami") { header(HomerHeaders.CALLBACK_TOKEN, "not-a-callback-token") }.status,
                "an unverifiable callback token must stay bounded by the shared bucket",
            )

            // The verified principal's own bucket is untouched, and so is its runner domain's.
            repeat(3) {
                val heartbeat = operatorHeartbeat()
                assertEquals(HttpStatusCode.OK, heartbeat.status, heartbeat.bodyAsText())
            }
            assertEquals(HttpStatusCode.Created, register(WORKERS_TOKEN).status)
        }

    @Test
    fun `a token that is a prefix or a near-miss of a configured token never keys to that principal`() {
        fun key(token: String?) =
            globalRateLimitKey(
                HttpMethod.Get,
                "/api/v1/heartbeat",
                token,
                emptyList(),
                loginMounted = false,
                GlobalLimitCredentials(bearerToken = token, principals = listOf(PrincipalToken("operator", OPERATOR_TOKEN))),
            )

        assertEquals(PrincipalLimitKey("operator"), key(OPERATOR_TOKEN))
        // Denial paths: only the exact token keys the principal's bucket.
        assertEquals(GLOBAL_LIMIT_KEY, key(OPERATOR_TOKEN.dropLast(1)))
        assertEquals(GLOBAL_LIMIT_KEY, key(OPERATOR_TOKEN.drop(1)))
        assertEquals(GLOBAL_LIMIT_KEY, key(OPERATOR_TOKEN + "x"))
        assertEquals(GLOBAL_LIMIT_KEY, key(OPERATOR_TOKEN.uppercase()))
        assertEquals(GLOBAL_LIMIT_KEY, key("operator"))
        assertEquals(GLOBAL_LIMIT_KEY, key(""))
        assertEquals(GLOBAL_LIMIT_KEY, key(null))
    }

    @Test
    fun `no presented credential can name a limiter key outside the configured and live set`() =
        runTest {
            val live = mapOf(LIVE_CALLBACK_TOKEN to 7)
            val sessionLimit = SessionLimitVerifier(password)
            val bounded =
                setOf(
                    PROBE_LIMIT_KEY,
                    LOGIN_LIMIT_KEY,
                    GLOBAL_LIMIT_KEY,
                    RUNNER_UNVERIFIED_LIMIT_KEY,
                    PrincipalLimitKey("operator"),
                    PrincipalLimitKey("session:alice"),
                    RunLimitKey(7),
                )
            val paths = Arb.element("/api/v1/heartbeat", "/api/v1/agents", "/api/v1/callback/whoami", "/api/v1/runner/register")
            val text = Arb.string(0..64, Codepoint.ascii())
            checkAll(paths, text, text.orNull(), text.orNull(), text.orNull()) { path, bearer, callback, cookie, runnerToken ->
                val key =
                    globalRateLimitKey(
                        HttpMethod.Get,
                        path,
                        runnerToken,
                        emptyList(),
                        loginMounted = true,
                        GlobalLimitCredentials(
                            bearerToken = bearer,
                            callbackToken = callback,
                            sessionCookie = cookie,
                            principals = listOf(PrincipalToken("operator", OPERATOR_TOKEN)),
                            sessionLimit = sessionLimit,
                            callbackProcess = { live[it] },
                        ),
                    )
                assertTrue(key in bounded, "key $key for $path is outside the bounded set")
            }
        }

    @Test
    fun `a run's callback token stops naming its own bucket once the run is gone`() =
        runTest {
            val service = PersistenceTestSupport.questionsService()
            val token = service.registerProcess(7, "agent-a")
            val credentials = GlobalLimitCredentials(callbackToken = token, callbackProcess = service::resolveToken)

            fun key() = globalRateLimitKey(HttpMethod.Get, "/api/v1/callback/whoami", null, emptyList(), loginMounted = false, credentials)

            assertEquals(RunLimitKey(7), key())
            service.removeForProcess(7)
            assertEquals(GLOBAL_LIMIT_KEY, key(), "an evicted run's token must not keep a bucket of its own")
        }

    @Test
    fun `no limiter key renders a credential`() {
        val credentials = listOf(WORKERS_TOKEN, OPERATOR_TOKEN, LIVE_CALLBACK_TOKEN)
        val keys =
            listOf(
                RunnerDomainLimitKey("workers"),
                PrincipalLimitKey("operator"),
                RunLimitKey(7),
                PROBE_LIMIT_KEY,
                LOGIN_LIMIT_KEY,
                GLOBAL_LIMIT_KEY,
                RUNNER_UNVERIFIED_LIMIT_KEY,
            )
        keys.forEach { key ->
            credentials.forEach { credential ->
                assertFalse(key.toString().contains(credential), "$key renders a credential (Ktor logs keys at trace)")
            }
        }
    }

    private val password =
        AuthConfig.Password(
            users = mapOf("alice" to PasswordUserConfig(passwordHash = "irrelevant")),
            sessionSecret = "secret-key-v1-aaaaaaaaaaaaaaaaaa",
            cookieSecure = false,
        )

    private companion object {
        const val WORKERS_TOKEN = "workers-token-0123456789abcdef01"
        const val OPERATOR_TOKEN = "operator-token-0123456789abcdef0"
        const val LIVE_CALLBACK_TOKEN = "live-callback-token-0123456789ab"
    }
}
