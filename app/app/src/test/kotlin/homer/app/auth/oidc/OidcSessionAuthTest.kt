package homer.app.auth.oidc

import homer.app.fixtures.PersistenceTestSupport
import homer.app.models.Action
import homer.app.models.Grant
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import homer.app.models.OidcSettings
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.OidcAuthorityRepository
import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.printableAscii
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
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
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
        graceUntil: Long? = null,
    ): String =
        codec.seal(
            OidcSessionPayload(
                principal = principal,
                sub = "sub-1",
                claimValues = mapOf("groups" to setOf("member")),
                refreshToken = "refresh-token-value",
                renewAt = renewAt,
                graceUntil = graceUntil,
                sessionExp = sessionExp,
            ),
            OidcSessionPayload.serializer(),
            OidcCookiePurpose.SESSION,
        )

    private fun wiring(directory: OidcAuthorityDirectory): OidcRouteWiring =
        OidcRouteWiring(settings, codec, mockk<OidcProviderClient>(), directory, clock)

    private fun check(cookie: String?): OidcSessionCheck = openOidcSession(cookie, codec, clock, settings.refreshGraceSec)

    private fun payload(
        renewAt: Long,
        sessionExp: Long,
        graceUntil: Long? = null,
    ): OidcSessionPayload =
        OidcSessionPayload(
            principal = "alice",
            sub = "sub-1",
            claimValues = mapOf("groups" to setOf("member")),
            refreshToken = "refresh-token-value",
            renewAt = renewAt,
            graceUntil = graceUntil,
            sessionExp = sessionExp,
        )

    private suspend fun admittedDeadline(
        cookie: String,
        refresh: () -> OidcTokenResult = { throw OidcFailure.Unavailable("IdP unreachable") },
    ): Long {
        val idp = mockk<OidcProviderClient>()
        coEvery { idp.refresh(any(), any()) } answers { refresh() }
        val directory = OidcAuthorityDirectory({ settings }, clock, repository)
        val wiring = OidcRouteWiring(settings, codec, idp, directory, clock)
        return assertIs<OidcSessionResolution.Admitted>(resolveOidcSession(wiring, cookie)).deadline
    }

    @Test
    fun `openOidcSession splits valid due for renewal and invalid cookies`() {
        assertFalse((check(null) as OidcSessionCheck.Invalid).clearCookie)
        assertFalse((check("") as OidcSessionCheck.Invalid).clearCookie)
        assertFalse((check("not-a-cookie") as OidcSessionCheck.Invalid).clearCookie)
        assertIs<OidcSessionCheck.Valid>(check(seal()))
        assertIs<OidcSessionCheck.Valid>(check(seal(renewAt = now.epochSecond + 1, sessionExp = now.epochSecond + 2)))
        assertIs<OidcSessionCheck.DueForRenewal>(check(seal(renewAt = now.epochSecond)))
        assertIs<OidcSessionCheck.DueForRenewal>(check(seal(renewAt = now.epochSecond - 1)))
        assertFalse((check(seal(sessionExp = now.epochSecond)) as OidcSessionCheck.Invalid).clearCookie)
        assertFalse(
            (check(seal(renewAt = now.epochSecond - 10, sessionExp = now.epochSecond)) as OidcSessionCheck.Invalid).clearCookie,
        )
    }

    @Test
    fun `openOidcSession bounds graceUntil and rejects past grace`() {
        val grace = settings.refreshGraceSec.toLong()
        val renewAt = now.epochSecond - 10
        assertIs<OidcSessionCheck.DueForRenewal>(check(seal(renewAt = renewAt, graceUntil = renewAt + grace)))
        assertFalse(
            (check(seal(renewAt = renewAt, graceUntil = renewAt + grace + 1)) as OidcSessionCheck.Invalid).clearCookie,
        )
        val expiredGrace = check(seal(renewAt = now.epochSecond - grace, graceUntil = now.epochSecond))
        assertTrue((expiredGrace as OidcSessionCheck.Invalid).clearCookie)
        val pastGrace = check(seal(renewAt = now.epochSecond - 20, graceUntil = now.epochSecond - 1))
        assertTrue((pastGrace as OidcSessionCheck.Invalid).clearCookie)
        assertIs<OidcSessionCheck.Valid>(check(seal(renewAt = now.epochSecond + 10, graceUntil = now.epochSecond - 1)))
    }

    @Test
    fun `openOidcSession refuses arbitrary malformed cookie strings as Invalid without clear`() =
        runTest {
            checkAll(Arb.string(0..100, Codepoint.printableAscii())) { raw ->
                assertEquals(OidcSessionCheck.Invalid(), check(raw))
            }
        }

    @Test
    fun `openOidcSession classifies an untampered payload by the same bounds it seals`() =
        runTest {
            val grace = settings.refreshGraceSec.toLong()
            checkAll(
                Arb.long(-1_000L..1_000L),
                Arb.long(-1_000L..1_000L),
                Arb.long(-1_000L..1_000L),
                Arb.long(-1_000L..grace + 1_000L).orNull(0.3),
            ) { renewDelta, sessionDelta, nowDelta, graceDelta ->
                val baseSec = now.epochSecond
                val currentSec = baseSec + nowDelta
                val currentClock = Clock.fixed(Instant.ofEpochSecond(currentSec), ZoneOffset.UTC)
                val renewAt = baseSec + renewDelta
                val sessionExp = baseSec + sessionDelta
                val graceUntil = graceDelta?.let { renewAt + it }
                val payload =
                    OidcSessionPayload(
                        principal = "alice",
                        sub = "sub-1",
                        claimValues = mapOf("groups" to setOf("member")),
                        refreshToken = "refresh-token-value",
                        renewAt = renewAt,
                        graceUntil = graceUntil,
                        sessionExp = sessionExp,
                    )
                val cookie = codec.seal(payload, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
                val expected =
                    when {
                        currentSec >= sessionExp -> OidcSessionCheck.Invalid(payload)
                        graceUntil != null && graceUntil > renewAt + grace -> OidcSessionCheck.Invalid(payload)
                        currentSec < renewAt -> OidcSessionCheck.Valid(payload)
                        graceUntil != null && currentSec >= graceUntil -> OidcSessionCheck.Invalid(payload, clearCookie = true)
                        else -> OidcSessionCheck.DueForRenewal(payload)
                    }
                val verdict = openOidcSession(cookie, codec, currentClock, settings.refreshGraceSec)
                assertEquals(expected, verdict)
                if (verdict is OidcSessionCheck.Invalid && verdict.clearCookie) {
                    assertTrue(graceUntil != null && currentSec >= graceUntil && currentSec < sessionExp)
                }
            }
        }

    @Test
    fun `the session deadline is renewAt, graceUntil in grace, and never past sessionExp`() {
        val t = now.epochSecond
        assertEquals(t + 600, oidcSessionDeadline(payload(renewAt = t + 600, sessionExp = t + 3600)))
        assertEquals(t + 590, oidcSessionDeadline(payload(renewAt = t - 10, sessionExp = t + 3600, graceUntil = t + 590)))
        assertEquals(t + 100, oidcSessionDeadline(payload(renewAt = t + 600, sessionExp = t + 100)))
        assertEquals(t + 100, oidcSessionDeadline(payload(renewAt = t - 10, sessionExp = t + 100, graceUntil = t + 590)))
    }

    @Test
    fun `resolveOidcSession admits with the deadline of the valid renewed or graced session`() =
        runTest {
            val t = now.epochSecond
            val grace = settings.refreshGraceSec.toLong()
            val refreshed = { OidcTokenResult("sub-1", mapOf("sub" to "sub-1", "groups" to listOf("member")), "rotated") }
            assertEquals(t + 600, admittedDeadline(seal()))
            assertEquals(t + settings.refreshIntervalSec, admittedDeadline(seal(renewAt = t - 10), refreshed))
            assertEquals(t + 100, admittedDeadline(seal(renewAt = t - 10, sessionExp = t + 100), refreshed))
            assertEquals(t - 10 + grace, admittedDeadline(seal(renewAt = t - 10)))
            assertEquals(t + 100, admittedDeadline(seal(renewAt = t - 10, sessionExp = t + 100)))
        }

    @Test
    fun `provider authenticates a valid session cookie but creates no authority row`() =
        testApplication {
            val directory = OidcAuthorityDirectory({ settings }, clock, repository)
            application {
                install(Authentication) {
                    oidcSessionProvider(wiring(directory))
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
                    oidcSessionProvider(wiring(directory))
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
    fun `provider refuses missing invalid and expired cookies with 401`() =
        testApplication {
            val directory = OidcAuthorityDirectory({ settings }, clock, repository)
            application {
                install(Authentication) {
                    oidcSessionProvider(wiring(directory))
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
                        val raw = Base64.getUrlDecoder().decode(seal())
                        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
                        val tampered = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
                        header(HttpHeaders.Cookie, "${settings.cookieName}=$tampered")
                    }.status,
            )
            assertEquals(
                HttpStatusCode.Unauthorized,
                client
                    .get("/protected") {
                        header(HttpHeaders.Cookie, "${settings.cookieName}=${seal(sessionExp = now.epochSecond - 1)}")
                    }.status,
            )
            assertNull(directory.grantsFor("alice"))
        }
}
