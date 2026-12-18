package homer.app.auth.oidc

import homer.app.buildBearerProvider
import homer.app.infra.SseConnectionLimiter
import homer.app.models.Action
import homer.app.models.AuthConfig
import homer.app.models.Grant
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import homer.app.models.OidcSettings
import homer.app.models.TokenConfig
import homer.app.routes.StreamGate
import homer.app.routes.streamingRoute
import homer.app.services.Authorizer
import homer.app.services.ProcessEventBroadcaster
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.setCookie
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

class OidcSessionStreamTest {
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

    @Test
    fun `oidc SSE stream closes at renewAt`() =
        testApplication {
            val renewAt = NOW_SEC + settings.refreshIntervalSec
            mountStreams(clockBefore(renewAt))

            val (response, elapsed) = timedStream { cookie(sessionPayload(renewAt = renewAt)) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().startsWith(": ping"), "the stream opened before it closed")
            assertTrue(elapsed >= TIME_LEFT - TIMER_SLACK, "closed after $elapsed, before renewAt")
            assertTrue(response.setCookie().none { it.name == settings.cookieName }, "a valid session is not renewed")
        }

    @Test
    fun `bearer SSE stream is not closed by this rule`() =
        testApplication {
            mountStreams(clockBefore(NOW_SEC + settings.refreshIntervalSec))

            val closed =
                withTimeoutOrNull(TIME_LEFT * 4) {
                    client.get("/stream/agents") { header(HttpHeaders.Authorization, "Bearer $BEARER_TOKEN") }
                }

            assertNull(closed, "a bearer stream outlives the instant an OIDC stream on the same clock ends")
        }

    @Test
    fun `oidc SSE stream admitted in grace stays open until graceUntil`() =
        testApplication {
            val renewAt = NOW_SEC
            val graceUntil = renewAt + settings.refreshGraceSec
            val idp = mockk<OidcProviderClient>()
            coEvery { idp.refresh(any(), any()) } throws OidcFailure.Unavailable("IdP unreachable")
            mountStreams(clockBefore(graceUntil), idp)

            val (response, elapsed) = timedStream { cookie(sessionPayload(renewAt = renewAt)) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(elapsed >= TIME_LEFT - TIMER_SLACK, "closed after $elapsed, before graceUntil")
            val resealed = assertNotNull(response.setCookie().firstOrNull { it.name == settings.cookieName })
            val payload = assertNotNull(codec.open(resealed.value, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
            assertEquals(graceUntil, payload.graceUntil)
            assertEquals(renewAt, payload.renewAt)
        }

    private fun ApplicationTestBuilder.mountStreams(
        clock: Clock,
        idp: OidcProviderClient = mockk(),
    ) {
        val wiring = OidcRouteWiring(settings, codec, idp, mockk(), clock)
        val operator = TokenConfig(token = BEARER_TOKEN, grants = listOf(Grant(listOf("alpha"), listOf(Action.READ))))
        val bearer = AuthConfig.Bearer(tokens = mapOf("operator" to operator))
        val broadcaster = mockk<ProcessEventBroadcaster> { every { subscribe() } returns flow { awaitCancellation() } }
        application {
            install(Authentication) {
                buildBearerProvider(bearer)
                oidcSessionProvider(wiring)
            }
            routing {
                authenticate("auth-bearer", OIDC_PROVIDER_NAME) {
                    streamingRoute(
                        broadcaster = broadcaster,
                        logTailService = mockk(relaxed = true),
                        gate = StreamGate(Authorizer(emptyMap(), emptyMap(), enabled = false), SseConnectionLimiter(5, 5)),
                        processManager = mockk(relaxed = true),
                        llmEventStreamService = mockk(relaxed = true),
                    )
                }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.timedStream(request: HttpRequestBuilder.() -> Unit): Pair<HttpResponse, Duration> {
        val timed = measureTimedValue { withTimeout(STREAM_LIMIT) { client.get("/stream/agents", request) } }
        return timed.value to timed.duration
    }

    private fun HttpRequestBuilder.cookie(payload: OidcSessionPayload) {
        val sealed = codec.seal(payload, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        header(HttpHeaders.Cookie, "${settings.cookieName}=$sealed")
    }

    private fun sessionPayload(renewAt: Long): OidcSessionPayload =
        OidcSessionPayload(
            principal = "alice",
            sub = "sub-1",
            claimValues = mapOf("groups" to setOf("member")),
            refreshToken = "refresh-token-value",
            renewAt = renewAt,
            sessionExp = NOW_SEC + 3_600,
        )

    /** A clock [TIME_LEFT] before the epoch second [deadline]. */
    private fun clockBefore(deadline: Long): Clock =
        Clock.fixed(Instant.ofEpochSecond(deadline).minusMillis(TIME_LEFT.inWholeMilliseconds), ZoneOffset.UTC)

    private companion object {
        const val NOW_SEC = 1_767_225_600L
        const val BEARER_TOKEN = "operator-token-value"
        val TIME_LEFT = 400.milliseconds
        val TIMER_SLACK = 20.milliseconds
        val STREAM_LIMIT = 5.seconds
    }
}
