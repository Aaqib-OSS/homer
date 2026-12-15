package homer.app.auth.oidc

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.oauth2.sdk.TokenRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.OAuth2Config
import no.nav.security.mock.oauth2.http.MockWebServerWrapper
import no.nav.security.mock.oauth2.http.get
import no.nav.security.mock.oauth2.http.json
import no.nav.security.mock.oauth2.http.routes
import no.nav.security.mock.oauth2.token.DefaultOAuth2TokenCallback
import no.nav.security.mock.oauth2.token.OAuth2TokenCallback
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Level as LogbackLevel
import ch.qos.logback.classic.Logger as LogbackLogger
import java.net.http.HttpClient as JavaHttpClient
import java.net.http.HttpRequest as JavaHttpRequest
import java.net.http.HttpResponse as JavaHttpResponse

class OidcProviderClientTest {
    private lateinit var server: MockOAuth2Server
    private val clientScopes = mutableListOf<CoroutineScope>()
    private val http: JavaHttpClient = JavaHttpClient.newBuilder().followRedirects(JavaHttpClient.Redirect.NEVER).build()

    @BeforeEach
    fun startServer() {
        server = MockOAuth2Server(OAuth2Config(rotateRefreshToken = true))
        server.start()
    }

    @AfterEach
    fun stopServer() {
        clientScopes.forEach { it.cancel() }
        clientScopes.clear()
        server.shutdown()
    }

    @Test
    fun `code exchange returns subject claims and refresh token`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID), claims = mapOf("groups" to listOf("admins")))
        val client = startClient()
        val result = exchange(client)
        assertEquals("user-1", result.sub)
        assertEquals(listOf("admins"), result.claims["groups"])
        assertNotNull(result.refreshToken)
    }

    @Test
    fun `wrong nonce is rejected`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID))
        val client = startClient()
        val verifier = VERIFIER
        val uri = client.authorizationUri("state-1", "auth-nonce", verifier)
        val code = authorizationCode(uri, "state-1")
        val failure = runBlocking { expectFailure { client.exchangeCode(code, verifier, "expected-nonce") } }
        assertIs<OidcFailure.Rejected>(failure)
    }

    @Test
    fun `wrong audience is rejected`() {
        server.enqueueCallback(callbackWithClaims(audience = listOf("another-client")))
        val client = startClient()
        assertIs<OidcFailure.Rejected>(exchangeFailure(client))
    }

    @Test
    fun `wrong azp is rejected`() {
        val base = DefaultOAuth2TokenCallback(issuerId = ISSUER_ID, subject = "user-1", audience = listOf(CLIENT_ID))
        val callback =
            object : OAuth2TokenCallback by base {
                override fun addClaims(tokenRequest: TokenRequest): Map<String, Any> =
                    base.addClaims(tokenRequest) + ("azp" to "another-client")
            }
        server.enqueueCallback(callback)
        val client = startClient()
        assertIs<OidcFailure.Rejected>(exchangeFailure(client))
    }

    @Test
    fun `missing azp with multiple audiences is rejected`() {
        server.enqueueCallback(callbackWithClaims(audience = listOf(CLIENT_ID, "other"), azp = null))
        val client = startClient()
        assertIs<OidcFailure.Rejected>(exchangeFailure(client))
    }

    @Test
    fun `expired id token is rejected`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID), expiry = -120)
        val client = startClient()
        assertIs<OidcFailure.Rejected>(exchangeFailure(client))
    }

    @Test
    fun `bad signature is rejected`() {
        val wrongKey = RSAKeyGenerator(2048).keyID("wrong-key").generate().toPublicJWK()
        val route = routes { get("/$ISSUER_ID/jwks") { json("""{"keys":[${wrongKey.toJSONString()}]}""") } }
        val custom = MockOAuth2Server(OAuth2Config(rotateRefreshToken = true), route)
        custom.start()
        try {
            val issuer = custom.issuerUrl(ISSUER_ID).toString()
            custom.enqueueCallback(DefaultOAuth2TokenCallback(issuerId = ISSUER_ID, subject = "user-1", audience = listOf(CLIENT_ID)))
            val client = startClient(settings(issuer = issuer))
            assertIs<OidcFailure.Rejected>(exchangeFailure(client))
        } finally {
            custom.shutdown()
        }
    }

    @Test
    fun `refresh returns rotated token for same subject`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID))
        val client = startClient()
        val first = exchange(client)
        val refreshToken = assertNotNull(first.refreshToken)
        val refreshed = runBlocking { client.refresh(refreshToken, "user-1") }
        assertEquals("user-1", refreshed.sub)
        val rotated = assertNotNull(refreshed.refreshToken)
        assertNotEquals(refreshToken, rotated)
    }

    @Test
    fun `refresh with different subject is rejected`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID))
        val client = startClient()
        val refreshToken = assertNotNull(exchange(client).refreshToken)
        server.enqueueCallback(DefaultOAuth2TokenCallback(issuerId = ISSUER_ID, subject = "user-2", audience = listOf(CLIENT_ID)))
        val failure = runBlocking { expectFailure { client.refresh(refreshToken, "user-1") } }
        assertIs<OidcFailure.Rejected>(failure)
    }

    @Test
    fun `revoked refresh token is rejected`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID))
        val client = startClient()
        val refreshToken = assertNotNull(exchange(client).refreshToken)
        runBlocking { client.revoke(refreshToken) }
        val failure = runBlocking { expectFailure { client.refresh(refreshToken, "user-1") } }
        assertIs<OidcFailure.Rejected>(failure)
    }

    @Test
    fun `claims can be read from the access token`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID), claims = mapOf("groups" to listOf("staff")))
        val client = startClient(settings(claimsFrom = OidcClaimsSource.ACCESS_TOKEN))
        val result = exchange(client)
        assertEquals("user-1", result.sub)
        assertEquals(listOf("staff"), result.claims["groups"])
    }

    @Test
    fun `authorization uri carries protocol parameters and ignores reserved auth params`() {
        val client =
            startClient(
                settings(
                    scopes = listOf("profile", "email"),
                    authParams =
                        mapOf(
                            "state" to "evil-state",
                            "redirect_uri" to "http://evil.example/cb",
                            "code_challenge" to "evil-challenge",
                            "prompt" to "consent",
                            "acr_values" to "loa-2",
                        ),
                ),
            )
        val uri = client.authorizationUri("state-1", "nonce-1", VERIFIER)
        val params = queryParams(uri)
        assertEquals(listOf("code"), params["response_type"])
        assertEquals(listOf("state-1"), params["state"])
        assertEquals(listOf("nonce-1"), params["nonce"])
        assertEquals(listOf(REDIRECT_URI), params["redirect_uri"])
        assertEquals(listOf(OidcTestSupport.codeChallengeS256(VERIFIER)), params["code_challenge"])
        assertEquals(listOf("S256"), params["code_challenge_method"])
        assertEquals(
            setOf("openid", "profile", "email"),
            params
                .getValue("scope")
                .single()
                .split(" ")
                .toSet(),
        )
        assertEquals(listOf("consent"), params["prompt"])
        assertEquals(listOf("loa-2"), params["acr_values"])
    }

    @Test
    fun `invalid authorization inputs are rejected without requests`() {
        val client = startClient()
        assertFailsWith<IllegalArgumentException> { client.authorizationUri("", "nonce", VERIFIER) }
        assertFailsWith<IllegalArgumentException> { client.authorizationUri("state", "n".repeat(1025), VERIFIER) }
        assertFailsWith<IllegalArgumentException> { client.authorizationUri("state", "nonce", "short") }
        assertFailsWith<IllegalArgumentException> { client.authorizationUri("state", "nonce", "a".repeat(129)) }
        assertFailsWith<IllegalArgumentException> { client.authorizationUri("state", "nonce", "bad verifier!") }
    }

    @Test
    fun `invalid code verifier nonce and refresh token are rejected before any HTTP call`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID))
        val client = startClient()
        val wrapper = server.config.httpServer as MockWebServerWrapper
        val before = wrapper.mockWebServer.requestCount
        runBlocking {
            assertIs<OidcFailure.Rejected>(expectFailure { client.exchangeCode("", VERIFIER, "nonce") })
            assertIs<OidcFailure.Rejected>(expectFailure { client.exchangeCode("c".repeat(2049), VERIFIER, "nonce") })
            assertIs<OidcFailure.Rejected>(expectFailure { client.exchangeCode("code", "short", "nonce") })
            assertIs<OidcFailure.Rejected>(expectFailure { client.exchangeCode("code", VERIFIER, "") })
            assertIs<OidcFailure.Rejected>(expectFailure { client.exchangeCode("code", VERIFIER, "n".repeat(1025)) })
            assertIs<OidcFailure.Rejected>(expectFailure { client.refresh("", "user-1") })
            assertIs<OidcFailure.Rejected>(expectFailure { client.refresh("r".repeat(4097), "user-1") })
            assertIs<OidcFailure.Rejected>(expectFailure { client.refresh("refresh", " ") })
        }
        assertEquals(before, wrapper.mockWebServer.requestCount)
    }

    @Test
    fun `toString redacts client secret and refresh token`() {
        val settings = settings()
        val result = OidcTokenResult("user-1", mapOf("sub" to "user-1"), "refresh-secret-value")
        assertFalse(settings.toString().contains(CLIENT_SECRET))
        assertTrue(settings.toString().contains("clientSecret=***"))
        assertFalse(result.toString().contains("refresh-secret-value"))
        assertTrue(result.toString().contains("refreshToken=***"))
    }

    @Test
    fun `logs and failure messages never contain secrets codes verifiers or tokens`() {
        enqueueCallback(subject = "user-1", audience = listOf(CLIENT_ID))
        val client = startClient()
        val verifier = VERIFIER
        val code = authorizationCode(client.authorizationUri("state-1", "nonce-1", verifier), "state-1")
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(OidcProviderClient::class.java) as LogbackLogger
        val level = logger.level
        logger.level = LogbackLevel.TRACE
        logger.addAppender(appender)
        val failure =
            try {
                runBlocking { expectFailure { client.exchangeCode(code, verifier, "wrong-nonce") } }
            } finally {
                logger.detachAppender(appender)
                logger.level = level
            }
        val logs =
            synchronized(appender) {
                appender.list.toList()
            }.joinToString("\n") { "${it.formattedMessage} ${it.throwableProxy?.message.orEmpty()}" }
        val message = failure.message.orEmpty()
        listOf(CLIENT_SECRET, code, verifier).forEach { secret ->
            assertFalse(logs.contains(secret), "log leaked value")
            assertFalse(message.contains(secret), "error message leaked value")
        }
        val wrapper = server.config.httpServer as MockWebServerWrapper
        val requests = mutableListOf<String>()
        while (true) {
            val request = wrapper.mockWebServer.takeRequest(100, TimeUnit.MILLISECONDS) ?: break
            requests += request.toString()
            requests += request.headers["Authorization"].orEmpty()
        }
        requests.forEach { assertFalse(it.contains(CLIENT_SECRET), "client secret leaked outside Basic auth") }
        assertFalse(requests.none { it.contains("/token") }, "expected a token request")
    }

    private suspend fun expectFailure(block: suspend () -> Unit): OidcFailure =
        try {
            block()
            throw AssertionError("expected OidcFailure")
        } catch (e: OidcFailure) {
            e
        }

    private fun callbackWithClaims(
        subject: String = "user-1",
        audience: List<String>? = null,
        azp: String? = AZP_DEFAULT,
    ): OAuth2TokenCallback {
        val base = DefaultOAuth2TokenCallback(issuerId = ISSUER_ID, subject = subject, audience = listOf(CLIENT_ID))
        return object : OAuth2TokenCallback by base {
            override fun addClaims(tokenRequest: TokenRequest): Map<String, Any> {
                val claims = base.addClaims(tokenRequest).toMutableMap()
                if (audience != null) claims["aud"] = audience
                if (azp == null) {
                    claims.remove("azp")
                } else if (azp != AZP_DEFAULT) {
                    claims["azp"] = azp
                }
                return claims
            }
        }
    }

    private fun enqueueCallback(
        subject: String,
        audience: List<String>,
        claims: Map<String, Any> = emptyMap(),
        expiry: Long = 3600,
    ) {
        server.enqueueCallback(
            DefaultOAuth2TokenCallback(
                issuerId = ISSUER_ID,
                subject = subject,
                audience = audience,
                claims = claims,
                expiry = expiry,
            ),
        )
    }

    private fun startClient(settings: OidcClientSettings = settings()): OidcProviderClient {
        val client = OidcProviderClient(settings, httpTimeoutMs = 2_000)
        client.timing = OidcClientTiming(rediscoveryIntervalMs = 60_000, retryInitialMs = 20, retryMaxMs = 50, jwksRateLimitMs = 60_000)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        clientScopes += scope
        client.start(scope)
        runBlocking { OidcTestSupport.awaitReady(client) }
        return client
    }

    private fun settings(
        issuer: String = server.issuerUrl(ISSUER_ID).toString(),
        claimsFrom: OidcClaimsSource = OidcClaimsSource.ID_TOKEN,
        scopes: List<String> = listOf("openid", "profile"),
        authParams: Map<String, String> = emptyMap(),
    ): OidcClientSettings =
        OidcClientSettings(
            issuer = issuer,
            clientId = CLIENT_ID,
            clientSecret = CLIENT_SECRET,
            redirectUri = REDIRECT_URI,
            scopes = scopes,
            authParams = authParams,
            claimsFrom = claimsFrom,
        )

    private fun exchange(client: OidcProviderClient): OidcTokenResult {
        val uri = client.authorizationUri("state-1", "nonce-1", VERIFIER)
        val code = authorizationCode(uri, "state-1")
        return runBlocking { client.exchangeCode(code, VERIFIER, "nonce-1") }
    }

    private fun exchangeFailure(client: OidcProviderClient): OidcFailure {
        val uri = client.authorizationUri("state-1", "nonce-1", VERIFIER)
        val code = authorizationCode(uri, "state-1")
        return runBlocking { expectFailure { client.exchangeCode(code, VERIFIER, "nonce-1") } }
    }

    private fun authorizationCode(
        uri: URI,
        expectedState: String,
    ): String {
        val request = JavaHttpRequest.newBuilder(uri).GET().build()
        val response = http.send(request, JavaHttpResponse.BodyHandlers.ofString())
        assertEquals(302, response.statusCode())
        val location = response.headers().firstValue("location").orElseThrow()
        val params = queryParams(URI.create(location))
        assertEquals(listOf(expectedState), params["state"])
        return params.getValue("code").single()
    }

    private fun queryParams(uri: URI): Map<String, List<String>> =
        uri.rawQuery
            .orEmpty()
            .split("&")
            .filter { it.isNotEmpty() }
            .map { part ->
                val index = part.indexOf('=')
                val name = URLDecoder.decode(part.substring(0, index), StandardCharsets.UTF_8)
                val value = URLDecoder.decode(part.substring(index + 1), StandardCharsets.UTF_8)
                name to value
            }.groupBy({ it.first }, { it.second })

    private companion object {
        const val ISSUER_ID = "test-issuer"
        const val CLIENT_ID = "homer-client"
        const val CLIENT_SECRET = "client-secret-xyz"
        const val REDIRECT_URI = "http://localhost/callback"
        const val VERIFIER = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG"
        const val AZP_DEFAULT = "default"
    }
}
