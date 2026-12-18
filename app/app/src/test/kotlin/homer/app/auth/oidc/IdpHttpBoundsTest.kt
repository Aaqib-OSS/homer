package homer.app.auth.oidc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import homer.app.models.OidcClaimsSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

class IdpHttpBoundsTest {
    private val server = MockWebServer()
    private val scopes = mutableListOf<CoroutineScope>()

    @BeforeEach
    fun start() = server.start()

    @AfterEach
    fun stop() {
        scopes.forEach { it.cancel() }
        scopes.clear()
        server.close()
    }

    @Test
    fun `17th concurrent IdP call is busy while 16 are in flight`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 3_000)
            OidcTestSupport.awaitReady(client)
            val before = server.requestCount
            repeat(16) { server.enqueue(stall()) }
            val jobs =
                (1..16).map {
                    async(Dispatchers.Default) {
                        runCatching { client.exchangeCode("code", VERIFIER, "nonce") }
                    }
                }
            OidcTestSupport.awaitCondition { server.requestCount >= before + 16 }
            val started = System.nanoTime()
            val failure = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertIs<OidcFailure.Busy>(failure)
            assertTrue(elapsedMs < 250, "busy call should not wait, took $elapsedMs ms")
            assertEquals(before + 16, server.requestCount)
            jobs.awaitAll().forEach { result -> assertIs<OidcFailure.Unavailable>(result.exceptionOrNull()) }
            server.enqueue(respond(400, """{"error":"invalid_grant"}"""))
            assertIs<OidcFailure.Rejected>(expectFailure { client.exchangeCode("code", VERIFIER, "nonce") })
        }

    @Test
    fun `revoke is skipped without a permit and sends no request`() =
        runBlocking<Unit> {
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.target.contains(".well-known")) {
                            respond(200, metadata(revocation = true))
                        } else {
                            stall()
                        }
                }
            val client = launchClient(server, httpTimeoutMs = 10_000)
            OidcTestSupport.awaitReady(client, timeoutMs = 15_000)
            val before = server.requestCount
            val jobs =
                (1..16).map {
                    async(Dispatchers.Default) {
                        runCatching { client.exchangeCode("code", VERIFIER, "nonce") }
                    }
                }
            OidcTestSupport.awaitCondition { server.requestCount >= before + 16 }
            client.revoke("refresh-token")
            Thread.sleep(100)
            assertEquals(before + 16, server.requestCount)
            jobs.forEach { it.cancel() }
            jobs.forEach { job -> runCatching { job.await() } }
        }

    @Test
    fun `a revocation beyond the revocation cap sends no request and a finished one frees its permit`() =
        runBlocking<Unit> {
            val gated = GatedRevocationDispatcher(server.url("/issuer").toString().trimEnd('/'))
            server.dispatcher = gated
            val client = launchClient(server, httpTimeoutMs = 10_000)
            OidcTestSupport.awaitReady(client)
            val held = (1..MAX_CONCURRENT_REVOCATIONS).map { "held-$it" }
            val jobs = held.map { token -> async(Dispatchers.Default) { client.revoke(token) } }
            gated.awaitRevocations(MAX_CONCURRENT_REVOCATIONS)
            client.revoke("over-cap")
            gated.release()
            jobs.awaitAll()
            client.revoke("after-release")
            assertEquals((held + "after-release").toSet(), gated.revokedTokens.toSet())
        }

    @Test
    fun `stalled IdP times out as unavailable and releases the permit`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 100)
            OidcTestSupport.awaitReady(client)
            repeat(17) { server.enqueue(stall()) }
            repeat(17) {
                val failure = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
                assertIs<OidcFailure.Unavailable>(failure)
                assertEquals("IdP timeout", failure.message)
            }
        }

    @Test
    fun `response larger than one MiB is refused`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 2_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(200, "x".repeat((1024 * 1024) + 1)))
            val failure = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
            assertIs<OidcFailure.Unavailable>(failure)
            assertEquals("IdP response too large", failure.message)
        }

    @Test
    fun `server error and connection failure are unavailable`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(500, "oops"))
            val serverError = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
            assertIs<OidcFailure.Unavailable>(serverError)
            assertEquals("IdP HTTP error", serverError.message)

            val local = MockWebServer()
            local.start()
            try {
                local.enqueue(respond(200, metadata(issuer = local.url("/issuer").toString().trimEnd('/'))))
                val localClient = launchClient(local, httpTimeoutMs = 1_000)
                OidcTestSupport.awaitReady(localClient)
                local.close()
                val connectionFailure = expectFailure { localClient.exchangeCode("code", VERIFIER, "nonce") }
                assertIs<OidcFailure.Unavailable>(connectionFailure)
            } finally {
                local.close()
            }
        }

    @Test
    fun `invalid_grant and malformed token response are rejected`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(400, """{"error":"invalid_grant"}"""))
            val invalidGrant = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
            assertIs<OidcFailure.Rejected>(invalidGrant)
            assertEquals("invalid_grant", invalidGrant.message)
            server.enqueue(respond(400, """{"error":"invalid_request"}"""))
            val otherError = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
            assertIs<OidcFailure.Rejected>(otherError)
            assertEquals("token request rejected", otherError.message)
            server.enqueue(respond(200, "not a token response"))
            val malformed = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
            assertIs<OidcFailure.Rejected>(malformed)
            assertEquals("invalid token response", malformed.message)
        }

    @Test
    fun `redirect response is not followed and is rejected`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            val before = server.requestCount
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(302)
                    .addHeader("Location", server.url("/elsewhere").toString())
                    .build(),
            )
            val failure = expectFailure { client.exchangeCode("code", VERIFIER, "nonce") }
            assertIs<OidcFailure.Rejected>(failure)
            assertTrue(server.requestCount == before + 1, "redirect must not be followed")
        }

    @Test
    fun `refresh without ID token falls back to userinfo`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata(userInfo = true)))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(200, """{"access_token":"access-1","token_type":"Bearer","refresh_token":"new-refresh"}"""))
            server.enqueue(respond(200, """{"sub":"user-1","groups":["admins"]}"""))
            val result = client.refresh("old-refresh", "user-1")
            assertEquals("user-1", result.sub)
            assertEquals(listOf("admins"), result.claims["groups"])
            assertEquals("new-refresh", result.refreshToken)
        }

    @Test
    fun `refresh without ID token keeps old refresh token when IdP omits one`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata(userInfo = true)))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(200, """{"access_token":"access-1","token_type":"Bearer"}"""))
            server.enqueue(respond(200, """{"sub":"user-1"}"""))
            val result = client.refresh("old-refresh", "user-1")
            assertEquals("old-refresh", result.refreshToken)
        }

    @Test
    fun `refresh without ID token rejects mismatched userinfo subject`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata(userInfo = true)))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(200, """{"access_token":"access-1","token_type":"Bearer"}"""))
            server.enqueue(respond(200, """{"sub":"someone-else"}"""))
            val failure = expectFailure { client.refresh("old-refresh", "user-1") }
            assertIs<OidcFailure.Rejected>(failure)
            assertEquals("subject mismatch", failure.message)
        }

    @Test
    fun `refresh without ID token and without userinfo endpoint is rejected`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(200, """{"access_token":"access-1","token_type":"Bearer"}"""))
            val failure = expectFailure { client.refresh("old-refresh", "user-1") }
            assertIs<OidcFailure.Rejected>(failure)
            assertEquals("userinfo endpoint missing", failure.message)
        }

    @Test
    fun `userinfo failure maps to unavailable or rejected`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata(userInfo = true)))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(200, """{"access_token":"access-1","token_type":"Bearer"}"""))
            server.enqueue(respond(500, "error"))
            assertIs<OidcFailure.Unavailable>(expectFailure { client.refresh("old-refresh", "user-1") })
            server.enqueue(respond(200, """{"access_token":"access-1","token_type":"Bearer"}"""))
            server.enqueue(respond(401, """{"error":"invalid_token"}"""))
            assertIs<OidcFailure.Rejected>(expectFailure { client.refresh("old-refresh", "user-1") })
            server.enqueue(respond(200, """{"access_token":"access-1","token_type":"Bearer"}"""))
            server.enqueue(respond(200, "not-json"))
            assertIs<OidcFailure.Rejected>(expectFailure { client.refresh("old-refresh", "user-1") })
        }

    @Test
    fun `revoke is a no-op without endpoint and never throws`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            val before = server.requestCount
            client.revoke("refresh-token")
            client.revoke("")
            Thread.sleep(100)
            assertEquals(before, server.requestCount)
        }

    @Test
    fun `a non-200 revocation warns with its status and never the token`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata(revocation = true)))
            val client = launchClient(server, httpTimeoutMs = 1_000)
            OidcTestSupport.awaitReady(client)
            server.enqueue(respond(500, "server error"))
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            val logger = oidcClientLogger as LogbackLogger
            logger.addAppender(appender)
            try {
                client.revoke(REVOKED_TOKEN)
            } finally {
                logger.detachAppender(appender)
            }
            val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            assertTrue(warnings.any { it.contains("revocation answered HTTP 500") }, warnings.toString())
            assertTrue(appender.list.none { it.formattedMessage.contains(REVOKED_TOKEN) }, "log leaked the refresh token")
        }

    @Test
    fun `sender rejects unsupported method and URL scheme`() =
        runBlocking<Unit> {
            val sender = IdpHttpSender(200)
            assertFailsWith<IdpUnavailableException> {
                sender.sendSuspend(HTTPRequest(HTTPRequest.Method.PUT, URI.create("http://localhost/x")))
            }
            assertFailsWith<IdpUnavailableException> {
                sender.sendSuspend(HTTPRequest(HTTPRequest.Method.GET, URI.create("ftp://localhost/x")))
            }
        }

    @Test
    fun `a caller's own timeout propagates instead of becoming an IdP timeout`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 5_000)
            OidcTestSupport.awaitReady(client)
            val sender = IdpHttpSender(5_000)
            try {
                server.enqueue(stall())
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(100) {
                        sender.sendSuspend(HTTPRequest(HTTPRequest.Method.GET, URI.create(server.url("/jwks").toString())))
                    }
                }
            } finally {
                sender.close()
            }
            client.close()
        }

    @Test
    fun `closing a sender fails every later call and a second close is a no-op`() =
        runBlocking<Unit> {
            val sender = IdpHttpSender(1_000)
            server.enqueue(respond(200, metadata()))
            val served =
                sender.sendSuspend(HTTPRequest(HTTPRequest.Method.GET, URI.create(server.url("/jwks").toString())))
            assertEquals(HTTPResponse.SC_OK, served.statusCode)
            sender.close()
            server.enqueue(respond(200, metadata()))
            val failure =
                runCatching {
                    sender.sendSuspend(HTTPRequest(HTTPRequest.Method.GET, URI.create(server.url("/jwks").toString())))
                }
            assertNotNull(failure.exceptionOrNull(), "a call on a closed sender must fail")
            sender.close()
        }

    @Test
    fun `cancelling a caller in flight rethrows the cancellation instead of mapping it`() =
        runBlocking<Unit> {
            server.enqueue(respond(200, metadata()))
            val client = launchClient(server, httpTimeoutMs = 5_000)
            OidcTestSupport.awaitReady(client)
            val sender = IdpHttpSender(5_000)
            server.enqueue(stall())
            var caught: Throwable? = null
            val job =
                launch(Dispatchers.Default) {
                    caught =
                        try {
                            sender.sendSuspend(HTTPRequest(HTTPRequest.Method.GET, URI.create(server.url("/jwks").toString())))
                            null
                        } catch (e: Throwable) {
                            e
                        }
                }
            OidcTestSupport.awaitCondition { server.requestCount >= 2 }
            job.cancelAndJoin()
            assertIs<CancellationException>(caught)
            client.close()
        }

    private fun launchClient(
        server: MockWebServer,
        httpTimeoutMs: Int,
    ): OidcProviderClient {
        val issuer = server.url("/issuer").toString().trimEnd('/')
        val settings =
            OidcClientSettings(
                issuer = issuer,
                clientId = CLIENT_ID,
                clientSecret = CLIENT_SECRET,
                redirectUri = "http://localhost/callback",
                scopes = listOf("openid"),
                authParams = emptyMap(),
                claimsFrom = OidcClaimsSource.ID_TOKEN,
                allowInsecureHttp = true,
            )
        val client = OidcProviderClient(settings, httpTimeoutMs = httpTimeoutMs)
        client.timing = OidcClientTiming(rediscoveryIntervalMs = 60_000, retryInitialMs = 20, retryMaxMs = 50, jwksRateLimitMs = 60_000)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope
        client.start(scope)
        return client
    }

    private fun metadata(
        issuer: String = server.url("/issuer").toString().trimEnd('/'),
        userInfo: Boolean = false,
        revocation: Boolean = false,
    ): String =
        OidcTestSupport.metadataJson(
            issuer = issuer,
            userInfoEndpoint = if (userInfo) "$issuer/userinfo" else null,
            revocationEndpoint = if (revocation) "$issuer/revoke" else null,
        )

    private fun respond(
        code: Int,
        body: String,
    ): MockResponse =
        MockResponse
            .Builder()
            .code(code)
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build()

    private fun stall(): MockResponse = MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()

    private suspend fun expectFailure(block: suspend () -> Unit): OidcFailure =
        try {
            block()
            throw AssertionError("expected OidcFailure")
        } catch (e: OidcFailure) {
            e
        }

    private companion object {
        const val CLIENT_ID = "homer-client"
        const val CLIENT_SECRET = "client-secret"
        const val VERIFIER = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG"
        const val REVOKED_TOKEN = "revoked-refresh-token-value"
    }
}
