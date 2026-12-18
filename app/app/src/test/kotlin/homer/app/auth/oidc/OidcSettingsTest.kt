package homer.app.auth.oidc

import homer.app.models.Action
import homer.app.models.Grant
import homer.app.models.SameSiteMode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OidcSettingsTest {
    private fun settings(
        issuer: String = "https://idp.example.com",
        clientId: String = "homer-client",
        clientSecret: String = "client-secret-value",
        redirectUri: String = "https://homer.example.com/api/v1/auth/oidc/callback",
        access: OidcAccessRule = OidcAccessRule("groups", listOf("member")),
        mappings: List<OidcMapping> = listOf(OidcMapping("groups", "member", grants = listOf(Grant(listOf("a"), listOf(Action.READ))))),
        sessionSecret: String = "s".repeat(40),
        sessionSecretPrevious: String? = "p".repeat(40),
        displayName: String = "Sign in",
        scopes: List<String> = listOf("openid", "profile"),
        authParams: Map<String, String> = mapOf("prompt" to "consent"),
        principalClaim: String = "sub",
        cookieName: String = "homer_oidc_session",
        cookieSecure: Boolean = true,
        cookieSameSite: SameSiteMode = SameSiteMode.LAX,
        refreshIntervalSec: Int = 60,
        refreshGraceSec: Int = 0,
        sessionMaxAgeMin: Int = 720,
    ): OidcSettings =
        OidcSettings(
            issuer = issuer,
            clientId = clientId,
            clientSecret = clientSecret,
            redirectUri = redirectUri,
            access = access,
            mappings = mappings,
            sessionSecret = sessionSecret,
            sessionSecretPrevious = sessionSecretPrevious,
            displayName = displayName,
            scopes = scopes,
            authParams = authParams,
            principalClaim = principalClaim,
            claimsFrom = OidcClaimsSource.ID_TOKEN,
            cookieName = cookieName,
            cookieSecure = cookieSecure,
            cookieSameSite = cookieSameSite,
            refreshIntervalSec = refreshIntervalSec,
            refreshGraceSec = refreshGraceSec,
            sessionMaxAgeMin = sessionMaxAgeMin,
        )

    private fun denied(block: () -> OidcSettings) {
        assertFailsWith<IllegalArgumentException> { block() }
    }

    @Test
    fun `issuer must be https or loopback http`() {
        denied { settings(issuer = "http://idp.example.com") }
        denied { settings(issuer = "ftp://idp.example.com") }
        denied { settings(issuer = "https://") }
        assertNotNull(settings(issuer = "http://localhost:8080"))
        assertNotNull(settings(issuer = "http://127.0.0.1:8080"))
        assertNotNull(settings(issuer = "https://idp.example.com"))
    }

    @Test
    fun `clientId must not be blank`() {
        denied { settings(clientId = " ") }
    }

    @Test
    fun `clientSecret must not be blank`() {
        denied { settings(clientSecret = "") }
    }

    @Test
    fun `sessionSecret must not be blank`() {
        denied { settings(sessionSecret = "") }
    }

    @Test
    fun `displayName must not be blank`() {
        denied { settings(displayName = " ") }
    }

    @Test
    fun `cookieName must not be blank`() {
        denied { settings(cookieName = "") }
    }

    @Test
    fun `principalClaim must not be blank`() {
        denied { settings(principalClaim = " ") }
    }

    @Test
    fun `redirectUri must be an absolute http(s) URL`() {
        denied { settings(redirectUri = "/api/v1/auth/oidc/callback") }
        denied { settings(redirectUri = "ftp://homer.example.com/cb") }
        denied { settings(redirectUri = "https://") }
    }

    @Test
    fun `mappings must not be empty`() {
        denied { settings(mappings = emptyList()) }
    }

    @Test
    fun `scopes must contain openid`() {
        denied { settings(scopes = listOf("profile", "email")) }
    }

    @Test
    fun `authParams must not override a reserved authorization parameter`() {
        val reserved =
            listOf(
                "response_type",
                "client_id",
                "redirect_uri",
                "scope",
                "state",
                "nonce",
                "code_challenge",
                "code_challenge_method",
                "STATE",
            )
        reserved.forEach { name ->
            denied { settings(authParams = mapOf(name to "x")) }
        }
        assertNotNull(settings(authParams = mapOf("acr_values" to "loa-2")))
    }

    @Test
    fun `refreshIntervalSec must be at least 60`() {
        denied { settings(refreshIntervalSec = 59) }
        assertNotNull(settings(refreshIntervalSec = 60))
    }

    @Test
    fun `refreshGraceSec must not be negative`() {
        denied { settings(refreshGraceSec = -1) }
        assertNotNull(settings(refreshGraceSec = 0))
    }

    @Test
    fun `sessionMaxAgeMin must be positive`() {
        denied { settings(sessionMaxAgeMin = 0) }
        denied { settings(sessionMaxAgeMin = -5) }
    }

    @Test
    fun `cookieSameSite NONE requires cookieSecure`() {
        denied { settings(cookieSameSite = SameSiteMode.NONE, cookieSecure = false) }
        assertNotNull(settings(cookieSameSite = SameSiteMode.NONE, cookieSecure = true))
    }

    @Test
    fun `toString redacts the client and session secrets`() {
        val text = settings().toString()
        assertFalse(text.contains("client-secret-value"))
        assertFalse(text.contains("s".repeat(40)))
        assertFalse(text.contains("p".repeat(40)))
        assertTrue(text.contains("clientSecret=***"))
        assertTrue(text.contains("sessionSecret=***"))
        assertTrue(text.contains("sessionSecretPrevious=***"))
        val plain = settings(sessionSecretPrevious = null).toString()
        assertTrue(plain.contains("sessionSecretPrevious=,"))
    }

    @Test
    fun `an https issuer never sets allowInsecureHttp on the client settings`() {
        val client = settings(issuer = "https://idp.example.com").toClientSettings()
        assertFalse(client.allowInsecureHttp)
        assertEquals("https://idp.example.com", client.issuer)
    }

    @Test
    fun `a loopback http issuer sets allowInsecureHttp on the client settings`() {
        assertTrue(settings(issuer = "http://localhost:8080").toClientSettings().allowInsecureHttp)
        assertTrue(settings(issuer = "http://127.0.0.1:8080").toClientSettings().allowInsecureHttp)
    }
}
