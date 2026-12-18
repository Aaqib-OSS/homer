package homer.app.auth.oidc

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.models.OidcClaimsSource
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import ch.qos.logback.classic.Level as LogbackLevel
import ch.qos.logback.classic.Logger as LogbackLogger

class OidcDiscoveryTest {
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
    fun `calls before discovery are unavailable`() {
        val client = OidcProviderClient(settings(), httpTimeoutMs = 500)
        assertFailsWithUnavailable { client.authorizationUri("state", "nonce", VERIFIER) }
        runBlocking {
            assertIs<OidcFailure.Unavailable>(expectFailure { client.exchangeCode("code", VERIFIER, "nonce") })
            assertIs<OidcFailure.Unavailable>(expectFailure { client.refresh("refresh", "user-1") })
            client.revoke("refresh")
        }
        assertFalse(client.ready)
    }

    @Test
    fun `discovery retries until the IdP comes up`() {
        server.enqueue(respond(503, ""))
        server.enqueue(respond(200, metadata()))
        val client = startClient(OidcClientTiming(retryInitialMs = 20, retryMaxMs = 50, rediscoveryIntervalMs = 60_000))
        assertTrue(client.ready)
        assertTrue(server.requestCount >= 2)
        assertTrue(client.authorizationUri("state", "nonce", VERIFIER).toString().contains("/authorize"))
    }

    @Test
    fun `mismatched issuer never becomes ready and logs an error`() {
        val mismatch = OidcTestSupport.metadataJson(issuer = issuer(), issuerValue = "http://other.example/issuer")
        server.enqueue(respond(200, mismatch))
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(OidcProviderClient::class.java) as LogbackLogger
        val level = logger.level
        logger.level = LogbackLevel.TRACE
        logger.addAppender(appender)
        try {
            val client = launchClient(OidcClientTiming(retryInitialMs = 10_000, retryMaxMs = 10_000, rediscoveryIntervalMs = 60_000))
            OidcTestSupport.awaitCondition { server.requestCount >= 1 }
            OidcTestSupport.awaitCondition { synchronized(appender) { appender.list.any { it.level == LogbackLevel.ERROR } } }
            assertFalse(client.ready)
            val errors = synchronized(appender) { appender.list.filter { it.level == LogbackLevel.ERROR } }
            assertTrue(errors.any { it.formattedMessage.contains("issuer mismatch") })
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }
    }

    @Test
    fun `failed re-discovery keeps the last good metadata and stays ready`() {
        server.enqueue(respond(200, metadata()))
        server.enqueue(respond(503, ""))
        val timing = OidcClientTiming(retryInitialMs = 20, retryMaxMs = 50, rediscoveryIntervalMs = 50)
        val client = startClient(timing)
        assertTrue(client.ready)
        val before = client.authorizationUri("state", "nonce", VERIFIER)
        OidcTestSupport.awaitCondition { server.requestCount >= 2 }
        Thread.sleep(150)
        assertTrue(client.ready)
        val after = client.authorizationUri("state", "nonce", VERIFIER)
        assertEquals(before.path, after.path)
        assertEquals(before.host, after.host)
    }

    @Test
    fun `non-https cross-origin endpoint never becomes ready`() {
        val metadata =
            OidcTestSupport.metadataJson(
                issuer = issuer(),
                authorizationEndpoint = "http://other.example/authorize",
            )
        server.enqueue(respond(200, metadata))
        val client = launchClient(OidcClientTiming(retryInitialMs = 10_000, retryMaxMs = 10_000, rediscoveryIntervalMs = 60_000))
        OidcTestSupport.awaitCondition { server.requestCount >= 1 }
        Thread.sleep(150)
        assertFalse(client.ready)
    }

    @Test
    fun `metadata without a token endpoint never becomes ready and the retry continues`() {
        server.enqueue(respond(200, OidcTestSupport.metadataJson(issuer = issuer(), tokenEndpoint = null)))
        server.enqueue(respond(200, metadata()))
        val client = startClient(OidcClientTiming(retryInitialMs = 20, retryMaxMs = 50, rediscoveryIntervalMs = 60_000))
        assertTrue(client.ready)
        assertTrue(
            server.requestCount >= 2,
            "an incomplete document must not have become ready: discovery stopped after ${server.requestCount} requests",
        )
    }

    @Test
    fun `cross-origin http userinfo endpoint never becomes ready`() {
        val metadata =
            OidcTestSupport.metadataJson(
                issuer = issuer(),
                userInfoEndpoint = "http://other.example/userinfo",
            )
        server.enqueue(respond(200, metadata))
        val client = launchClient(OidcClientTiming(retryInitialMs = 10_000, retryMaxMs = 10_000, rediscoveryIntervalMs = 60_000))
        OidcTestSupport.awaitCondition { server.requestCount >= 1 }
        Thread.sleep(150)
        assertFalse(client.ready)
    }

    @Test
    fun `cleartext http issuer never becomes ready and sends no request`() {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(OidcProviderClient::class.java) as LogbackLogger
        val level = logger.level
        logger.level = LogbackLevel.TRACE
        logger.addAppender(appender)
        try {
            val client =
                launchClient(
                    OidcClientTiming(retryInitialMs = 10_000, retryMaxMs = 10_000, rediscoveryIntervalMs = 60_000),
                    allowInsecureHttp = false,
                )
            OidcTestSupport.awaitCondition { synchronized(appender) { appender.list.any { it.level == LogbackLevel.ERROR } } }
            assertFalse(client.ready)
            assertEquals(0, server.requestCount)
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }
    }

    @Test
    fun `https endpoints are accepted regardless of origin`() {
        val metadata =
            OidcTestSupport.metadataJson(
                issuer = issuer(),
                authorizationEndpoint = "https://idp.example/authorize",
                tokenEndpoint = "https://idp.example/token",
                jwksUri = "https://idp.example/jwks",
            )
        server.enqueue(respond(200, metadata))
        val client = startClient(OidcClientTiming(retryInitialMs = 20, retryMaxMs = 50, rediscoveryIntervalMs = 60_000))
        assertTrue(client.ready)
        assertTrue(client.authorizationUri("state", "nonce", VERIFIER).toString().startsWith("https://idp.example/authorize"))
    }

    @Test
    fun `closing the client stops the discovery loop`() {
        server.enqueue(respond(200, metadata()))
        val client = startClient(OidcClientTiming(retryInitialMs = 20, retryMaxMs = 50, rediscoveryIntervalMs = 20))
        assertTrue(client.ready)
        assertTrue(client.discoveryRunning)
        client.close()
        // Closing the engine also fails every later request before it reaches the server, so the mock's
        // request count cannot tell a stopped loop from a live one that no longer lands: assert the loop.
        assertFalse(client.discoveryRunning, "a closed client must stop its discovery loop")
        val afterClose = server.requestCount
        Thread.sleep(300)
        assertTrue(
            server.requestCount <= afterClose + 1,
            "a closed client must send no further discovery request, saw ${server.requestCount - afterClose}",
        )
    }

    @Test
    fun `https issuer with the production gate on becomes ready`() {
        val tls = startTlsServer()
        try {
            val issuer = tls.url("/issuer").toString().trimEnd('/')
            tls.enqueue(respond(200, OidcTestSupport.metadataJson(issuer = issuer)))
            val client =
                startClient(
                    OidcClientTiming(retryInitialMs = 20, retryMaxMs = 50, rediscoveryIntervalMs = 60_000),
                    allowInsecureHttp = false,
                    issuer = issuer,
                    tls = true,
                )
            assertTrue(client.ready)
            assertTrue(client.authorizationUri("state", "nonce", VERIFIER).toString().startsWith("https://"))
        } finally {
            tls.close()
        }
    }

    @Test
    fun `https issuer with the production gate on refuses an http endpoint`() {
        val tls = startTlsServer()
        try {
            val issuer = tls.url("/issuer").toString().trimEnd('/')
            tls.enqueue(
                respond(200, OidcTestSupport.metadataJson(issuer = issuer, authorizationEndpoint = "http://other.example/authorize")),
            )
            val client =
                launchClient(
                    OidcClientTiming(retryInitialMs = 10_000, retryMaxMs = 10_000, rediscoveryIntervalMs = 60_000),
                    allowInsecureHttp = false,
                    issuer = issuer,
                    tls = true,
                )
            OidcTestSupport.awaitCondition { tls.requestCount >= 1 }
            Thread.sleep(150)
            assertFalse(client.ready)
        } finally {
            tls.close()
        }
    }

    private fun startTlsServer(): MockWebServer {
        val tls = MockWebServer()
        tls.useHttps(OidcTestSupport.idpTlsContext().socketFactory)
        tls.start()
        return tls
    }

    private fun startClient(
        timing: OidcClientTiming,
        allowInsecureHttp: Boolean = true,
        issuer: String = issuer(),
        tls: Boolean = false,
    ): OidcProviderClient {
        val client = launchClient(timing, allowInsecureHttp, issuer, tls)
        runBlocking { OidcTestSupport.awaitReady(client) }
        return client
    }

    private fun launchClient(
        timing: OidcClientTiming,
        allowInsecureHttp: Boolean = true,
        issuer: String = issuer(),
        tls: Boolean = false,
    ): OidcProviderClient {
        val engine =
            if (tls) {
                CIO.create { https { trustManager = OidcTestSupport.idpTrustManager() } }
            } else {
                CIO.create()
            }
        val client = OidcProviderClient(settings(allowInsecureHttp, issuer), httpTimeoutMs = 5_000, httpClientEngine = engine)
        client.timing = timing
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopes += scope
        client.start(scope)
        return client
    }

    private fun settings(
        allowInsecureHttp: Boolean = true,
        issuer: String = issuer(),
    ): OidcClientSettings =
        OidcClientSettings(
            issuer = issuer,
            clientId = CLIENT_ID,
            clientSecret = "secret",
            redirectUri = "http://localhost/callback",
            scopes = listOf("openid"),
            authParams = emptyMap(),
            claimsFrom = OidcClaimsSource.ID_TOKEN,
            allowInsecureHttp = allowInsecureHttp,
        )

    private fun issuer(): String = server.url("/issuer").toString().trimEnd('/')

    private fun metadata(): String = OidcTestSupport.metadataJson(issuer = issuer())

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

    private fun assertFailsWithUnavailable(block: () -> Unit) {
        val failure = kotlin.runCatching(block).exceptionOrNull()
        assertIs<OidcFailure.Unavailable>(failure)
    }

    private suspend fun expectFailure(block: suspend () -> Unit): OidcFailure =
        try {
            block()
            throw AssertionError("expected OidcFailure")
        } catch (e: OidcFailure) {
            e
        }

    private companion object {
        const val CLIENT_ID = "homer-client"
        const val VERIFIER = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG"
    }
}
