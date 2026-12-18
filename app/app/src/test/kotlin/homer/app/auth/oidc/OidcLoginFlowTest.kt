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
import homer.app.models.ExecuteResponse
import homer.app.models.Grant
import homer.app.models.LangfuseConfig
import homer.app.models.MeResponse
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import homer.app.models.OidcSettings
import homer.app.models.OpenTelemetryExport
import homer.app.models.PasswordUserConfig
import homer.app.models.ProcessInfoResponse
import homer.app.models.ProcessListResponse
import homer.app.models.RateLimitConfig
import homer.app.models.SameSiteMode
import homer.app.models.Server
import homer.app.models.TokenConfig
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
import io.ktor.http.parseServerSetCookieHeader
import io.ktor.http.setCookie
import io.ktor.server.application.Application
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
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
import java.nio.charset.StandardCharsets
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger
import java.net.http.HttpClient as JavaHttpClient
import java.net.http.HttpRequest as JavaHttpRequest
import java.net.http.HttpResponse as JavaHttpResponse

@ExtendWith(ResetDrainingExtension::class)
class OidcLoginFlowTest {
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
    fun `member signs in and reaches a protected route with the CSRF header`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            LogCapture().use { logs ->
                application { configureServer(fullConfig().withOidc(settings)) }
                val login = awaitLoginReady(client, RETURN_TO)
                assertEquals(HttpStatusCode.Found, login.status)
                val location = assertNotNull(login.headers[HttpHeaders.Location])
                assertTrue(location.startsWith(server.authorizationEndpointUrl(ISSUER_ID).toString()))
                val params = queryParams(URI(location))
                assertEquals(listOf("code"), params["response_type"])
                assertEquals(listOf(CLIENT_ID), params["client_id"])
                assertEquals(listOf("S256"), params["code_challenge_method"])
                assertTrue(
                    params
                        .getValue("scope")
                        .single()
                        .split(' ')
                        .contains("openid"),
                )
                val state = params.getValue("state").single()
                val nonce = params.getValue("nonce").single()
                val stateSet = setCookieNamed(login, oidcStateCookieName(settings))
                assertTrue(stateSet.httpOnly)
                assertFalse(stateSet.secure)
                assertEquals("/api/v1/auth/oidc", stateSet.path)
                assertEquals(600, stateSet.maxAge)
                assertEquals("Lax", parsedCookie(login, stateSet.name).extensions["SameSite"])
                val codec = OidcCookieCodec(settings.sessionSecret, null)
                val statePayload =
                    assertNotNull(codec.open(stateSet.value, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
                assertEquals(state, statePayload.state)
                assertEquals(nonce, statePayload.nonce)
                assertEquals(RETURN_TO, statePayload.returnTo)
                assertEquals(
                    OidcTestSupport.codeChallengeS256(statePayload.codeVerifier),
                    params.getValue("code_challenge").single(),
                )
                val code = authorizationCode(location, state)
                val callback =
                    client.get("/api/v1/auth/oidc/callback") {
                        parameter("state", state)
                        parameter("code", code)
                        header(HttpHeaders.Cookie, "${oidcStateCookieName(settings)}=${stateSet.value}")
                    }
                assertEquals(HttpStatusCode.Found, callback.status)
                assertEquals(resultRedirect(RETURN_TO, "login", "ok"), callback.headers[HttpHeaders.Location])
                val cleared = setCookieNamed(callback, oidcStateCookieName(settings))
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                assertEquals("/api/v1/auth/oidc", cleared.path)
                val session = setCookieNamed(callback, settings.cookieName)
                assertTrue(session.httpOnly)
                assertFalse(session.secure)
                assertEquals("/", session.path)
                assertEquals(1800, session.maxAge)
                assertEquals("Lax", parsedCookie(callback, session.name).extensions["SameSite"])
                val authCookie = "${settings.cookieName}=${session.value}"
                val agents =
                    client.get("/api/v1/agents") {
                        header(HttpHeaders.Cookie, authCookie)
                        header(CSRF_HEADER, "1")
                    }
                assertEquals(HttpStatusCode.OK, agents.status)
                val agentsBody = agents.bodyAsText()
                assertTrue(agentsBody.contains("alpha"))
                assertFalse(agentsBody.contains("beta"))
                val costs =
                    client.get("/api/v1/costs") {
                        header(HttpHeaders.Cookie, authCookie)
                        header(CSRF_HEADER, "1")
                    }
                assertEquals(HttpStatusCode.Forbidden, costs.status)
                val me =
                    apiJson.decodeFromString(
                        MeResponse.serializer(),
                        client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, authCookie) }.bodyAsText(),
                    )
                assertEquals("alice", me.username)
                assertNull(me.role)
                assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), me.grants)
                val log = logs.messages.joinToString("\n")
                listOf(CLIENT_SECRET, SESSION_SECRET, state, nonce, statePayload.codeVerifier, code, stateSet.value, session.value)
                    .forEach { secret -> assertFalse(log.contains(secret), "the log leaked a flow secret") }
            }
        }

    @Test
    fun `admin mapping grants admin and answers me with the admin role`() =
        testApplication {
            val server = idp()
            enqueue(server, "root", listOf("admin"))
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig().withOidc(settings)) }
            val callback = signIn(client, settings)
            assertEquals(resultRedirect(RETURN_TO, "login", "ok"), callback.headers[HttpHeaders.Location])
            val session = setCookieNamed(callback, settings.cookieName)
            val authCookie = "${settings.cookieName}=${session.value}"
            val costs =
                client.get("/api/v1/costs") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.OK, costs.status)
            val me =
                apiJson.decodeFromString(
                    MeResponse.serializer(),
                    client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, authCookie) }.bodyAsText(),
                )
            assertEquals("root", me.username)
            assertEquals("admin", me.role)
            assertTrue(me.grants.isEmpty())
        }

    @Test
    fun `a dead oidc cookie falls through to the password session on me`() =
        testApplication {
            val settings = directSettings()
            val client = createClient { followRedirects = false }
            val password =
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
            application { configureServer(fullConfig(apiAuth = password).withOidc(settings)) }
            val deadCookie = "${settings.cookieName}=dead-oidc-cookie"
            // Without a password session a dead OIDC cookie authenticates nothing.
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, deadCookie) }.status,
            )
            val login =
                client.post("/api/v1/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"bob","password":"pw"}""")
                }
            assertEquals(HttpStatusCode.OK, login.status)
            val session = setCookieNamed(login, password.cookieName)
            val me =
                client.get("/api/v1/auth/me") {
                    header(HttpHeaders.Cookie, "$deadCookie; ${password.cookieName}=${session.value}")
                }
            assertEquals(HttpStatusCode.OK, me.status)
            assertEquals("bob", apiJson.decodeFromString(MeResponse.serializer(), me.bodyAsText()).username)
        }

    @Test
    fun `a valid oidc cookie answers me ahead of a valid password session`() =
        testApplication {
            val settings = directSettings()
            val client = createClient { followRedirects = false }
            val password =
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
            lateinit var directory: OidcAuthorityDirectory
            application {
                configureServer(fullConfig(apiAuth = password).withOidc(settings))
                directory = this.get<OidcAuthorityDirectory>()
            }
            val login =
                client.post("/api/v1/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"username":"bob","password":"pw"}""")
                }
            assertEquals(HttpStatusCode.OK, login.status)
            val passwordSession = setCookieNamed(login, password.cookieName)
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("member"))))
            val oidcSession =
                codec(settings).seal(
                    sessionPayload(Instant.now().epochSecond),
                    OidcSessionPayload.serializer(),
                    OidcCookiePurpose.SESSION,
                )
            val me =
                client.get("/api/v1/auth/me") {
                    header(
                        HttpHeaders.Cookie,
                        "${settings.cookieName}=$oidcSession; ${password.cookieName}=${passwordSession.value}",
                    )
                }
            assertEquals(HttpStatusCode.OK, me.status)
            val answer = apiJson.decodeFromString(MeResponse.serializer(), me.bodyAsText())
            // The OIDC identity wins: a stale password session must not shadow it on /me.
            assertEquals("alice", answer.username)
            assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), answer.grants)
        }

    @Test
    fun `non-member is redirected with access_denied and gets no session cookie`() =
        testApplication {
            val server = idp()
            enqueue(server, "outsider", listOf("other"))
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig().withOidc(settings)) }
            val callback = signIn(client, settings)
            assertEquals(HttpStatusCode.Found, callback.status)
            assertEquals(resultRedirect(RETURN_TO, "error", "access_denied"), callback.headers[HttpHeaders.Location])
            assertNull(callback.setCookie().firstOrNull { it.name == settings.cookieName })
            assertEquals(0, setCookieNamed(callback, oidcStateCookieName(settings)).maxAge)
        }

    @Test
    fun `a configured default-port origin accepts both the elided and the explicit returnTo`() =
        testApplication {
            val server = idp()
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig(allowedOrigin = "https://example.com:443").withOidc(settings)) }
            listOf("https://example.com/agents", "https://example.com:443/agents").forEach { returnTo ->
                val login = awaitLoginReady(client, returnTo)
                assertEquals(HttpStatusCode.Found, login.status)
                assertTrue(
                    assertNotNull(login.headers[HttpHeaders.Location])
                        .startsWith(server.authorizationEndpointUrl(ISSUER_ID).toString()),
                    "returnTo $returnTo must redirect to the IdP",
                )
            }
        }

    @Test
    fun `oidc principal without the CSRF header is refused with 403`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig().withOidc(settings)) }
            val callback = signIn(client, settings)
            val session = setCookieNamed(callback, settings.cookieName)
            val resp = client.get("/api/v1/agents") { header(HttpHeaders.Cookie, "${settings.cookieName}=${session.value}") }
            assertEquals(HttpStatusCode.Forbidden, resp.status)
        }

    @Test
    fun `login answers 503 before discovery succeeds while bearer requests are still served`() =
        testApplication {
            val settings = unreachableSettings()
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig().withOidc(settings)) }
            val login = client.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }
            assertEquals(HttpStatusCode.ServiceUnavailable, login.status)
            assertTrue(login.bodyAsText().contains("OIDC provider is not ready"))
            val agents =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Authorization, "Bearer $BEARER_TOKEN")
                }
            assertEquals(HttpStatusCode.OK, agents.status)
        }

    @Test
    fun `login and callback share the oidc-login limiter`() =
        testApplication {
            val settings = unreachableSettings()
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig().withOidc(settings)) }
            val statuses = mutableListOf<HttpStatusCode>()
            repeat(30) {
                statuses += client.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }.status
                statuses += client.get("/api/v1/auth/oidc/callback") { parameter("state", "x") }.status
            }
            assertTrue(statuses.none { it == HttpStatusCode.TooManyRequests }, "the first 60 requests must pass")
            val over = client.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }
            assertEquals(HttpStatusCode.TooManyRequests, over.status)
        }

    @Test
    fun `without oidc settings the oidc routes are not mounted and auth-oidc is not registered`() =
        testApplication {
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig()) }
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }.status,
            )
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/auth/oidc/callback").status)
            val agents =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Authorization, "Bearer $BEARER_TOKEN")
                }
            assertEquals(HttpStatusCode.OK, agents.status)
            val settings = unreachableSettings()
            val forged =
                codec(settings).seal(
                    sessionPayload(Instant.now().epochSecond),
                    OidcSessionPayload.serializer(),
                    OidcCookiePurpose.SESSION,
                )
            val denied =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Cookie, "${settings.cookieName}=$forged")
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.Unauthorized, denied.status)
            val me = client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$forged") }
            assertEquals(HttpStatusCode.Unauthorized, me.status)
        }

    @Test
    fun `oidc as the only auth scheme mounts the provider and routes and enforces mapped authority`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig(apiAuth = settings.toAuthConfig())) }
            val callback = signIn(client, settings)
            assertEquals(resultRedirect(RETURN_TO, "login", "ok"), callback.headers[HttpHeaders.Location])
            val session = setCookieNamed(callback, settings.cookieName)
            val authCookie = "${settings.cookieName}=${session.value}"
            val me =
                apiJson.decodeFromString(
                    MeResponse.serializer(),
                    client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, authCookie) }.bodyAsText(),
                )
            assertEquals("alice", me.username)
            assertNull(me.role)
            assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), me.grants)
            // The Oidc scheme enables the Authorizer: the member principal is not admin and sees only alpha.
            val costs =
                client.get("/api/v1/costs") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.Forbidden, costs.status)
            val agents =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.OK, agents.status)
            assertTrue(agents.bodyAsText().contains("alpha"))
            assertFalse(agents.bodyAsText().contains("beta"))
        }

    @Test
    fun `me refuses a cookie whose principal has no directory row and when the entry grants nothing`() =
        testApplication {
            val server = idp()
            enqueue(server, "alice", listOf("member"))
            val settings = liveSettings(server)
            val client = createClient { followRedirects = false }
            lateinit var directory: OidcAuthorityDirectory
            application {
                configureServer(fullConfig().withOidc(settings))
                directory = this.get<OidcAuthorityDirectory>()
            }
            val callback = signIn(client, settings)
            val session = setCookieNamed(callback, settings.cookieName)
            val authCookie = "${settings.cookieName}=${session.value}"

            directory.remove("alice")
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, authCookie) }.status,
                "a cookie whose principal has no row gets 401; /me never rebuilds the entry",
            )
            val agents =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.OK, agents.status)
            assertFalse(agents.bodyAsText().contains("alpha"))
            assertFalse(agents.bodyAsText().contains("beta"))

            // An entry whose claim values grant nothing: /me answers 401, the same principal the routes deny.
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("outsider"))))
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, authCookie) }.status,
            )
        }

    @Test
    fun `provider refuses invalid session-lapsed past-grace and state cookies and accepts a valid one`() =
        testApplication {
            val settings = unreachableSettings()
            val client = createClient { followRedirects = false }
            application { configureServer(fullConfig().withOidc(settings)) }
            val now = Instant.now().epochSecond
            val c = codec(settings)

            fun cookie(payload: OidcSessionPayload): String = c.seal(payload, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)

            val valid = cookie(sessionPayload(now, renewAt = now + 600, sessionExp = now + 1800))
            // A valid cookie whose principal has no directory row authenticates but gets no grants: /me is 401.
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, "${settings.cookieName}=$valid") }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get("/api/v1/agents") {
                        header(HttpHeaders.Cookie, "${settings.cookieName}=not-a-cookie")
                        header(CSRF_HEADER, "1")
                    }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get("/api/v1/agents") {
                        header(
                            HttpHeaders.Cookie,
                            "${settings.cookieName}=${cookie(sessionPayload(now, renewAt = now - settings.refreshGraceSec - 1))}",
                        )
                        header(CSRF_HEADER, "1")
                    }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get("/api/v1/agents") {
                        header(
                            HttpHeaders.Cookie,
                            "${settings.cookieName}=${cookie(sessionPayload(now, sessionExp = now - 1))}",
                        )
                        header(CSRF_HEADER, "1")
                    }.status,
            )
            val stateAsSession =
                c.seal(
                    OidcStatePayload(DEFAULT_STATE, NONCE, VERIFIER, RETURN_TO, now + 600),
                    OidcStatePayload.serializer(),
                    OidcCookiePurpose.STATE,
                )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get("/api/v1/agents") {
                        header(HttpHeaders.Cookie, "${settings.cookieName}=$stateAsSession")
                        header(CSRF_HEADER, "1")
                    }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client
                    .get("/api/v1/auth/oidc/callback") {
                        parameter("state", DEFAULT_STATE)
                        parameter("code", "code-1")
                        header(HttpHeaders.Cookie, "${oidcStateCookieName(settings)}=$valid")
                    }.status,
            )
            val agents =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Cookie, "${settings.cookieName}=$valid")
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.OK, agents.status)
            assertFalse(agents.bodyAsText().contains("alpha"))
            assertFalse(agents.bodyAsText().contains("beta"))
            val bearerMe =
                client.get("/api/v1/auth/me") {
                    header(HttpHeaders.Cookie, "${settings.cookieName}=$valid")
                    header(HttpHeaders.Authorization, "Bearer $BEARER_TOKEN")
                }
            assertEquals("operator", apiJson.decodeFromString(MeResponse.serializer(), bearerMe.bodyAsText()).username)
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/api/v1/auth/me").status,
            )
        }

    @Test
    fun `login rejects a missing blank overlong userinfo or foreign returnTo`() =
        testApplication {
            val settings = directSettings()
            val wiring = wiring(settings, readyClient())
            application { installDirectRoutes(wiring) }
            val client = createClient { followRedirects = false }
            val bad =
                listOf(
                    null,
                    "",
                    " ",
                    "not-a-url",
                    "/relative",
                    "javascript:alert(1)",
                    "ftp://localhost:5173/x",
                    "https://evil.example/cb",
                    "$ALLOWED_ORIGIN@evil.example/x",
                    "http://user:pass@localhost:5173/x",
                    "http://exa mple.com/x",
                    "$ALLOWED_ORIGIN/${"a".repeat(MAX_RETURN_TO_CHARS)}",
                )
            bad.forEach { value ->
                val resp =
                    client.get("/api/v1/auth/oidc/login") {
                        if (value != null) parameter("returnTo", value)
                    }
                assertEquals(HttpStatusCode.BadRequest, resp.status, "returnTo=$value")
                assertTrue(resp.bodyAsText().contains("Invalid returnTo"), "returnTo=$value")
                assertNull(resp.setCookie().firstOrNull { it.name == oidcStateCookieName(settings) })
            }
        }

    @Test
    fun `login sets an encrypted state cookie and redirects to the provider`() =
        testApplication {
            val settings = directSettings()
            var requestedVerifier = ""
            var result =
                tokenResult(
                    claims = mapOf("sub" to "alice", "groups" to listOf("member")),
                    refreshToken = REFRESH_TOKEN,
                )
            val client =
                readyClient(
                    authorization = { state, nonce, verifier ->
                        requestedVerifier = verifier
                        URI("https://idp.example.com/authorize?state=$state&nonce=$nonce")
                    },
                    exchange = { result },
                )
            application { installDirectRoutes(wiring(settings, client)) }
            LogCapture().use { logs ->
                val codec = codec(settings)
                val resp = createClient { followRedirects = false }.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }
                assertEquals(HttpStatusCode.Found, resp.status)
                val params = queryParams(URI(assertNotNull(resp.headers[HttpHeaders.Location])))
                val state = params.getValue("state").single()
                val nonce = params.getValue("nonce").single()
                val cookie = setCookieNamed(resp, oidcStateCookieName(settings))
                assertTrue(cookie.httpOnly)
                assertFalse(cookie.secure)
                assertEquals("/api/v1/auth/oidc", cookie.path)
                assertEquals(600, cookie.maxAge)
                assertEquals("Lax", parsedCookie(resp, cookie.name).extensions["SameSite"])
                val payload =
                    assertNotNull(codec.open(cookie.value, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
                assertEquals(state, payload.state)
                assertEquals(nonce, payload.nonce)
                assertEquals(requestedVerifier, payload.codeVerifier)
                assertEquals(RETURN_TO, payload.returnTo)
                assertEquals(NOW_SEC + 600, payload.exp)
                assertEquals(1, payload.ver)
                val callback =
                    createClient { followRedirects = false }.get("/api/v1/auth/oidc/callback") {
                        parameter("state", state)
                        parameter("code", CODE_CANARY)
                        header(HttpHeaders.Cookie, "${oidcStateCookieName(settings)}=${cookie.value}")
                    }
                assertEquals(HttpStatusCode.Found, callback.status)
                assertEquals(resultRedirect(RETURN_TO, "login", "ok"), callback.headers[HttpHeaders.Location])
                val cleared = setCookieNamed(callback, oidcStateCookieName(settings))
                assertEquals("", cleared.value)
                assertEquals(0, cleared.maxAge)
                val session = setCookieNamed(callback, settings.cookieName)
                assertTrue(session.httpOnly)
                assertFalse(session.secure)
                assertEquals("/", session.path)
                assertEquals(1800, session.maxAge)
                assertEquals("Lax", parsedCookie(callback, session.name).extensions["SameSite"])
                val sessionPayload =
                    assertNotNull(codec.open(session.value, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
                assertEquals("alice", sessionPayload.principal)
                assertEquals("alice", sessionPayload.sub)
                assertEquals(mapOf("groups" to setOf("member")), sessionPayload.claimValues)
                assertEquals(REFRESH_TOKEN, sessionPayload.refreshToken)
                assertEquals(NOW_SEC + 600, sessionPayload.renewAt)
                assertEquals(NOW_SEC + 1800, sessionPayload.sessionExp)
                assertNull(sessionPayload.graceUntil)
                assertEquals(1, sessionPayload.ver)
                result =
                    tokenResult(
                        sub = "bob",
                        claims = mapOf("sub" to "bob", "groups" to listOf("other")),
                        refreshToken = "refresh-token-canary-2",
                    )
                val second =
                    createClient { followRedirects = false }.get("/api/v1/auth/oidc/callback") {
                        parameter("state", "state-2")
                        parameter("code", CODE_CANARY)
                        header(
                            HttpHeaders.Cookie,
                            "${oidcStateCookieName(settings)}=${stateToken(settings, state = "state-2")}",
                        )
                    }
                assertEquals(resultRedirect(RETURN_TO, "error", "access_denied"), second.headers[HttpHeaders.Location])
                val log = logs.messages.joinToString("\n")
                assertTrue(log.contains("bob"))
                listOf(
                    CLIENT_SECRET,
                    SESSION_SECRET,
                    state,
                    nonce,
                    requestedVerifier,
                    CODE_CANARY,
                    REFRESH_TOKEN,
                    "refresh-token-canary-2",
                    cookie.value,
                    session.value,
                ).forEach { secret -> assertFalse(log.contains(secret), "the log leaked a flow secret") }
            }
        }

    @Test
    fun `session cookie follows cookieSecure and cookieSameSite settings`() =
        testApplication {
            val settings = directSettings().copy(cookieSecure = true, cookieSameSite = SameSiteMode.NONE)
            val client = readyClient()
            application { installDirectRoutes(wiring(settings, client)) }
            val resp =
                createClient { followRedirects = false }.get("/api/v1/auth/oidc/callback") {
                    parameter("state", DEFAULT_STATE)
                    parameter("code", "code-1")
                    header(
                        HttpHeaders.Cookie,
                        "${oidcStateCookieName(settings)}=${stateToken(settings)}",
                    )
                }
            assertEquals(HttpStatusCode.Found, resp.status)
            val session = setCookieNamed(resp, settings.cookieName)
            assertTrue(session.secure)
            assertEquals("None", parsedCookie(resp, session.name).extensions["SameSite"])
            val cleared = setCookieNamed(resp, oidcStateCookieName(settings))
            assertTrue(cleared.secure)
        }

    @Test
    fun `callback rejects a missing invalid mismatched or expired state and never exchanges the code`() =
        testApplication {
            val settings = directSettings()
            val client = readyClient()
            application { installDirectRoutes(wiring(settings, client)) }
            val http = createClient { followRedirects = false }
            val missing = http.oidcCallback(settings, stateCookie = null)
            assertEquals(HttpStatusCode.BadRequest, missing.status)
            assertEquals(0, setCookieNamed(missing, oidcStateCookieName(settings)).maxAge)
            assertEquals(HttpStatusCode.BadRequest, http.oidcCallback(settings, stateCookie = "garbage").status)
            assertEquals(
                HttpStatusCode.BadRequest,
                http.oidcCallback(settings, stateCookie = stateToken(settings, state = "other-state")).status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                http.oidcCallback(settings, stateCookie = stateToken(settings), queryState = null).status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                http.oidcCallback(settings, stateCookie = stateToken(settings, exp = NOW_SEC)).status,
            )
            val sessionAsState =
                codec(settings).seal(sessionPayload(NOW_SEC), OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
            assertEquals(HttpStatusCode.BadRequest, http.oidcCallback(settings, stateCookie = sessionAsState).status)
            val foreignReturnTo = stateToken(settings, returnTo = "https://evil.example/cb")
            assertEquals(HttpStatusCode.BadRequest, http.oidcCallback(settings, stateCookie = foreignReturnTo).status)
            coVerify(exactly = 0) { client.exchangeCode(any(), any(), any()) }
        }

    @Test
    fun `callback with an IdP error redirects login_failed without echo and does not exchange`() =
        testApplication {
            val settings = directSettings()
            val client = readyClient()
            application { installDirectRoutes(wiring(settings, client)) }
            val resp =
                createClient { followRedirects = false }.get("/api/v1/auth/oidc/callback") {
                    parameter("state", DEFAULT_STATE)
                    parameter("code", "code-1")
                    parameter("error", "access_denied-idp-echo-canary")
                    header(HttpHeaders.Cookie, "${oidcStateCookieName(settings)}=${stateToken(settings)}")
                }
            assertEquals(resultRedirect(RETURN_TO, "error", "login_failed"), resp.headers[HttpHeaders.Location])
            assertFalse(resp.headers[HttpHeaders.Location].orEmpty().contains("idp-echo-canary"))
            assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
            coVerify(exactly = 0) { client.exchangeCode(any(), any(), any()) }
        }

    @Test
    fun `callback without an authorization code redirects login_failed and does not exchange`() =
        testApplication {
            val settings = directSettings()
            val client = readyClient()
            application { installDirectRoutes(wiring(settings, client)) }
            val http = createClient { followRedirects = false }
            listOf(null, "", " ").forEach { code ->
                val resp = http.oidcCallback(settings, stateCookie = stateToken(settings), code = code)
                assertEquals(resultRedirect(RETURN_TO, "error", "login_failed"), resp.headers[HttpHeaders.Location])
                assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
            }
            coVerify(exactly = 0) { client.exchangeCode(any(), any(), any()) }
        }

    @Test
    fun `code exchange failures redirect login_failed with no session cookie`() {
        val failures =
            listOf(
                OidcFailure.Rejected("rejected"),
                OidcFailure.Unavailable("unavailable"),
                OidcFailure.Busy(),
            )
        failures.forEach { failure ->
            testApplication {
                val settings = directSettings()
                val client = readyClient(exchange = { throw failure })
                application { installDirectRoutes(wiring(settings, client)) }
                LogCapture().use { logs ->
                    val resp =
                        createClient { followRedirects = false }
                            .oidcCallback(settings, stateCookie = stateToken(settings), code = CODE_CANARY)
                    assertEquals(resultRedirect(RETURN_TO, "error", "login_failed"), resp.headers[HttpHeaders.Location])
                    assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
                    // ADR-0047 rule 7: the reason is the client's fixed string, never the code or a token.
                    val warn = logs.messages.filter { it.contains("OIDC code exchange failed") }
                    assertEquals(1, warn.size)
                    assertTrue(warn.single().contains(assertNotNull(failure.message)))
                    assertFalse(warn.single().contains(CODE_CANARY))
                    assertFalse(warn.single().contains(REFRESH_TOKEN))
                }
            }
        }
    }

    @Test
    fun `login without a refresh token is login_failed with the specified warning`() {
        listOf(null, " ").forEach { token ->
            testApplication {
                val settings = directSettings()
                val directory = directoryFor(settings)
                val client = readyClient(exchange = { tokenResult(refreshToken = token) })
                application { installDirectRoutes(wiring(settings, client, directory)) }
                LogCapture().use { logs ->
                    val resp =
                        createClient { followRedirects = false }.oidcCallback(settings, stateCookie = stateToken(settings))
                    assertEquals(resultRedirect(RETURN_TO, "error", "login_failed"), resp.headers[HttpHeaders.Location])
                    assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
                    assertNull(directory.grantsFor("alice"))
                    assertTrue(
                        logs.messages.any {
                            it.contains("IdP issued no refresh token; add offline_access to scopes or the provider's authParams")
                        },
                    )
                }
            }
        }
    }

    @Test
    fun `missing or invalid principal claim is refused with a warning`() {
        val cases =
            listOf(
                mapOf("groups" to listOf("member")),
                mapOf("sub" to "", "groups" to listOf("member")),
                mapOf("sub" to " ", "groups" to listOf("member")),
                mapOf("sub" to "session:ops", "groups" to listOf("member")),
                mapOf("sub" to "a:b", "groups" to listOf("member")),
                mapOf("sub" to "x".repeat(257), "groups" to listOf("member")),
                mapOf("sub" to "a\nb", "groups" to listOf("member")),
                mapOf("sub" to " alice", "groups" to listOf("member")),
            )
        cases.forEach { claims ->
            testApplication {
                val settings = directSettings()
                val directory = directoryFor(settings)
                val client = readyClient(exchange = { tokenResult(claims = claims) })
                application { installDirectRoutes(wiring(settings, client, directory)) }
                LogCapture().use { logs ->
                    val resp =
                        createClient { followRedirects = false }.oidcCallback(settings, stateCookie = stateToken(settings))
                    assertEquals(resultRedirect(RETURN_TO, "error", "login_failed"), resp.headers[HttpHeaders.Location])
                    assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
                    assertTrue(logs.messages.any { it.contains("principal claim 'sub' is missing or invalid") })
                    assertNull(directory.grantsFor("alice"))
                    assertNull(directory.grantsFor("session:ops"))
                }
            }
        }
    }

    @Test
    fun `gate and mapping denials redirect access_denied with no session cookie and an info log`() {
        val scenarios =
            listOf(
                Triple(
                    directSettings(),
                    tokenResult(sub = "outsider", claims = mapOf("sub" to "outsider", "groups" to listOf("other"))),
                    "access rule not satisfied",
                ),
                Triple(
                    directSettings(mappings = listOf(OidcMapping("groups", "staff", role = "admin"))),
                    tokenResult(),
                    "no mapping matched",
                ),
            )
        scenarios.forEach { (settings, result, reason) ->
            testApplication {
                val directory = directoryFor(settings)
                val client = readyClient(exchange = { result })
                application { installDirectRoutes(wiring(settings, client, directory)) }
                LogCapture().use { logs ->
                    val resp =
                        createClient { followRedirects = false }.oidcCallback(settings, stateCookie = stateToken(settings))
                    assertEquals(resultRedirect(RETURN_TO, "error", "access_denied"), resp.headers[HttpHeaders.Location])
                    assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
                    assertTrue(logs.messages.any { it.contains(result.sub) && it.contains(reason) })
                    assertNull(directory.grantsFor(result.sub))
                }
            }
        }
    }

    @Test
    fun `callback at directory capacity is login_failed with a warning`() =
        testApplication {
            val settings = directSettings()
            val dbPath = PersistenceTestSupport.tempDatabasePath()
            val db = PersistenceTestSupport.tempDatabase(dbPath)
            directDatabases += db
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
                c.createStatement().use { st ->
                    st.execute(
                        "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < $MAX_OIDC_PRINCIPALS) " +
                            "INSERT INTO oidc_principal_authority (principal, claim_values, confirmed_at) " +
                            "SELECT 'user-' || i, '{\"groups\":[\"member\"]}', ${FIXED_CLOCK.millis()} FROM n",
                    )
                }
            }
            val directory = OidcAuthorityDirectory({ settings }, FIXED_CLOCK, OidcAuthorityRepository(db))
            directory.load()
            val client = readyClient()
            application { installDirectRoutes(wiring(settings, client, directory)) }
            LogCapture().use { logs ->
                val resp =
                    createClient { followRedirects = false }.oidcCallback(settings, stateCookie = stateToken(settings))
                assertEquals(resultRedirect(RETURN_TO, "error", "login_failed"), resp.headers[HttpHeaders.Location])
                assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
                assertTrue(logs.messages.any { it.contains("authority directory is at capacity") && it.contains("10000") })
                assertNull(directory.grantsFor("alice"))
            }
        }

    @Test
    fun `a RunAgent sub-run of an oidc user's run is authorized after a restart`() {
        seedRunAgentAlpha()
        val server = idp()
        enqueue(server, "alice", listOf("member"))
        val settings = liveSettings(server, runAgentMappings())
        val config = fullConfig()
        var authCookie = ""
        testApplication {
            application { configureServer(config.withOidc(settings)) }
            val client = createClient { followRedirects = false }
            val callback = signIn(client, settings)
            val session = setCookieNamed(callback, settings.cookieName)
            authCookie = "${settings.cookieName}=${session.value}"
        }
        testApplication {
            application { configureServer(config.withOidc(settings)) }
            val client = createClient { followRedirects = false }
            val start =
                client.post("/api/v1/agent/alpha") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.OK, start.status)
            val rootId = apiJson.decodeFromString(ExecuteResponse.serializer(), start.bodyAsText()).processId
            val child = assertNotNull(client.awaitSubRun(rootId, authCookie), "RunAgent did not start the beta sub-run")
            assertEquals("beta", child.agentName)
            assertEquals(
                HttpStatusCode.OK,
                client
                    .get("/api/v1/status/${child.id}") {
                        header(HttpHeaders.Cookie, authCookie)
                        header(CSRF_HEADER, "1")
                    }.status,
            )
            client.awaitTerminal(rootId, authCookie)
            client.awaitTerminal(child.id, authCookie)
        }
    }

    @Test
    fun `after remove the same sub-run is refused`() {
        seedRunAgentAlpha()
        val server = idp()
        enqueue(server, "alice", listOf("member"))
        val settings = liveSettings(server, runAgentMappings())
        val config = fullConfig()
        lateinit var directory: OidcAuthorityDirectory
        var authCookie = ""
        var childId = 0
        testApplication {
            application {
                configureServer(config.withOidc(settings))
                directory = this.get<OidcAuthorityDirectory>()
            }
            val client = createClient { followRedirects = false }
            val callback = signIn(client, settings)
            val session = setCookieNamed(callback, settings.cookieName)
            authCookie = "${settings.cookieName}=${session.value}"
            val start =
                client.post("/api/v1/agent/alpha") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                }
            assertEquals(HttpStatusCode.OK, start.status)
            val rootId = apiJson.decodeFromString(ExecuteResponse.serializer(), start.bodyAsText()).processId
            val child = assertNotNull(client.awaitSubRun(rootId, authCookie), "RunAgent did not start the beta sub-run")
            childId = child.id
            client.awaitTerminal(rootId, authCookie)
            client.awaitTerminal(childId, authCookie)

            directory.remove("alice")
            assertEquals(
                HttpStatusCode.NotFound,
                client
                    .post("/api/v1/processes/$childId/retry") {
                        header(HttpHeaders.Cookie, authCookie)
                        header(CSRF_HEADER, "1")
                    }.status,
            )
        }
        testApplication {
            application { configureServer(config.withOidc(settings)) }
            val client = createClient { followRedirects = false }
            assertEquals(
                HttpStatusCode.NotFound,
                client
                    .post("/api/v1/processes/$childId/retry") {
                        header(HttpHeaders.Cookie, authCookie)
                        header(CSRF_HEADER, "1")
                    }.status,
                "the removed authority must not come back after a restart",
            )
        }
    }

    @Test
    fun `session cookie over the size cap is login_failed with a warning naming the size`() =
        testApplication {
            val longValues = (0 until 100).map { "long-value-$it-" + "x".repeat(80) }
            val settings =
                directSettings(
                    access = OidcAccessRule("groups", listOf("member") + longValues),
                )
            val result =
                tokenResult(
                    claims = mapOf("sub" to "alice", "groups" to (listOf("member") + longValues)),
                )
            val client = readyClient(exchange = { result })
            application { installDirectRoutes(wiring(settings, client)) }
            LogCapture().use { logs ->
                val resp =
                    createClient { followRedirects = false }.oidcCallback(settings, stateCookie = stateToken(settings))
                assertEquals(resultRedirect(RETURN_TO, "error", "login_failed"), resp.headers[HttpHeaders.Location])
                assertNull(resp.setCookie().firstOrNull { it.name == settings.cookieName })
                val message = logs.messages.firstOrNull { it.contains("OIDC session cookie is too large") }
                assertNotNull(message)
                assertTrue(Regex("""too large \(\d+ bytes\)""").containsMatchIn(message))
            }
        }

    @Test
    fun `resultRedirect appends onto an existing query before the fragment`() {
        assertEquals("http://a/p?x=1&login=ok#f", resultRedirect("http://a/p?x=1#f", "login", "ok"))
        assertEquals("http://a/p?error=access_denied", resultRedirect("http://a/p", "error", "access_denied"))
        assertEquals("http://a/p?login=ok#f", resultRedirect("http://a/p#f", "login", "ok"))
        assertEquals("http://a/p?x=1&login=ok", resultRedirect("http://a/p?x=1", "login", "ok"))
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

    private fun fullConfig(
        apiAuth: AuthConfig = bearerScheme(),
        allowedOrigin: String = ALLOWED_ORIGIN,
    ): AppConfig =
        AppConfig(
            server =
                Server(
                    apiAuth = apiAuth,
                    corsAllowedOrigins = listOf(allowedOrigin),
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

    private fun liveSettings(
        server: MockOAuth2Server,
        mappings: List<OidcMapping> = DEFAULT_MAPPINGS,
    ): OidcSettings = settingsFor(server.issuerUrl(ISSUER_ID).toString(), mappings = mappings)

    private fun runAgentMappings(): List<OidcMapping> =
        listOf(
            OidcMapping(
                "groups",
                "member",
                grants = listOf(Grant(listOf("alpha", "beta"), listOf(Action.READ, Action.RUN))),
            ),
        )

    private fun seedRunAgentAlpha() {
        File(File(agentsDir, "alpha"), "agent.yaml").writeText(
            """
            name: alpha
            commands:
              - !<agent>
                agentName: beta
            """.trimIndent(),
        )
    }

    private suspend fun HttpClient.awaitSubRun(
        parentId: Int,
        authCookie: String,
        timeoutMs: Long = 10_000,
    ): ProcessInfoResponse? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val resp =
                get("/api/v1/status/all") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                    parameter("parentProcessId", parentId)
                }
            if (resp.status == HttpStatusCode.OK) {
                val child =
                    apiJson
                        .decodeFromString(ProcessListResponse.serializer(), resp.bodyAsText())
                        .processes
                        .firstOrNull { it.parentProcessId == parentId }
                if (child != null) return child
            }
            delay(50)
        }
        return null
    }

    private suspend fun HttpClient.awaitTerminal(
        processId: Int,
        authCookie: String,
        timeoutMs: Long = 10_000,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val response =
                get("/api/v1/status/$processId") {
                    header(HttpHeaders.Cookie, authCookie)
                    header(CSRF_HEADER, "1")
                }
            if (response.status == HttpStatusCode.OK) {
                val status = apiJson.decodeFromString(ProcessInfoResponse.serializer(), response.bodyAsText()).status
                if (status == "FINISHED" || status == "FAILED" || status == "KILLED" || status == "UNKNOWN") return
            }
            delay(50)
        }
    }

    private fun unreachableSettings(): OidcSettings = settingsFor("http://localhost:1")

    private fun directSettings(
        access: OidcAccessRule = DEFAULT_ACCESS,
        mappings: List<OidcMapping> = DEFAULT_MAPPINGS,
    ): OidcSettings = settingsFor("https://idp.example.com", access = access, mappings = mappings)

    private fun settingsFor(
        issuer: String,
        access: OidcAccessRule = DEFAULT_ACCESS,
        mappings: List<OidcMapping> = DEFAULT_MAPPINGS,
        cookieSecure: Boolean = false,
        cookieSameSite: SameSiteMode = SameSiteMode.LAX,
    ): OidcSettings =
        OidcSettings(
            issuer = issuer,
            clientId = CLIENT_ID,
            clientSecret = CLIENT_SECRET,
            redirectUri = REDIRECT_URI,
            access = access,
            mappings = mappings,
            sessionSecret = SESSION_SECRET,
            cookieSecure = cookieSecure,
            cookieSameSite = cookieSameSite,
            refreshIntervalSec = 600,
            sessionMaxAgeMin = 30,
        )

    private fun codec(settings: OidcSettings): OidcCookieCodec = OidcCookieCodec(settings.sessionSecret, null)

    private fun directoryFor(settings: OidcSettings): OidcAuthorityDirectory {
        val db = PersistenceTestSupport.tempDatabase()
        directDatabases += db
        return OidcAuthorityDirectory({ settings }, FIXED_CLOCK, OidcAuthorityRepository(db))
    }

    private fun wiring(
        settings: OidcSettings,
        client: OidcProviderClient,
        directory: OidcAuthorityDirectory = directoryFor(settings),
    ): OidcRouteWiring = OidcRouteWiring(settings, codec(settings), client, directory, FIXED_CLOCK)

    private fun readyClient(
        authorization: (String, String, String) -> URI = { state, nonce, _ ->
            URI("https://idp.example.com/authorize?state=$state&nonce=$nonce")
        },
        exchange: suspend () -> OidcTokenResult = { tokenResult() },
    ): OidcProviderClient {
        val client = mockk<OidcProviderClient>()
        every { client.authorizationUri(any(), any(), any()) } answers { authorization(firstArg(), secondArg(), thirdArg()) }
        coEvery { client.exchangeCode(any(), any(), any()) } coAnswers { exchange() }
        return client
    }

    private fun tokenResult(
        sub: String = "alice",
        claims: Map<String, Any?> = mapOf("sub" to sub, "groups" to listOf("member")),
        refreshToken: String? = "refresh-token-value",
    ): OidcTokenResult = OidcTokenResult(sub = sub, claims = claims, refreshToken = refreshToken)

    private fun sessionPayload(
        now: Long,
        renewAt: Long = now + 600,
        sessionExp: Long = now + 1800,
    ): OidcSessionPayload =
        OidcSessionPayload(
            principal = "alice",
            sub = "alice-sub",
            claimValues = mapOf("groups" to setOf("member")),
            refreshToken = "refresh-token-value",
            renewAt = renewAt,
            sessionExp = sessionExp,
        )

    private fun stateToken(
        settings: OidcSettings,
        state: String = DEFAULT_STATE,
        returnTo: String = RETURN_TO,
        exp: Long = NOW_SEC + 600,
    ): String =
        codec(settings).seal(
            OidcStatePayload(state, NONCE, VERIFIER, returnTo, exp),
            OidcStatePayload.serializer(),
            OidcCookiePurpose.STATE,
        )

    private fun Application.installDirectRoutes(wiring: OidcRouteWiring) {
        configureStatusPages()
        routing {
            get("/api/v1/auth/oidc/login") { handleOidcLogin(call, wiring, listOf(ALLOWED_ORIGIN)) }
            get("/api/v1/auth/oidc/callback") { handleOidcCallback(call, wiring, listOf(ALLOWED_ORIGIN)) }
        }
    }

    private suspend fun HttpClient.oidcCallback(
        settings: OidcSettings,
        stateCookie: String?,
        queryState: String? = DEFAULT_STATE,
        code: String? = "code-1",
    ): HttpResponse =
        get("/api/v1/auth/oidc/callback") {
            if (queryState != null) parameter("state", queryState)
            if (code != null) parameter("code", code)
            if (stateCookie != null) header(HttpHeaders.Cookie, "${oidcStateCookieName(settings)}=$stateCookie")
        }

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

    private fun parsedCookie(
        response: HttpResponse,
        name: String,
    ): Cookie {
        val raw =
            response.headers
                .getAll(HttpHeaders.SetCookie)
                .orEmpty()
                .firstOrNull { it.substringBefore('=').trim() == name }
                ?: error("missing raw Set-Cookie $name")
        return parseServerSetCookieHeader(raw)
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
        const val CODE_CANARY = "code-canary"
        const val REFRESH_TOKEN = "refresh-token-canary"
        const val MAX_RETURN_TO_CHARS = 2049
        const val NOW_SEC = 1767225600L
        val FIXED_CLOCK: Clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)
        val DEFAULT_ACCESS = OidcAccessRule("groups", listOf("member", "admin"))
        val DEFAULT_MAPPINGS =
            listOf(
                OidcMapping("groups", "member", grants = listOf(Grant(listOf("alpha"), listOf(Action.READ)))),
                OidcMapping("groups", "admin", role = "admin"),
            )
    }
}
