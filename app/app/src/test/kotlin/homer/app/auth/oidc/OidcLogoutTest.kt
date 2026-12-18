package homer.app.auth.oidc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.ResetDrainingExtension
import homer.app.configureServer
import homer.app.models.Action
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.Grant
import homer.app.models.LangfuseConfig
import homer.app.models.OpenTelemetryExport
import homer.app.models.RateLimitConfig
import homer.app.models.SameSiteMode
import homer.app.models.Server
import homer.app.models.TokenConfig
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.setCookie
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.OAuth2Config
import no.nav.security.mock.oauth2.http.MockWebServerWrapper
import no.nav.security.mock.oauth2.token.DefaultOAuth2TokenCallback
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger
import java.net.http.HttpClient as JavaHttpClient
import java.net.http.HttpRequest as JavaHttpRequest
import java.net.http.HttpResponse as JavaHttpResponse

/** `POST /api/v1/auth/logout` with an OIDC session: revocation at the IdP, cookie clearing and the renewal tail. */
@ExtendWith(ResetDrainingExtension::class)
class OidcLogoutTest {
    @TempDir
    lateinit var agentsDir: File

    @TempDir
    lateinit var workspaceDir: File

    private var idpServer: MockOAuth2Server? = null
    private val javaHttp: JavaHttpClient = JavaHttpClient.newBuilder().followRedirects(JavaHttpClient.Redirect.NEVER).build()

    @BeforeEach
    fun seedAgents() {
        val dir = File(agentsDir, "alpha").apply { mkdirs() }
        File(dir, "agent.yaml").writeText("name: alpha\ncommands:\n  - !<cmd>\n    cmd: \"echo hi\"\n")
    }

    @AfterEach
    fun stopIdp() {
        idpServer?.shutdown()
        idpServer = null
    }

    @Test
    fun `logout revokes the refresh token at the IdP and clears the cookie`() =
        testApplication {
            val server = idp()
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(config(), oidc = settings, clock = MutableClock(NOW)) }
            val cookie = sessionCookie(signIn(client, settings), settings)
            val refreshToken = decodeSession(settings, cookie).refreshToken
            drainIdpRequests(server)
            val response = logout(client, settings, cookie)
            assertEquals(HttpStatusCode.NoContent, response.status)
            assertCleared(response, settings)
            assertEquals(listOf(refreshToken), revokedTokens(server, drainIdpRequests(server)))
        }

    @Test
    fun `after logout the old cookie value is refused`() =
        testApplication {
            val server = idp()
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val client = createClient { followRedirects = false }
            val jar = AcceptAllCookiesStorage()
            val browser =
                createClient {
                    followRedirects = false
                    install(HttpCookies) { storage = jar }
                }
            application { configureServer(config(), oidc = settings, clock = clock) }
            val cookie = sessionCookie(signIn(client, settings), settings)
            jar.addCookie(LOCAL_URL, Cookie(settings.cookieName, cookie, path = "/"))
            assertEquals(HttpStatusCode.OK, browser.get("/api/v1/auth/me").status)

            assertEquals(HttpStatusCode.NoContent, browser.post("/api/v1/auth/logout").status)
            assertTrue(jar.get(LOCAL_URL).none { it.name == settings.cookieName && it.value.isNotEmpty() })
            assertEquals(HttpStatusCode.Unauthorized, browser.get("/api/v1/auth/me").status)

            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            val replayed = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$cookie") }
            assertEquals(HttpStatusCode.Unauthorized, replayed.status)
            assertCleared(replayed, settings)
        }

    @Test
    fun `logout with the IdP down still answers 204 and clears the cookie`() =
        testApplication {
            val server = idp()
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(config(), oidc = settings, clock = MutableClock(NOW)) }
            val cookie = sessionCookie(signIn(client, settings), settings)
            val refreshToken = decodeSession(settings, cookie).refreshToken
            server.shutdown()
            idpServer = null
            LogCapture().use { logs ->
                val response = logout(client, settings, cookie)
                assertEquals(HttpStatusCode.NoContent, response.status)
                assertCleared(response, settings)
                val warnings = logs.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                assertTrue(warnings.any { it.contains("revocation failed") }, warnings.toString())
                assertFalse(logs.events.any { it.formattedMessage.contains(refreshToken) }, "log leaked the refresh token")
                assertFalse(logs.events.any { it.formattedMessage.contains(refreshTokenKey(refreshToken)) })
            }
        }

    @Test
    fun `logout is mounted with only oidc settings and no password scheme`() =
        testApplication {
            val settings = settingsFor("http://localhost:1")
            application { configureServer(config(), oidc = settings, clock = MutableClock(NOW)) }
            val response = client.post("/api/v1/auth/logout")
            assertEquals(HttpStatusCode.NoContent, response.status)
            assertCleared(response, settings)
        }

    @Test
    fun `logout revokes a cookie past renewAt without renewing it`() =
        testApplication {
            val server = idp()
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val client = createClient { followRedirects = false }
            application { configureServer(config(), oidc = settings, clock = clock) }
            val cookie = sessionCookie(signIn(client, settings), settings)
            val refreshToken = decodeSession(settings, cookie).refreshToken
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong() + 1)
            drainIdpRequests(server)
            val response = logout(client, settings, cookie)
            assertEquals(HttpStatusCode.NoContent, response.status)
            assertCleared(response, settings)
            val requests = drainIdpRequests(server)
            assertEquals(listOf(refreshToken), revokedTokens(server, requests))
            assertTrue(requests.none { it.path.endsWith("/token") }, "logout must not renew: $requests")
        }

    @Test
    fun `logout revokes a cookie in grace or past sessionExp`() =
        testApplication {
            val server = idp()
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(config(), oidc = settings, clock = MutableClock(NOW)) }
            awaitLoginReady(client)
            val inGrace = payload("grace-refresh", renewAt = NOW_SEC - 10, graceUntil = NOW_SEC + 60, sessionExp = NOW_SEC + 900)
            val expired = payload("expired-refresh", renewAt = NOW_SEC - 1200, graceUntil = null, sessionExp = NOW_SEC - 60)
            drainIdpRequests(server)
            listOf(inGrace, expired).forEach { payload ->
                val response = logout(client, settings, sealSession(settings, payload))
                assertEquals(HttpStatusCode.NoContent, response.status)
                assertCleared(response, settings)
            }
            val requests = drainIdpRequests(server)
            assertEquals(listOf("grace-refresh", "expired-refresh"), revokedTokens(server, requests))
            assertTrue(requests.none { it.path.endsWith("/token") }, "logout must not renew: $requests")
        }

    @Test
    fun `a renewal result cached before logout is not handed out after it`() =
        testApplication {
            val server = idp()
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val client = createClient { followRedirects = false }
            application { configureServer(config(), oidc = settings, clock = clock) }
            val cookie = sessionCookie(signIn(client, settings), settings)
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            val renewed = me(client, settings, cookie)
            assertEquals(HttpStatusCode.OK, renewed.status)
            val rotated = sessionCookie(renewed, settings)
            assertNotEquals(cookie, rotated)
            assertEquals(rotated, sessionCookie(me(client, settings, cookie), settings), "the tail must hand out the kept result")

            assertEquals(HttpStatusCode.NoContent, logout(client, settings, cookie).status)

            val afterLogout = me(client, settings, cookie)
            assertEquals(HttpStatusCode.Unauthorized, afterLogout.status)
            assertCleared(afterLogout, settings)
        }

    private fun idp(): MockOAuth2Server =
        idpServer ?: MockOAuth2Server(OAuth2Config(rotateRefreshToken = true)).also {
            it.start()
            it.enqueueCallback(
                DefaultOAuth2TokenCallback(
                    issuerId = ISSUER_ID,
                    subject = "alice",
                    audience = listOf(CLIENT_ID),
                    claims = mapOf("groups" to listOf("member")),
                    expiry = 3600,
                ),
            )
            idpServer = it
        }

    private fun config(): AppConfig =
        AppConfig(
            server =
                Server(
                    apiAuth =
                        AuthConfig.Bearer(
                            tokens =
                                mapOf(
                                    "operator" to
                                        TokenConfig(
                                            token = "operator-token-value",
                                            grants = listOf(Grant(listOf("alpha"), listOf(Action.READ))),
                                        ),
                                ),
                        ),
                    corsAllowedOrigins = listOf(ALLOWED_ORIGIN),
                    rateLimit = RateLimitConfig(limit = 1000, refillPeriod = 60),
                    perCallerRateLimit = RateLimitConfig(limit = 1000, refillPeriod = 60),
                    loginRateLimit = RateLimitConfig(limit = 1000, refillPeriod = 60),
                ),
            agentsSearchPath = agentsDir.absolutePath,
            workspaceRootPath = workspaceDir.absolutePath,
            databasePath = File(workspaceDir, "homer.db").absolutePath,
            langfuse = LangfuseConfig(serverUrl = "http://localhost:9", publicKey = "pk-test", secretKey = "sk-test"),
            openTelemetryExport = OpenTelemetryExport.LOG,
        )

    private fun liveSettings(server: MockOAuth2Server): OidcSettings = settingsFor(server.issuerUrl(ISSUER_ID).toString())

    private fun settingsFor(issuer: String): OidcSettings =
        OidcSettings(
            issuer = issuer,
            clientId = CLIENT_ID,
            clientSecret = "client-secret-value",
            redirectUri = "http://localhost/api/v1/auth/oidc/callback",
            access = OidcAccessRule("groups", listOf("member")),
            mappings = listOf(OidcMapping("groups", "member", grants = listOf(Grant(listOf("alpha"), listOf(Action.READ))))),
            sessionSecret = "ssssssssssssssssssssssssssssssssssssssss",
            cookieSecure = false,
            cookieSameSite = SameSiteMode.LAX,
            refreshIntervalSec = 600,
            sessionMaxAgeMin = 30,
        )

    private fun codec(settings: OidcSettings): OidcCookieCodec = OidcCookieCodec(settings.sessionSecret, null)

    private fun payload(
        refreshToken: String,
        renewAt: Long,
        graceUntil: Long?,
        sessionExp: Long,
    ): OidcSessionPayload =
        OidcSessionPayload(
            principal = "alice",
            sub = "alice",
            claimValues = mapOf("groups" to setOf("member")),
            refreshToken = refreshToken,
            renewAt = renewAt,
            graceUntil = graceUntil,
            sessionExp = sessionExp,
        )

    private fun sealSession(
        settings: OidcSettings,
        payload: OidcSessionPayload,
    ): String = codec(settings).seal(payload, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)

    private fun decodeSession(
        settings: OidcSettings,
        cookie: String,
    ): OidcSessionPayload = assertNotNull(codec(settings).open(cookie, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))

    private suspend fun logout(
        client: HttpClient,
        settings: OidcSettings,
        cookie: String,
    ): HttpResponse = client.post("/api/v1/auth/logout") { header(HttpHeaders.Cookie, "${settings.cookieName}=$cookie") }

    private suspend fun me(
        client: HttpClient,
        settings: OidcSettings,
        cookie: String,
    ): HttpResponse = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$cookie") }

    private fun assertCleared(
        response: HttpResponse,
        settings: OidcSettings,
    ) {
        val cleared = setCookieNamed(response, settings.cookieName)
        assertEquals("", cleared.value)
        assertEquals(0, cleared.maxAge)
        assertEquals("/", cleared.path)
        assertTrue(cleared.httpOnly)
    }

    private fun sessionCookie(
        response: HttpResponse,
        settings: OidcSettings,
    ): String = setCookieNamed(response, settings.cookieName).value

    private fun setCookieNamed(
        response: HttpResponse,
        name: String,
    ): Cookie = response.setCookie().firstOrNull { it.name == name } ?: error("missing Set-Cookie $name")

    private suspend fun ApplicationTestBuilder.awaitLoginReady(client: HttpClient): HttpResponse {
        repeat(40) {
            val resp = client.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }
            if (resp.status != HttpStatusCode.ServiceUnavailable) return resp
            delay(25)
        }
        error("OIDC login stayed 503")
    }

    private suspend fun ApplicationTestBuilder.signIn(
        client: HttpClient,
        settings: OidcSettings,
    ): HttpResponse {
        val login = awaitLoginReady(client)
        check(login.status == HttpStatusCode.Found) { "login must redirect, got ${login.status}" }
        val location = assertNotNull(login.headers[HttpHeaders.Location])
        val stateCookie = setCookieNamed(login, oidcStateCookieName(settings))
        val state = queryParams(URI(location).rawQuery).getValue("state").single()
        val request = JavaHttpRequest.newBuilder(URI(location)).GET().build()
        val authorized = javaHttp.send(request, JavaHttpResponse.BodyHandlers.ofString())
        val code = queryParams(URI(authorized.headers().firstValue("location").orElseThrow()).rawQuery).getValue("code").single()
        return client.get("/api/v1/auth/oidc/callback") {
            parameter("state", state)
            parameter("code", code)
            header(HttpHeaders.Cookie, "${oidcStateCookieName(settings)}=${stateCookie.value}")
        }
    }

    private fun queryParams(raw: String?): Map<String, List<String>> =
        raw
            .orEmpty()
            .split("&")
            .filter { it.contains('=') }
            .map { part ->
                val index = part.indexOf('=')
                URLDecoder.decode(part.substring(0, index), StandardCharsets.UTF_8) to
                    URLDecoder.decode(part.substring(index + 1), StandardCharsets.UTF_8)
            }.groupBy({ it.first }, { it.second })

    private data class IdpRequest(
        val path: String,
        val body: String,
    )

    private fun drainIdpRequests(server: MockOAuth2Server): List<IdpRequest> {
        val mock = (server.config.httpServer as MockWebServerWrapper).mockWebServer
        val requests = mutableListOf<IdpRequest>()
        while (true) {
            val request = mock.takeRequest(200, TimeUnit.MILLISECONDS) ?: break
            requests += IdpRequest(request.path.orEmpty().substringBefore('?'), request.body.readUtf8())
        }
        return requests
    }

    private fun revokedTokens(
        server: MockOAuth2Server,
        requests: List<IdpRequest>,
    ): List<String> {
        val revocationPath = server.revocationEndpointUrl(ISSUER_ID).encodedPath
        return requests.filter { it.path == revocationPath }.flatMap { queryParams(it.body)["token"].orEmpty() }
    }

    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this
    }

    private class LogCapture : AutoCloseable {
        private val appender = ListAppender<ILoggingEvent>().apply { start() }
        private val root = LoggerFactory.getLogger(LogbackLogger.ROOT_LOGGER_NAME) as LogbackLogger

        init {
            root.addAppender(appender)
        }

        val events: List<ILoggingEvent>
            get() = synchronized(appender) { appender.list.filter { it.loggerName.startsWith("homer") } }

        override fun close() {
            root.detachAppender(appender)
            appender.stop()
        }
    }

    private companion object {
        const val ISSUER_ID = "test-issuer"
        const val CLIENT_ID = "homer-client"
        const val ALLOWED_ORIGIN = "http://localhost:5173"
        const val RETURN_TO = "$ALLOWED_ORIGIN/agents"
        const val NOW_SEC = 1767225600L
        val NOW: Instant = Instant.ofEpochSecond(NOW_SEC)
        val LOCAL_URL = Url("http://localhost/")
    }
}
