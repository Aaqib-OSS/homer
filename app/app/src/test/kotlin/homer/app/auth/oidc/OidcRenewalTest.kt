package homer.app.auth.oidc

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.ResetDrainingExtension
import homer.app.apiJson
import homer.app.auth.CSRF_HEADER
import homer.app.configureServer
import homer.app.configureStatusPages
import homer.app.fixtures.PersistenceTestSupport
import homer.app.infra.PasswordVerifier
import homer.app.models.Action
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.ErrorResponse
import homer.app.models.Grant
import homer.app.models.LangfuseConfig
import homer.app.models.MeResponse
import homer.app.models.OidcAccessRule
import homer.app.models.OidcClaimsSource
import homer.app.models.OidcMapping
import homer.app.models.OidcSettings
import homer.app.models.OpenTelemetryExport
import homer.app.models.PasswordUserConfig
import homer.app.models.RateLimitConfig
import homer.app.models.SameSiteMode
import homer.app.models.Server
import homer.app.models.TokenConfig
import homer.app.routes.ApiDeps
import homer.app.routes.apiV1UnsecuredRoutes
import homer.app.services.Authorizer
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.OidcAuthorityRepository
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.setCookie
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.OAuth2Config
import no.nav.security.mock.oauth2.token.DefaultOAuth2TokenCallback
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.koin.ktor.ext.get
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import ch.qos.logback.classic.Logger as LogbackLogger
import java.net.http.HttpClient as JavaHttpClient
import java.net.http.HttpRequest as JavaHttpRequest
import java.net.http.HttpResponse as JavaHttpResponse

@ExtendWith(ResetDrainingExtension::class)
class OidcRenewalTest {
    @TempDir
    lateinit var agentsDir: File

    @TempDir
    lateinit var workspaceDir: File

    private var idpServer: MockOAuth2Server? = null
    private val javaHttp: JavaHttpClient = JavaHttpClient.newBuilder().followRedirects(JavaHttpClient.Redirect.NEVER).build()
    private val directDatabases = mutableListOf<DatabaseService>()

    @BeforeEach
    fun seedAgents() {
        listOf("alpha", "beta").forEach { name ->
            val dir = File(agentsDir, name).apply { mkdirs() }
            File(dir, "agent.yaml").writeText("name: $name\ncommands:\n  - !<cmd>\n    cmd: \"echo hi\"\n")
        }
    }

    @AfterEach
    fun stopIdp() {
        idpServer?.shutdown()
        idpServer = null
        directDatabases.forEach { it.close() }
        directDatabases.clear()
    }

    @Test
    fun `a request past renewAt renews the session and rotates the refresh token`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val config = fullConfig()
            val client = createClient { followRedirects = false }
            application {
                configureServer(config.withOidc(settings), clock = clock)
            }
            val initial = sessionCookie(signIn(client, settings), settings)
            val original = decodeSession(settings, initial)
            assertEquals("alice", original.principal)
            assertTrue(original.refreshToken.isNotBlank())
            assertEquals(NOW_SEC + 600, original.renewAt)
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            val response =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Cookie, "${settings.cookieName}=$initial")
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.OK, response.status)
            val renewed = sessionCookie(response, settings)
            assertNotEquals(initial, renewed)
            val payload = decodeSession(settings, renewed)
            assertEquals("alice", payload.principal)
            assertEquals("alice", payload.sub)
            assertEquals(clock.instant().epochSecond + settings.refreshIntervalSec, payload.renewAt)
            assertNull(payload.graceUntil)
            assertEquals(original.sessionExp, payload.sessionExp)
            assertNotEquals(original.refreshToken, payload.refreshToken)
            assertTrue(payload.refreshToken.isNotBlank())
            assertEquals(1, authorityRowCount(config.databasePath, "alice"))
        }

    @Test
    fun `a user removed from the group is refused at the next renewal and loses authority`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val config = fullConfig()
            val client = createClient { followRedirects = false }
            lateinit var directory: OidcAuthorityDirectory
            application {
                configureServer(config.withOidc(settings), clock = clock)
                directory = this.get<OidcAuthorityDirectory>()
            }
            val initial = sessionCookie(signIn(client, settings), settings)
            assertNotNull(directory.grantsFor("alice"))
            enqueue(server, "alice", listOf("outsider"))
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            LogCapture().use { logs ->
                val response =
                    client.get("/api/v1/agents") {
                        header(HttpHeaders.Cookie, "${settings.cookieName}=$initial")
                        header(CSRF_HEADER, "1")
                    }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                val cleared = setCookieNamed(response, settings.cookieName)
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertNull(directory.grantsFor("alice"))
                assertEquals(0, authorityRowCount(config.databasePath, "alice"))
                assertTrue(
                    logs.messages.any { it.contains("alice") && it.contains("access rule not satisfied") },
                    logs.messages.toString(),
                )
            }
        }

    @Test
    fun `a revoked refresh token ends the session and removes authority`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val config = fullConfig()
            val client = createClient { followRedirects = false }
            lateinit var directory: OidcAuthorityDirectory
            application {
                configureServer(config.withOidc(settings), clock = clock)
                directory = this.get<OidcAuthorityDirectory>()
            }
            val initial = sessionCookie(signIn(client, settings), settings)
            val original = decodeSession(settings, initial)
            revokeRefreshToken(server, original.refreshToken)
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            LogCapture().use { logs ->
                val response = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$initial") }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                val cleared = setCookieNamed(response, settings.cookieName)
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertNull(directory.grantsFor("alice"))
                assertEquals(0, authorityRowCount(config.databasePath, "alice"))
                assertTrue(logs.messages.any { it.contains("alice") && it.contains("invalid_grant") }, logs.messages.toString())
            }
        }

    @Test
    fun `an unreachable IdP admits within grace and re-seals the grace window`() =
        testApplication {
            val settings = unreachableSettings()
            val clock = MutableClock(NOW)
            val client = createClient { followRedirects = false }
            lateinit var directory: OidcAuthorityDirectory
            application {
                configureServer(fullConfig().withOidc(settings), clock = clock)
                directory = this.get<OidcAuthorityDirectory>()
            }
            startApplication()
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now - 10, sessionExp = now + 1800))
            val response = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$initial") }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("alice", apiJson.decodeFromString(MeResponse.serializer(), response.bodyAsText()).username)
            val renewed = decodeSession(settings, sessionCookie(response, settings))
            assertEquals(now - 10 + settings.refreshGraceSec, renewed.graceUntil)
            assertEquals(now - 10, renewed.renewAt)
            assertEquals(now + 1800, renewed.sessionExp)
            assertEquals("alice", renewed.principal)
            assertEquals("refresh-token-value", renewed.refreshToken)
            assertNotNull(directory.grantsFor("alice"))
            assertEquals(1, authorityRowCount(fullConfig().databasePath, "alice"))
        }

    @Test
    fun `past grace answers 401 clears the cookie and keeps the directory row`() =
        testApplication {
            val settings = unreachableSettings()
            val clock = MutableClock(NOW)
            val config = fullConfig()
            val client = createClient { followRedirects = false }
            lateinit var directory: OidcAuthorityDirectory
            application {
                configureServer(config.withOidc(settings), clock = clock)
                directory = this.get<OidcAuthorityDirectory>()
            }
            startApplication()
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val now = clock.instant().epochSecond
            val initial =
                sealSession(
                    settings,
                    sessionPayload(now, renewAt = now - settings.refreshGraceSec - 5, sessionExp = now + 1800),
                )
            LogCapture().use { logs ->
                val response = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$initial") }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                val cleared = setCookieNamed(response, settings.cookieName)
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertNotNull(directory.grantsFor("alice"))
                assertEquals(1, authorityRowCount(config.databasePath, "alice"))
                assertTrue(
                    logs.messages.any { it.contains("alice") && it.contains("grace window expired") },
                    logs.messages.toString(),
                )
            }
        }

    @Test
    fun `the IdP returning during grace renews the session and clears graceUntil`() =
        testApplication {
            withFakeIdp { fake, provider ->
                val settings = directSettings(fake.issuer)
                val clock = MutableClock(NOW)
                val directory = directoryFor(settings, clock)
                assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
                val wiring = wiring(settings, provider, directory, clock)
                application { installRenewalHarness(wiring) }
                val now = clock.instant().epochSecond
                val initial = sealSession(settings, sessionPayload(now, renewAt = now - 10, sessionExp = now + 1800))
                fake.down = true
                val first = protectedGet(settings, initial)
                assertEquals(HttpStatusCode.OK, first.status)
                val grace = decodeSession(settings, sessionCookie(first, settings))
                assertEquals(now - 10 + settings.refreshGraceSec, grace.graceUntil)
                assertEquals("refresh-token-value", grace.refreshToken)
                assertEquals(0, fake.tokenRequests.get())
                clock.now = clock.now.plusMillis(RENEWAL_TAIL_MILLIS + 1_000)
                fake.down = false
                val second = protectedGet(settings, sessionCookie(first, settings))
                assertEquals(HttpStatusCode.OK, second.status)
                val renewed = decodeSession(settings, sessionCookie(second, settings))
                assertNull(renewed.graceUntil)
                assertEquals(clock.instant().epochSecond + settings.refreshIntervalSec, renewed.renewAt)
                assertEquals(now + 1800, renewed.sessionExp)
                assertEquals("rotated-1", renewed.refreshToken)
                assertEquals("alice", renewed.principal)
                assertEquals(1, fake.tokenRequests.get())
                assertEquals(1, fake.userInfoRequests.get())
                assertNotNull(directory.grantsFor("alice"))
            }
        }

    @Test
    fun `parallel requests at renewAt make one IdP call and receive the same cookie`() =
        testApplication {
            withFakeIdp { fake, provider ->
                val settings = directSettings(fake.issuer)
                val clock = MutableClock(NOW)
                val directory = directoryFor(settings, clock)
                assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
                val wiring = wiring(settings, provider, directory, clock)
                application { installRenewalHarness(wiring) }
                val now = clock.instant().epochSecond
                val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
                coroutineScope {
                    val jobs =
                        (1..4).map {
                            async(Dispatchers.Default) { protectedGet(settings, initial) }
                        }
                    val responses = jobs.awaitAll()
                    responses.forEach { assertEquals(HttpStatusCode.OK, it.status) }
                    val cookies = responses.map { sessionCookie(it, settings) }
                    assertEquals(1, cookies.toSet().size)
                    val payload = decodeSession(settings, cookies.first())
                    assertEquals("rotated-1", payload.refreshToken)
                    assertEquals(now + 1800, payload.sessionExp)
                }
                assertEquals(1, fake.tokenRequests.get())
            }
        }

    @Test
    fun `more than 16 concurrent renewals answer 503 for the overflow`() =
        testApplication {
            withFakeIdp(httpTimeoutMs = 1_000) { fake, provider ->
                val settings = directSettings(fake.issuer)
                val clock = MutableClock(NOW)
                val directory = directoryFor(settings, clock)
                val now = clock.instant().epochSecond
                repeat(17) { index ->
                    assertTrue(directory.confirm("user-$index", mapOf("groups" to setOf("member"))))
                }
                val wiring = wiring(settings, provider, directory, clock)
                application { installRenewalHarness(wiring) }
                val cookies =
                    (0 until 17).map { index ->
                        sealSession(
                            settings,
                            sessionPayload(
                                now,
                                principal = "user-$index",
                                refreshToken = "refresh-$index",
                                renewAt = now,
                                sessionExp = now + 1800,
                            ),
                        )
                    }
                fake.stallTokens = true
                coroutineScope {
                    val jobs =
                        (0 until 16).map { index ->
                            async(Dispatchers.Default) { protectedGet(settings, cookies[index]) }
                        }
                    OidcTestSupport.awaitCondition(10_000) { fake.tokenRequests.get() >= 16 }
                    val overflow = protectedGet(settings, cookies[16])
                    assertEquals(HttpStatusCode.ServiceUnavailable, overflow.status)
                    assertEquals("no-store", overflow.headers[HttpHeaders.CacheControl])
                    assertEquals(
                        "Identity provider busy",
                        apiJson.decodeFromString(ErrorResponse.serializer(), overflow.bodyAsText()).msg,
                    )
                    assertEquals(16, fake.tokenRequests.get())
                    val responses = jobs.awaitAll()
                    responses.forEach { response ->
                        assertEquals(HttpStatusCode.OK, response.status)
                        assertNotNull(sessionCookie(response, settings))
                    }
                }
            }
        }

    @Test
    fun `renewal keeps the cookie principal and neither extends sessionExp nor renews past it`() =
        testApplication {
            val settings = directSettings()
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val provider = mockClient { _, _ -> tokenResult(sub = "alice-sub", refreshToken = "rotated") }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            val renewedResponse = protectedGet(settings, initial)
            assertEquals(HttpStatusCode.OK, renewedResponse.status)
            val renewed = decodeSession(settings, sessionCookie(renewedResponse, settings))
            assertEquals("alice", renewed.principal)
            assertEquals("alice-sub", renewed.sub)
            assertEquals(now + 1800, renewed.sessionExp)
            assertEquals(now + 600, renewed.renewAt)
            assertEquals("rotated", renewed.refreshToken)
            assertNotNull(directory.grantsFor("alice"))
            assertNull(directory.grantsFor("alice-sub"))
            clock.now = Instant.ofEpochSecond(now + 1800)
            assertEquals(HttpStatusCode.Unauthorized, protectedGet(settings, sessionCookie(renewedResponse, settings)).status)
            coVerify(exactly = 1) { provider.refresh(any(), any()) }
        }

    @Test
    fun `renewal without an ID token takes its claims from userinfo`() =
        testApplication {
            withFakeIdp { fake, provider ->
                val settings = directSettings(fake.issuer)
                val clock = MutableClock(NOW)
                val directory = directoryFor(settings, clock)
                assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
                fake.userInfoGroups = listOf("admin")
                val wiring = wiring(settings, provider, directory, clock)
                application { installRenewalHarness(wiring) }
                val now = clock.instant().epochSecond
                val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
                val response = protectedGet(settings, initial)
                assertEquals(HttpStatusCode.OK, response.status)
                val renewed = decodeSession(settings, sessionCookie(response, settings))
                assertEquals(mapOf("groups" to setOf("admin")), renewed.claimValues)
                assertEquals(1, fake.tokenRequests.get())
                assertEquals(1, fake.userInfoRequests.get())
                val held = assertNotNull(directory.grantsFor("alice"))
                assertTrue(held.admin)
            }
        }

    @Test
    fun `a busy refresh answers 503 with no-store and is not kept for the next request`() =
        testApplication {
            val settings = directSettings()
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val calls = AtomicInteger()
            val provider =
                mockClient { _, _ ->
                    if (calls.incrementAndGet() == 1) {
                        throw OidcFailure.Busy()
                    }
                    tokenResult(sub = "alice-sub", refreshToken = "rotated")
                }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            val busy = protectedGet(settings, initial)
            assertEquals(HttpStatusCode.ServiceUnavailable, busy.status)
            assertEquals("no-store", busy.headers[HttpHeaders.CacheControl])
            assertEquals("Identity provider busy", apiJson.decodeFromString(ErrorResponse.serializer(), busy.bodyAsText()).msg)
            assertNull(busy.setCookie().firstOrNull { it.name == settings.cookieName })
            assertNotNull(directory.grantsFor("alice"))
            val next = protectedGet(settings, initial)
            assertEquals(HttpStatusCode.OK, next.status)
            val renewed = decodeSession(settings, sessionCookie(next, settings))
            assertEquals("rotated", renewed.refreshToken)
            assertEquals(2, calls.get())
        }

    @Test
    fun `a refused directory write at renewal answers 401 clears the cookie and warns`() =
        testApplication {
            val settings = directSettings()
            val clock = MutableClock(NOW)
            val repo = mockk<OidcAuthorityRepository>()
            coEvery { repo.upsert(any(), any(), any(), any(), any()) } returns false
            coEvery { repo.deleteConfirmedUpTo(any(), any()) } returns 0
            val directory = OidcAuthorityDirectory({ settings }, clock, repo)
            val provider = mockClient { _, _ -> tokenResult(sub = "alice-sub", refreshToken = "rotated") }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            LogCapture().use { logs ->
                val response = protectedGet(settings, initial)
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                val cleared = setCookieNamed(response, settings.cookieName)
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertNull(directory.grantsFor("alice"))
                coVerify(exactly = 0) { repo.delete(any()) }
                assertTrue(
                    logs.messages.any { it.contains("alice") && it.contains("authority directory confirmation failed") },
                    logs.messages.toString(),
                )
            }
        }

    @Test
    fun `a renewal cookie over the size cap is refused without removing authority`() =
        testApplication {
            val hugeValues = (1..100).map { "x".repeat(100) + it }
            val settings =
                settingsFor(
                    "https://idp.example.com",
                    access = OidcAccessRule("groups", listOf("member") + hugeValues),
                )
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val provider =
                mockClient { _, _ ->
                    tokenResult(
                        sub = "alice-sub",
                        claims = mapOf("sub" to "alice-sub", "groups" to listOf("member") + hugeValues),
                        refreshToken = "rotated",
                    )
                }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            LogCapture().use { logs ->
                val response = protectedGet(settings, initial)
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                val cleared = setCookieNamed(response, settings.cookieName)
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertNotNull(directory.grantsFor("alice"))
                assertTrue(
                    logs.messages.any { it.contains("alice") && it.contains("session cookie too large") },
                    logs.messages.toString(),
                )
            }
        }

    @Test
    fun `forged tampered and over-wide grace cookies answer 401 with no IdP call`() =
        testApplication {
            val settings = directSettings()
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val provider = mockClient { _, _ -> tokenResult(sub = "alice-sub", refreshToken = "rotated") }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val due = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            val raw = Base64.getUrlDecoder().decode(due)
            raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
            val tampered = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
            val overWide =
                sealSession(
                    settings,
                    sessionPayload(
                        now,
                        renewAt = now,
                        graceUntil = now + settings.refreshGraceSec + 1,
                        sessionExp = now + 1800,
                    ),
                )
            listOf("not-a-cookie", tampered, overWide).forEach { cookie ->
                assertEquals(HttpStatusCode.Unauthorized, protectedGet(settings, cookie).status)
            }
            coVerify(exactly = 0) { provider.refresh(any(), any()) }
        }

    @Test
    fun `a refreshed subject mismatch answers 401 and removes the cookie principal`() =
        testApplication {
            val settings = directSettings()
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val provider = mockClient { _, _ -> tokenResult(sub = "intruder-sub", refreshToken = "rotated") }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            LogCapture().use { logs ->
                val response = protectedGet(settings, initial)
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                val cleared = setCookieNamed(response, settings.cookieName)
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertNull(directory.grantsFor("alice"))
                assertNull(directory.grantsFor("intruder-sub"))
                assertTrue(
                    logs.messages.any { it.contains("alice") && it.contains("subject mismatch") },
                    logs.messages.toString(),
                )
            }
        }

    @Test
    fun `a renewal whose claims match no mapping is refused and removes authority`() =
        testApplication {
            val settings =
                settingsFor(
                    "https://idp.example.com",
                    access = OidcAccessRule("groups", listOf("member")),
                    mappings = listOf(OidcMapping("groups", "admin", role = "admin")),
                )
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val provider = mockClient { _, _ -> tokenResult(sub = "alice-sub", refreshToken = "rotated") }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            LogCapture().use { logs ->
                val response = protectedGet(settings, initial)
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                val cleared = setCookieNamed(response, settings.cookieName)
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertNull(directory.grantsFor("alice"))
                assertTrue(
                    logs.messages.any { it.contains("alice") && it.contains("no mapping matched") },
                    logs.messages.toString(),
                )
            }
        }

    @Test
    fun `a refresh that returns no new refresh token re-seals the original one and renews again with it`() =
        testApplication {
            val settings = directSettings()
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val requested = mutableListOf<String>()
            val provider =
                mockClient { token, _ ->
                    requested.add(token)
                    tokenResult(sub = "alice-sub", refreshToken = null)
                }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val initial =
                sealSession(
                    settings,
                    sessionPayload(now, refreshToken = "original-refresh-token", renewAt = now, sessionExp = now + 1800),
                )
            val renewedResponse = protectedGet(settings, initial)
            assertEquals(HttpStatusCode.OK, renewedResponse.status)
            val renewed = decodeSession(settings, sessionCookie(renewedResponse, settings))
            assertEquals("original-refresh-token", renewed.refreshToken)
            assertEquals(now + settings.refreshIntervalSec, renewed.renewAt)
            assertNull(renewed.graceUntil)
            assertNotNull(directory.grantsFor("alice"))
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            val next = protectedGet(settings, sessionCookie(renewedResponse, settings))
            assertEquals(HttpStatusCode.OK, next.status)
            assertEquals("original-refresh-token", decodeSession(settings, sessionCookie(next, settings)).refreshToken)
            assertEquals(listOf("original-refresh-token", "original-refresh-token"), requested)
        }

    @Test
    fun `me renews a due session and sets the renewed cookie`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig().withOidc(settings), clock = clock) }
            val initial = sessionCookie(signIn(client, settings), settings)
            val original = decodeSession(settings, initial)
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            val me = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$initial") }
            assertEquals(HttpStatusCode.OK, me.status)
            val answer = apiJson.decodeFromString(MeResponse.serializer(), me.bodyAsText())
            assertEquals("alice", answer.username)
            assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), answer.grants)
            val renewed = decodeSession(settings, sessionCookie(me, settings))
            assertEquals(clock.instant().epochSecond + settings.refreshIntervalSec, renewed.renewAt)
            assertEquals(original.sessionExp, renewed.sessionExp)
            assertNotEquals(original.refreshToken, renewed.refreshToken)
        }

    @Test
    fun `me answers a busy renewal with 503 and no-store`() =
        testApplication {
            val settings = directSettings()
            val clock = MutableClock(NOW)
            val directory = directoryFor(settings, clock)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val provider = mockClient { _, _ -> throw OidcFailure.Busy() }
            val wiring = wiring(settings, provider, directory, clock)
            val config = fullConfig()
            val deps =
                mockk<ApiDeps>(relaxed = true) {
                    every { this@mockk.config } returns config
                    every { authorizer } returns Authorizer.from(config)
                    every { passwordScheme } returns null
                    every { bearerScheme } returns null
                    every { passwordVerifier } returns PasswordVerifier()
                    every { isDraining } returns AtomicBoolean(false)
                    every { oidc } returns wiring
                }
            application {
                configureStatusPages()
                install(RateLimit) {
                    register(RateLimitName("login")) { rateLimiter(limit = 1000, refillPeriod = 60.seconds) }
                    register(RateLimitName("oidc-login")) { rateLimiter(limit = 1000, refillPeriod = 60.seconds) }
                }
                routing { apiV1UnsecuredRoutes(deps) }
            }
            val now = clock.instant().epochSecond
            val initial = sealSession(settings, sessionPayload(now, renewAt = now, sessionExp = now + 1800))
            val me = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$initial") }
            assertEquals(HttpStatusCode.ServiceUnavailable, me.status)
            assertEquals("no-store", me.headers[HttpHeaders.CacheControl])
            assertEquals("Identity provider busy", apiJson.decodeFromString(ErrorResponse.serializer(), me.bodyAsText()).msg)
            coVerify(exactly = 1) { provider.refresh(any(), any()) }
        }

    @Test
    fun `a refused renewal on me answers 401 clears the oidc cookie and never falls through to the password session`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val clock = MutableClock(NOW)
            val password = passwordScheme()
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig(apiAuth = password).withOidc(settings), clock = clock) }
            val initial = sessionCookie(signIn(client, settings), settings)
            revokeRefreshToken(server, decodeSession(settings, initial).refreshToken)
            val login =
                client.post("/api/v1/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"bob","password":"pw"}""")
                }
            assertEquals(HttpStatusCode.OK, login.status)
            val passwordSession = setCookieNamed(login, password.cookieName)
            clock.now = clock.now.plusSeconds(settings.refreshIntervalSec.toLong())
            val me =
                client.get("/api/v1/auth/me") {
                    header(HttpHeaders.Cookie, "${settings.cookieName}=$initial; ${password.cookieName}=${passwordSession.value}")
                }
            assertEquals(HttpStatusCode.Unauthorized, me.status)
            assertEquals("Not authenticated", apiJson.decodeFromString(ErrorResponse.serializer(), me.bodyAsText()).msg)
            val cleared = setCookieNamed(me, settings.cookieName)
            assertEquals("", cleared.value)
            assertEquals(0, cleared.maxAge)
        }

    @Test
    fun `renewal denial logs and response bodies never contain the refresh token or its hash`() =
        testApplication {
            val hugeValues = (1..100).map { "y".repeat(100) + it }
            val settings =
                settingsFor(
                    "https://idp.example.com",
                    access = OidcAccessRule("groups", listOf("member") + hugeValues),
                )
            val clock = MutableClock(NOW)
            val repo = mockk<OidcAuthorityRepository>()
            coEvery { repo.upsert(any(), any(), any(), any(), any()) } coAnswers { firstArg<String>() != "carol" }
            coEvery { repo.delete(any()) } returns Unit
            coEvery { repo.deleteConfirmedUpTo(any(), any()) } returns 0
            val directory = OidcAuthorityDirectory({ settings }, clock, repo)
            val tokens =
                listOf(
                    "token-rejected",
                    "token-not-allowed",
                    "token-mismatch",
                    "token-confirm",
                    "token-grace",
                    "token-too-large",
                )
            val tokenClaims =
                mapOf(
                    "token-not-allowed" to ("sub-b" to listOf("outsider")),
                    "token-mismatch" to ("intruder" to listOf("member")),
                    "token-confirm" to ("sub-carol" to listOf("member")),
                    "token-too-large" to ("sub-dave" to (listOf("member") + hugeValues)),
                )
            val provider =
                mockClient { token, _ ->
                    if (token == "token-rejected") throw OidcFailure.Rejected("invalid_grant")
                    if (token == "token-grace") throw OidcFailure.Unavailable("IdP unavailable")
                    val (sub, groups) = tokenClaims.getValue(token)
                    tokenResult(sub = sub, claims = mapOf("sub" to sub, "groups" to groups), refreshToken = "rotated-$token")
                }
            val wiring = wiring(settings, provider, directory, clock)
            application { installRenewalHarness(wiring) }
            val now = clock.instant().epochSecond
            val cases =
                listOf(
                    sessionPayload(now, principal = "user-a", sub = "sub-a", refreshToken = tokens[0], renewAt = now),
                    sessionPayload(now, principal = "user-b", sub = "sub-b", refreshToken = tokens[1], renewAt = now),
                    sessionPayload(now, principal = "user-c", sub = "sub-c", refreshToken = tokens[2], renewAt = now),
                    sessionPayload(now, principal = "carol", sub = "sub-carol", refreshToken = tokens[3], renewAt = now),
                    sessionPayload(
                        now,
                        principal = "user-e",
                        sub = "sub-e",
                        refreshToken = tokens[4],
                        renewAt = now - settings.refreshGraceSec - 5,
                    ),
                    sessionPayload(now, principal = "dave", sub = "sub-dave", refreshToken = tokens[5], renewAt = now),
                )
            LogCapture().use { logs ->
                val responses =
                    cases.map { payload ->
                        protectedGet(settings, sealSession(settings, payload))
                    }
                responses.forEach { assertEquals(HttpStatusCode.Unauthorized, it.status) }
                val bodies = responses.map { it.bodyAsText() }.joinToString("\n")
                val cookies =
                    responses.joinToString("\n") { response ->
                        response.headers
                            .getAll(HttpHeaders.SetCookie)
                            .orEmpty()
                            .joinToString("\n")
                    }
                val logged = logs.messages.joinToString("\n")
                tokens.forEach { token ->
                    val hash = refreshTokenKey(token)
                    assertFalse(logged.contains(token), "logs leaked the refresh token")
                    assertFalse(logged.contains(hash), "logs leaked the refresh token hash")
                    assertFalse(bodies.contains(token), "a response body leaked the refresh token")
                    assertFalse(bodies.contains(hash), "a response body leaked the refresh token hash")
                    assertFalse(cookies.contains(token), "a Set-Cookie header leaked the refresh token")
                    assertFalse(cookies.contains(hash), "a Set-Cookie header leaked the refresh token hash")
                }
                listOf(
                    "invalid_grant",
                    "access rule not satisfied",
                    "subject mismatch",
                    "authority directory confirmation failed",
                    "grace window expired",
                    "session cookie too large",
                ).forEach { reason ->
                    assertTrue(logged.contains(reason), "denial reason '$reason' missing from logs: $logged")
                }
            }
        }

    private fun idp(): MockOAuth2Server =
        idpServer ?: MockOAuth2Server(OAuth2Config(rotateRefreshToken = true)).also {
            it.start()
            idpServer = it
        }

    private fun enqueue(
        server: MockOAuth2Server,
        subject: String,
        groups: List<String>,
    ) {
        server.enqueueCallback(
            DefaultOAuth2TokenCallback(
                issuerId = ISSUER_ID,
                subject = subject,
                audience = listOf(CLIENT_ID),
                claims = mapOf("groups" to groups),
                expiry = 3600,
            ),
        )
    }

    private fun fullConfig(apiAuth: AuthConfig = bearerScheme()): AppConfig =
        AppConfig(
            server =
                Server(
                    apiAuth = apiAuth,
                    corsAllowedOrigins = listOf(ALLOWED_ORIGIN),
                    rateLimit = RateLimitConfig(limit = 1000, refillPeriod = 60),
                    perCallerRateLimit = RateLimitConfig(limit = 1000, refillPeriod = 60),
                    loginRateLimit = RateLimitConfig(limit = 1000, refillPeriod = 60),
                ),
            agentsSearchPath = agentsDir.absolutePath,
            workspaceRootPath = workspaceDir.absolutePath,
            databasePath = File(workspaceDir, "homer.db").absolutePath,
            langfuse =
                LangfuseConfig(
                    serverUrl = "http://localhost:9",
                    publicKey = "pk-test",
                    secretKey = "sk-test",
                ),
            openTelemetryExport = OpenTelemetryExport.LOG,
        )

    private fun bearerScheme(): AuthConfig.Bearer =
        AuthConfig.Bearer(
            tokens =
                mapOf(
                    "operator" to
                        TokenConfig(
                            token = BEARER_TOKEN,
                            grants = listOf(Grant(listOf("beta"), listOf(Action.READ))),
                        ),
                ),
        )

    private fun passwordScheme(): AuthConfig.Password =
        AuthConfig.Password(
            users =
                mapOf(
                    "bob" to
                        PasswordUserConfig(
                            passwordHash = PasswordVerifier().hash("pw", cost = 4),
                            grants = listOf(Grant(listOf("beta"), listOf(Action.READ))),
                        ),
                ),
            sessionSecret = SESSION_SECRET,
            cookieSecure = false,
            bcryptCost = 4,
        )

    private fun liveSettings(server: MockOAuth2Server): OidcSettings = settingsFor(server.issuerUrl(ISSUER_ID).toString())

    private fun unreachableSettings(): OidcSettings = settingsFor("http://localhost:1")

    private fun directSettings(issuer: String = "https://idp.example.com"): OidcSettings = settingsFor(issuer)

    private fun settingsFor(
        issuer: String,
        access: OidcAccessRule = DEFAULT_ACCESS,
        mappings: List<OidcMapping> = DEFAULT_MAPPINGS,
    ): OidcSettings =
        OidcSettings(
            issuer = issuer,
            clientId = CLIENT_ID,
            clientSecret = CLIENT_SECRET,
            redirectUri = REDIRECT_URI,
            access = access,
            mappings = mappings,
            sessionSecret = SESSION_SECRET,
            cookieSecure = false,
            cookieSameSite = SameSiteMode.LAX,
            refreshIntervalSec = 600,
            sessionMaxAgeMin = 30,
        )

    private fun codec(settings: OidcSettings): OidcCookieCodec = OidcCookieCodec(settings.sessionSecret, null)

    private fun directoryFor(
        settings: OidcSettings,
        clock: Clock,
    ): OidcAuthorityDirectory {
        val db = PersistenceTestSupport.tempDatabase()
        directDatabases += db
        return OidcAuthorityDirectory({ settings }, clock, OidcAuthorityRepository(db))
    }

    private fun wiring(
        settings: OidcSettings,
        client: OidcProviderClient,
        directory: OidcAuthorityDirectory,
        clock: Clock,
    ): OidcRouteWiring = OidcRouteWiring(settings, codec(settings), client, directory, clock)

    private fun mockClient(refresh: suspend (String, String) -> OidcTokenResult): OidcProviderClient {
        val client = mockk<OidcProviderClient>()
        coEvery { client.refresh(any(), any()) } coAnswers { refresh(firstArg(), secondArg()) }
        return client
    }

    private fun tokenResult(
        sub: String,
        claims: Map<String, Any?> = mapOf("sub" to sub, "groups" to listOf("member")),
        refreshToken: String? = "refresh-token-value",
    ): OidcTokenResult = OidcTokenResult(sub = sub, claims = claims, refreshToken = refreshToken)

    private fun sessionPayload(
        now: Long,
        principal: String = "alice",
        sub: String = "alice-sub",
        refreshToken: String = "refresh-token-value",
        renewAt: Long = now + 600,
        graceUntil: Long? = null,
        sessionExp: Long = now + 1800,
    ): OidcSessionPayload =
        OidcSessionPayload(
            principal = principal,
            sub = sub,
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

    private fun sessionCookie(
        response: HttpResponse,
        settings: OidcSettings,
    ): String = setCookieNamed(response, settings.cookieName).value

    private fun Application.installRenewalHarness(wiring: OidcRouteWiring) {
        configureStatusPages()
        install(Authentication) {
            oidcSessionProvider(wiring)
        }
        routing {
            authenticate(OIDC_PROVIDER_NAME) {
                get("/protected") { call.respondText(call.principal<UserIdPrincipal>()?.name ?: "none") }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.protectedGet(
        settings: OidcSettings,
        cookie: String,
    ): HttpResponse =
        client.get("/protected") {
            header(HttpHeaders.Cookie, "${settings.cookieName}=$cookie")
        }

    private fun stateToken(
        settings: OidcSettings,
        state: String = DEFAULT_STATE,
        exp: Long = NOW_SEC + 600,
    ): String =
        codec(settings).seal(
            OidcStatePayload(state, NONCE, VERIFIER, RETURN_TO, exp),
            OidcStatePayload.serializer(),
            OidcCookiePurpose.STATE,
        )

    private suspend fun ApplicationTestBuilder.awaitLoginReady(
        client: HttpClient,
        returnTo: String,
    ): HttpResponse {
        repeat(40) {
            val resp = client.get("/api/v1/auth/oidc/login") { parameter("returnTo", returnTo) }
            if (resp.status != HttpStatusCode.ServiceUnavailable) return resp
            delay(25)
        }
        error("OIDC login stayed 503")
    }

    private suspend fun ApplicationTestBuilder.signIn(
        client: HttpClient,
        settings: OidcSettings,
    ): HttpResponse {
        val login = awaitLoginReady(client, RETURN_TO)
        check(login.status == HttpStatusCode.Found) { "login must redirect, got ${login.status}" }
        val location = assertNotNull(login.headers[HttpHeaders.Location])
        val stateCookie = setCookieNamed(login, oidcStateCookieName(settings))
        val state = queryParams(URI(location)).getValue("state").single()
        val code = authorizationCode(location, state)
        return client.get("/api/v1/auth/oidc/callback") {
            parameter("state", state)
            parameter("code", code)
            header(HttpHeaders.Cookie, "${oidcStateCookieName(settings)}=${stateCookie.value}")
        }
    }

    private fun authorizationCode(
        location: String,
        expectedState: String,
    ): String {
        val request = JavaHttpRequest.newBuilder(URI(location)).GET().build()
        val response: JavaHttpResponse<String> = javaHttp.send(request, JavaHttpResponse.BodyHandlers.ofString())
        assertEquals(302, response.statusCode())
        val redirected = URI(response.headers().firstValue("location").orElseThrow())
        val params = queryParams(redirected)
        assertEquals(listOf(expectedState), params["state"])
        return params.getValue("code").single()
    }

    private fun revokeRefreshToken(
        server: MockOAuth2Server,
        refreshToken: String,
    ) {
        val credentials = Base64.getEncoder().encodeToString("$CLIENT_ID:$CLIENT_SECRET".toByteArray(StandardCharsets.UTF_8))
        val form = "token=${URLEncoder.encode(refreshToken, StandardCharsets.UTF_8)}&token_type_hint=refresh_token"
        val request =
            JavaHttpRequest
                .newBuilder(URI(server.revocationEndpointUrl(ISSUER_ID).toString()))
                .header(HttpHeaders.Authorization, "Basic $credentials")
                .header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
                .POST(JavaHttpRequest.BodyPublishers.ofString(form))
                .build()
        val response = javaHttp.send(request, JavaHttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode())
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

    private fun setCookieNamed(
        response: HttpResponse,
        name: String,
    ): Cookie = response.setCookie().firstOrNull { it.name == name } ?: error("missing Set-Cookie $name")

    private fun authorityRowCount(
        dbPath: String,
        principal: String,
    ): Int =
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { connection ->
            connection.prepareStatement("SELECT COUNT(*) FROM oidc_principal_authority WHERE principal = ?").use { statement ->
                statement.setString(1, principal)
                statement.executeQuery().use { rows ->
                    rows.next()
                    rows.getInt(1)
                }
            }
        }

    private suspend fun withFakeIdp(
        httpTimeoutMs: Int = 3_000,
        block: suspend (FakeIdp, OidcProviderClient) -> Unit,
    ) {
        val fake = FakeIdp()
        fake.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val provider = fake.providerClient(httpTimeoutMs)
        provider.start(scope)
        try {
            OidcTestSupport.awaitReady(provider)
            block(fake, provider)
        } finally {
            provider.close()
            scope.cancel()
            fake.close()
        }
    }

    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this
    }

    private class FakeIdp : AutoCloseable {
        private val server = MockWebServer()

        @Volatile
        var down: Boolean = false

        @Volatile
        var stallTokens: Boolean = false

        @Volatile
        var userInfoSubject: String = "alice-sub"

        @Volatile
        var userInfoGroups: List<String> = listOf("member")

        val tokenRequests = AtomicInteger()
        val userInfoRequests = AtomicInteger()

        val issuer: String
            get() = server.url("/issuer").toString().trimEnd('/')

        fun start() {
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.target.substringBefore('?')
                        if (path.endsWith("/.well-known/openid-configuration")) {
                            return respondJson(
                                200,
                                OidcTestSupport.metadataJson(issuer = issuer, userInfoEndpoint = "$issuer/userinfo"),
                            )
                        }
                        if (path.endsWith("/token")) return token()
                        if (path.endsWith("/userinfo")) return userInfo()
                        return respondJson(404, """{"error":"not_found"}""")
                    }
                }
            server.start()
        }

        private fun token(): MockResponse {
            if (down) return respondJson(503, """{"error":"temporarily_unavailable"}""")
            val requestNumber = tokenRequests.incrementAndGet()
            if (stallTokens) return MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
            return respondJson(
                200,
                """{"access_token":"access-$requestNumber","token_type":"Bearer","refresh_token":"rotated-$requestNumber","expires_in":3600}""",
            )
        }

        private fun userInfo(): MockResponse {
            userInfoRequests.incrementAndGet()
            val groups = userInfoGroups.joinToString(",") { "\"$it\"" }
            return respondJson(200, """{"sub":"$userInfoSubject","groups":[$groups]}""")
        }

        fun providerClient(httpTimeoutMs: Int): OidcProviderClient {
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
            return client
        }

        override fun close() {
            server.close()
        }
    }

    private class LogCapture : AutoCloseable {
        private val appender = ListAppender<ILoggingEvent>().apply { start() }
        private val root = LoggerFactory.getLogger(LogbackLogger.ROOT_LOGGER_NAME) as LogbackLogger

        init {
            root.addAppender(appender)
        }

        val messages: List<String>
            get() =
                synchronized(appender) {
                    appender.list
                        .filter { it.loggerName.startsWith("homer") }
                        .map { "${it.formattedMessage} ${it.throwableProxy?.message.orEmpty()}" }
                }

        override fun close() {
            root.detachAppender(appender)
            appender.stop()
        }
    }

    private companion object {
        const val ISSUER_ID = "test-issuer"
        const val CLIENT_ID = "homer-client"
        const val CLIENT_SECRET = "client-secret-value"
        const val SESSION_SECRET = "ssssssssssssssssssssssssssssssssssssssss"
        const val REDIRECT_URI = "http://localhost/api/v1/auth/oidc/callback"
        const val ALLOWED_ORIGIN = "http://localhost:5173"
        const val RETURN_TO = "$ALLOWED_ORIGIN/agents?tab=all#top"
        const val BEARER_TOKEN = "operator-token-value"
        const val DEFAULT_STATE = "state-1"
        const val NONCE = "nonce-1"
        const val VERIFIER = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG"
        const val NOW_SEC = 1767225600L
        val NOW: Instant = Instant.ofEpochSecond(NOW_SEC)
        val DEFAULT_ACCESS = OidcAccessRule("groups", listOf("member", "admin"))
        val DEFAULT_MAPPINGS =
            listOf(
                OidcMapping("groups", "member", grants = listOf(Grant(listOf("alpha"), listOf(Action.READ)))),
                OidcMapping("groups", "admin", role = "admin"),
            )
    }
}

private fun respondJson(
    code: Int,
    body: String,
): MockResponse =
    MockResponse
        .Builder()
        .code(code)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()
