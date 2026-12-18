package homer.app.routes

import homer.app.apiJson
import homer.app.auth.installPasswordSessions
import homer.app.auth.oidc.OidcRouteWiring
import homer.app.configureStatusPages
import homer.app.infra.PasswordVerifier
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import homer.app.models.OidcSettings
import homer.app.models.PasswordUserConfig
import homer.app.models.Server
import homer.app.services.Authorizer
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `GET /api/v1/auth/methods`: public discovery of the interactive login methods this instance offers. */
class AuthMethodsRouteTest {
    private val passwordScheme =
        AuthConfig.Password(
            users = mapOf("alice" to PasswordUserConfig(passwordHash = PasswordVerifier().hash("pw", cost = 4), role = "admin")),
            sessionSecret = "auth-methods-session-secret-aaaaaaaa",
            cookieSecure = false,
            bcryptCost = 4,
        )

    private val oidcSettings =
        OidcSettings(
            issuer = "https://idp.example.com/realms/homer",
            clientId = "homer-console",
            clientSecret = "client-secret-canary",
            redirectUri = "https://homer.example.com/api/v1/auth/oidc/callback",
            access = OidcAccessRule("groups", listOf("member")),
            mappings = listOf(OidcMapping("groups", "member", role = "admin")),
            sessionSecret = "session-secret-canary-0123456789abcdef",
            displayName = "Company SSO",
        )

    private fun ApplicationTestBuilder.mount(
        password: Boolean,
        oidc: OidcSettings?,
    ) {
        val config =
            AppConfig(
                server =
                    Server(
                        apiAuth = AuthConfig.Unsecured,
                        corsAllowedOrigins = listOf("http://localhost:5173"),
                    ),
                agentsSearchPath = "unused",
                workspaceRootPath = "unused",
                databasePath = "unused",
            )
        val scheme = password.takeIf { it }?.let { passwordScheme }
        val wiring =
            oidc?.let { settings ->
                mockk<OidcRouteWiring> {
                    every { this@mockk.settings } returns settings
                }
            }
        val deps =
            mockk<ApiDeps>(relaxed = true) {
                every { this@mockk.config } returns config
                every { authorizer } returns Authorizer.from(config)
                every { passwordScheme } returns scheme
                every { bearerScheme } returns null
                every { passwordVerifier } returns PasswordVerifier()
                every { isDraining } returns AtomicBoolean(false)
                every { this@mockk.oidc } returns wiring
            }
        application {
            scheme?.let { installPasswordSessions(it) }
            configureStatusPages()
            install(RateLimit) {
                register(RateLimitName("login")) { rateLimiter(limit = 100, refillPeriod = 60.seconds) }
                register(RateLimitName("oidc-login")) { rateLimiter(limit = 100, refillPeriod = 60.seconds) }
            }
            routing {
                install(ContentNegotiation) { json(apiJson) }
                apiV1UnsecuredRoutes(deps)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.methods(): Pair<HttpStatusCode, JsonObject> {
        val response = client.get("/api/v1/auth/methods")
        return response.status to apiJson.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    @Test
    fun `auth methods lists password and the oidc label and nothing else`() =
        testApplication {
            mount(password = true, oidc = oidcSettings)
            val (status, body) = methods()
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(setOf("password", "oidc"), body.keys)
            assertEquals(JsonPrimitive(true), body["password"])
            val oidc = assertIs<JsonObject>(body["oidc"])
            assertEquals(setOf("label"), oidc.keys)
            assertEquals(JsonPrimitive("Company SSO"), oidc["label"])
            val text = body.toString()
            listOf("idp.example.com", "homer-console", "client-secret-canary", "session-secret-canary").forEach {
                assertFalse(it in text, "auth methods must not expose provider details: $text")
            }
        }

    @Test
    fun `auth methods without oidc answers null`() =
        testApplication {
            mount(password = true, oidc = null)
            val (status, body) = methods()
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(setOf("password", "oidc"), body.keys)
            assertEquals(JsonPrimitive(true), body["password"])
            assertTrue("oidc" in body, "oidc must be present as an explicit null")
            assertIs<JsonNull>(body["oidc"])
        }

    @Test
    fun `auth methods is public and answers 200 with no credentials`() =
        testApplication {
            mount(password = false, oidc = oidcSettings)
            val (status, body) = methods()
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(setOf("password", "oidc"), body.keys)
            assertEquals(JsonPrimitive(false), body["password"])
            assertEquals(setOf("label"), assertIs<JsonObject>(body["oidc"]).keys)
        }

    @Test
    fun `auth methods answers 200 in unsecured mode with no interactive methods`() =
        testApplication {
            mount(password = false, oidc = null)
            val (status, body) = methods()
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(setOf("password", "oidc"), body.keys)
            assertEquals(JsonPrimitive(false), body["password"])
            assertIs<JsonNull>(body["oidc"])
        }
}
