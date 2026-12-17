package homer.app.auth.oidc

import homer.app.fixtures.PersistenceTestSupport
import homer.app.models.Action
import homer.app.models.Grant
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.OidcAuthorityRepository
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcSessionAuthTest {
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val clock: Clock = Clock.fixed(now, ZoneOffset.UTC)
    private lateinit var db: DatabaseService
    private lateinit var repository: OidcAuthorityRepository

    @BeforeEach
    fun setup() {
        db = PersistenceTestSupport.tempDatabase()
        repository = OidcAuthorityRepository(db)
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private val settings =
        OidcSettings(
            issuer = "https://idp.example.com",
            clientId = "homer-client",
            clientSecret = "client-secret-value",
            redirectUri = "https://homer.example.com/api/v1/auth/oidc/callback",
            access = OidcAccessRule("groups", listOf("member")),
            mappings = listOf(OidcMapping("groups", "member", grants = listOf(Grant(listOf("alpha"), listOf(Action.READ))))),
            sessionSecret = "s".repeat(40),
            cookieSecure = false,
        )
    private val codec = OidcCookieCodec(settings.sessionSecret, null)

    private fun seal(
        principal: String = "alice",
        renewAt: Long = now.epochSecond + 600,
        sessionExp: Long = now.epochSecond + 3600,
    ): String =
        codec.seal(
            OidcSessionPayload(
                principal = principal,
                sub = "sub-1",
                claimValues = mapOf("groups" to setOf("member")),
                refreshToken = "refresh-token-value",
                renewAt = renewAt,
                sessionExp = sessionExp,
            ),
            OidcSessionPayload.serializer(),
            OidcCookiePurpose.SESSION,
        )

    @Test
    fun `openOidcSession accepts only a valid unexpired cookie before renewAt`() {
        assertNull(openOidcSession(null, codec, clock))
        assertNull(openOidcSession("", codec, clock))
        assertNull(openOidcSession("not-a-cookie", codec, clock))
        assertNotNull(openOidcSession(seal(), codec, clock))
        assertNotNull(openOidcSession(seal(renewAt = now.epochSecond + 1, sessionExp = now.epochSecond + 2), codec, clock))
        assertNull(openOidcSession(seal(renewAt = now.epochSecond), codec, clock))
        assertNull(openOidcSession(seal(sessionExp = now.epochSecond), codec, clock))
    }

    @Test
    fun `provider authenticates a valid session cookie but creates no authority row`() =
        testApplication {
            val directory = OidcAuthorityDirectory({ settings }, clock, repository)
            application {
                install(Authentication) {
                    oidcSessionProvider(settings, codec, clock)
                }
                routing {
                    authenticate("auth-oidc") {
                        get("/protected") { call.respondText(call.principal<UserIdPrincipal>()?.name ?: "none") }
                    }
                }
            }
            val response =
                client.get("/protected") {
                    header(HttpHeaders.Cookie, "${settings.cookieName}=${seal()}")
                }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("oidc:alice", response.bodyAsText())
            assertNull(directory.grantsFor("alice"), "a cookie whose principal has no row gets no grants")
            assertTrue(repository.loadConfirmedSince(0).isEmpty(), "a valid cookie writes no authority row")
        }

    @Test
    fun `provider authenticating a present entry keeps its claim values`() =
        testApplication {
            val directory = OidcAuthorityDirectory({ settings }, clock, repository)
            // An entry whose claim values differ from the cookie's: reseeding would overwrite them and grant.
            assertTrue(directory.confirm("alice", mapOf("groups" to setOf("admin"))))
            assertNull(directory.grantsFor("alice"))
            application {
                install(Authentication) {
                    oidcSessionProvider(settings, codec, clock)
                }
                routing {
                    authenticate("auth-oidc") {
                        get("/protected") { call.respondText(call.principal<UserIdPrincipal>()?.name ?: "none") }
                    }
                }
            }
            val response =
                client.get("/protected") {
                    header(HttpHeaders.Cookie, "${settings.cookieName}=${seal()}")
                }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("oidc:alice", response.bodyAsText())
            assertNull(directory.grantsFor("alice"), "the present entry's claim values are not overwritten by the cookie's")
            assertEquals(
                mapOf("groups" to setOf("admin")),
                repository.loadConfirmedSince(0).getValue("alice").first,
                "the cookie's claim values did not overwrite the row",
            )
        }

    @Test
    fun `provider refuses missing invalid and renew-lapsed cookies with 401`() =
        testApplication {
            val directory = OidcAuthorityDirectory({ settings }, clock, repository)
            application {
                install(Authentication) {
                    oidcSessionProvider(settings, codec, clock)
                }
                routing {
                    authenticate("auth-oidc") {
                        get("/protected") { call.respondText("ok") }
                    }
                }
            }
            assertEquals(HttpStatusCode.Unauthorized, client.get("/protected").status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.get("/protected") { header(HttpHeaders.Cookie, "${settings.cookieName}=invalid") }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get("/protected") {
                        header(HttpHeaders.Cookie, "${settings.cookieName}=${seal(renewAt = now.epochSecond)}")
                    }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get("/protected") {
                        header(HttpHeaders.Cookie, "${settings.cookieName}=${seal(sessionExp = now.epochSecond)}")
                    }.status,
            )
            assertNull(directory.grantsFor("alice"))
        }
}
