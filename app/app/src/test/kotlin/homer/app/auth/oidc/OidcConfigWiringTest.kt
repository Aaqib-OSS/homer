package homer.app.auth.oidc

import com.charleskorn.kaml.Yaml
import homer.app.ResetDrainingExtension
import homer.app.apiJson
import homer.app.auth.CSRF_HEADER
import homer.app.configureServer
import homer.app.models.Action
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.Grant
import homer.app.models.LangfuseConfig
import homer.app.models.MeResponse
import homer.app.models.OpenTelemetryExport
import homer.app.models.RateLimitConfig
import homer.app.models.Server
import homer.app.models.flattenAuthSchemes
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.setCookie
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.OAuth2Config
import no.nav.security.mock.oauth2.token.DefaultOAuth2TokenCallback
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.net.http.HttpClient as JavaHttpClient
import java.net.http.HttpRequest as JavaHttpRequest
import java.net.http.HttpResponse as JavaHttpResponse

/** The `!<oidc>` scheme parsed from operator YAML drives the real server wiring end to end (ADR-0120). */
@ExtendWith(ResetDrainingExtension::class)
class OidcConfigWiringTest {
    @TempDir
    lateinit var agentsDir: File

    @TempDir
    lateinit var workspaceDir: File

    private var idpServer: MockOAuth2Server? = null
    private val javaHttp: JavaHttpClient = JavaHttpClient.newBuilder().followRedirects(JavaHttpClient.Redirect.NEVER).build()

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
    }

    private fun idp(): MockOAuth2Server =
        idpServer ?: MockOAuth2Server(OAuth2Config(rotateRefreshToken = true)).also {
            it.start()
            idpServer = it
        }

    private fun serverYaml(
        issuer: String,
        oidc: Boolean,
    ): String {
        val oidcBlock =
            if (oidc) {
                """
                |    - !<oidc>
                |      issuer: $issuer
                |      clientId: $CLIENT_ID
                |      clientSecret: $CLIENT_SECRET
                |      redirectUri: $REDIRECT_URI
                |      access:
                |        claim: groups
                |        anyOf: [member]
                |      mappings:
                |        - claim: groups
                |          value: member
                |          grants:
                |            - agents: [alpha]
                |              actions: [read]
                |      sessionSecret: $SESSION_SECRET
                |      cookieSecure: false
                |      sessionMaxAgeMin: 30
                """.trimMargin()
            } else {
                ""
            }
        return """
            |corsAllowedOrigins: [$ALLOWED_ORIGIN]
            |rateLimit: {limit: 1000, refillPeriod: 60}
            |perCallerRateLimit: {limit: 1000, refillPeriod: 60}
            |loginRateLimit: {limit: 1000, refillPeriod: 60}
            |apiAuth: !<combined>
            |  schemes:
            |    - !<bearer>
            |      tokens:
            |        operator:
            |          token: $BEARER_TOKEN
            |          grants:
            |            - agents: [beta]
            |              actions: [read]
            |$oidcBlock
            """.trimMargin()
    }

    private fun appConfig(server: Server): AppConfig =
        AppConfig(
            server = server,
            agentsSearchPath = agentsDir.absolutePath,
            workspaceRootPath = workspaceDir.absolutePath,
            databasePath = File(workspaceDir, "homer.db").absolutePath,
            langfuse = LangfuseConfig(serverUrl = "http://localhost:9", publicKey = "pk-test", secretKey = "sk-test"),
            openTelemetryExport = OpenTelemetryExport.LOG,
        )

    private fun parseServer(yaml: String): Server = Yaml.default.decodeFromString(Server.serializer(), yaml)

    @Test
    fun `a config with the oidc YAML tag signs a user in end to end`() =
        testApplication {
            val server = idp()
            server.enqueueCallback(
                DefaultOAuth2TokenCallback(
                    issuerId = ISSUER_ID,
                    subject = "alice",
                    audience = listOf(CLIENT_ID),
                    claims = mapOf("groups" to listOf("member")),
                    expiry = 3600,
                ),
            )
            val parsed = parseServer(serverYaml(server.issuerUrl(ISSUER_ID).toString(), oidc = true))
            val oidc = flattenAuthSchemes(parsed.apiAuth).filterIsInstance<AuthConfig.Oidc>().single()
            assertEquals(server.issuerUrl(ISSUER_ID).toString(), oidc.issuer)
            assertEquals("Sign in with SSO", oidc.displayName)
            application { configureServer(appConfig(parsed)) }

            val client = createClient { followRedirects = false }
            val methods = client.get("/api/v1/auth/methods")
            assertEquals(HttpStatusCode.OK, methods.status)
            val methodsBody = apiJson.parseToJsonElement(methods.bodyAsText()).jsonObject
            assertEquals(false, methodsBody["password"]!!.jsonPrimitive.content.toBoolean())
            assertEquals("Sign in with SSO", methodsBody["oidc"]!!.jsonObject["label"]!!.jsonPrimitive.content)

            val login = awaitLoginReady(client)
            assertEquals(HttpStatusCode.Found, login.status)
            val location = assertNotNull(login.headers[HttpHeaders.Location])
            assertTrue(location.startsWith(server.authorizationEndpointUrl(ISSUER_ID).toString()))
            val state = queryParams(URI(location)).getValue("state").single()
            val stateCookie = setCookieNamed(login, "${oidc.cookieName}_state")
            val code = authorizationCode(location, state)
            val callback =
                client.get("/api/v1/auth/oidc/callback") {
                    parameter("state", state)
                    parameter("code", code)
                    header(HttpHeaders.Cookie, "${oidc.cookieName}_state=${stateCookie.value}")
                }
            assertEquals(HttpStatusCode.Found, callback.status)
            assertEquals(resultRedirect(RETURN_TO, "login", "ok"), callback.headers[HttpHeaders.Location])
            val session = setCookieNamed(callback, oidc.cookieName)
            val authCookie = "${oidc.cookieName}=${session.value}"

            val me =
                apiJson.decodeFromString(
                    MeResponse.serializer(),
                    client.get("/api/v1/auth/me") { header(HttpHeaders.Cookie, authCookie) }.bodyAsText(),
                )
            assertEquals("alice", me.username)
            assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), me.grants)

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
    fun `a config without oidc mounts no oidc routes`() =
        testApplication {
            val parsed = parseServer(serverYaml("https://idp.example.com", oidc = false))
            assertTrue(flattenAuthSchemes(parsed.apiAuth).none { it is AuthConfig.Oidc })
            application { configureServer(appConfig(parsed)) }
            val client = createClient { followRedirects = false }
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }.status,
            )
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/auth/oidc/callback").status)
            val methods = client.get("/api/v1/auth/methods")
            assertEquals(HttpStatusCode.OK, methods.status)
            val body = apiJson.parseToJsonElement(methods.bodyAsText()).jsonObject
            assertEquals(listOf("password", "oidc"), body.keys.toList())
            assertEquals("false", body["password"]!!.jsonPrimitive.content)
            assertTrue(body["oidc"] is kotlinx.serialization.json.JsonNull, methods.bodyAsText())
            val agents =
                client.get("/api/v1/agents") {
                    header(HttpHeaders.Authorization, "Bearer $BEARER_TOKEN")
                }
            assertEquals(HttpStatusCode.OK, agents.status)
        }

    private suspend fun ApplicationTestBuilder.awaitLoginReady(client: HttpClient): HttpResponse {
        repeat(40) {
            val response = client.get("/api/v1/auth/oidc/login") { parameter("returnTo", RETURN_TO) }
            if (response.status != HttpStatusCode.ServiceUnavailable) return response
            delay(25)
        }
        error("OIDC login stayed 503")
    }

    private fun authorizationCode(
        location: String,
        expectedState: String,
    ): String {
        val request = JavaHttpRequest.newBuilder(URI(location)).GET().build()
        val response: JavaHttpResponse<String> = javaHttp.send(request, JavaHttpResponse.BodyHandlers.ofString())
        assertEquals(302, response.statusCode())
        val params = queryParams(URI(response.headers().firstValue("location").orElseThrow()))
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

    private companion object {
        const val ISSUER_ID = "test-issuer"
        const val CLIENT_ID = "homer-client"
        const val CLIENT_SECRET = "client-secret-value"
        const val SESSION_SECRET = "ssssssssssssssssssssssssssssssssssssssss"
        const val REDIRECT_URI = "http://localhost/api/v1/auth/oidc/callback"
        const val ALLOWED_ORIGIN = "http://localhost:5173"
        const val RETURN_TO = "$ALLOWED_ORIGIN/agents?tab=all#top"
        const val BEARER_TOKEN = "operator-token-value"
    }
}
