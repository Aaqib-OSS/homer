package homer.app.models

import com.charleskorn.kaml.Yaml
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuthConfigOidcTest {
    private val json =
        Json {
            isLenient = true
            encodeDefaults = true
        }

    private fun validYaml(
        issuer: String = "\"https://idp.example.com\"",
        clientId: String = "\"homer-client\"",
        clientSecret: String = "\"client-secret-value\"",
        redirectUri: String = "\"https://homer.example.com/api/v1/auth/oidc/callback\"",
        access: String = "  access:\n    claim: groups\n    anyOf: [member]",
        mappings: String = "  mappings:\n    - claim: groups\n      value: member\n      role: admin",
        sessionSecret: String = "\"session-secret-value\"",
        extra: String = "",
    ): String =
        buildString {
            appendLine("apiAuth: !<oidc>")
            appendLine("  issuer: $issuer")
            appendLine("  clientId: $clientId")
            appendLine("  clientSecret: $clientSecret")
            appendLine("  redirectUri: $redirectUri")
            appendLine(access)
            appendLine(mappings)
            appendLine("  sessionSecret: $sessionSecret")
            if (extra.isNotBlank()) appendLine(extra)
        }.trimEnd()

    private fun parseYaml(yaml: String): AuthConfig.Oidc {
        val parsed = Yaml.default.decodeFromString(Server.serializer(), yaml).apiAuth
        assertTrue(parsed is AuthConfig.Oidc, "expected AuthConfig.Oidc, got $parsed")
        return parsed
    }

    @Test
    fun `YAML oidc tag round-trips with defaults and accessToken claims source`() {
        val parsed =
            parseYaml(
                validYaml(
                    extra =
                        """
                        |  claimsFrom: accessToken
                        |  displayName: "Company SSO"
                        |  scopes: [openid, offline_access]
                        |  authParams:
                        |    access_type: offline
                        |  principalClaim: preferred_username
                        |  cookieName: homer_sso
                        |  cookieSecure: false
                        |  cookieSameSite: lax
                        |  refreshIntervalSec: 120
                        |  refreshGraceSec: 30
                        |  sessionMaxAgeMin: 60
                        """.trimMargin(),
                ),
            )
        assertEquals("https://idp.example.com", parsed.issuer)
        assertEquals("homer-client", parsed.clientId)
        assertEquals("client-secret-value", parsed.clientSecret)
        assertEquals("https://homer.example.com/api/v1/auth/oidc/callback", parsed.redirectUri)
        assertEquals(listOf("member"), parsed.access.anyOf)
        assertEquals(OidcMapping("groups", "member", role = "admin"), parsed.mappings.single())
        assertEquals("session-secret-value", parsed.sessionSecret)
        assertEquals("Company SSO", parsed.displayName)
        assertEquals(listOf("openid", "offline_access"), parsed.scopes)
        assertEquals(mapOf("access_type" to "offline"), parsed.authParams)
        assertEquals("preferred_username", parsed.principalClaim)
        assertEquals(OidcClaimsSource.ACCESS_TOKEN, parsed.claimsFrom)
        assertEquals("homer_sso", parsed.cookieName)
        assertFalse(parsed.cookieSecure)
        assertEquals(SameSiteMode.LAX, parsed.cookieSameSite)
        assertEquals(120, parsed.refreshIntervalSec)
        assertEquals(30, parsed.refreshGraceSec)
        assertEquals(60, parsed.sessionMaxAgeMin)
        val settings = parsed.toSettings()
        assertEquals(parsed.issuer, settings.issuer)
        assertEquals(parsed.mappings, settings.mappings)
        assertEquals(parsed.claimsFrom, settings.claimsFrom)
        assertEquals(parsed.sessionSecretPrevious, settings.sessionSecretPrevious)
    }

    @Test
    fun `YAML oidc tag applies every default`() {
        val parsed = parseYaml(validYaml())
        assertEquals(null, parsed.sessionSecretPrevious)
        assertEquals("Sign in with SSO", parsed.displayName)
        assertEquals(listOf("openid", "profile", "email"), parsed.scopes)
        assertTrue(parsed.authParams.isEmpty())
        assertEquals("sub", parsed.principalClaim)
        assertEquals(OidcClaimsSource.ID_TOKEN, parsed.claimsFrom)
        assertEquals("homer_oidc_session", parsed.cookieName)
        assertTrue(parsed.cookieSecure)
        assertEquals(SameSiteMode.LAX, parsed.cookieSameSite)
        assertEquals(600, parsed.refreshIntervalSec)
        assertEquals(600, parsed.refreshGraceSec)
        assertEquals(720, parsed.sessionMaxAgeMin)
    }

    @Test
    fun `JSON oidc discriminator round-trips including accessToken`() {
        val input =
            """
            {
              "type": "oidc",
              "issuer": "https://idp.example.com",
              "clientId": "homer-client",
              "clientSecret": "@SYSENV:OIDC_CLIENT_SECRET",
              "redirectUri": "https://homer.example.com/api/v1/auth/oidc/callback",
              "access": {"claim": "groups", "anyOf": ["member"]},
              "mappings": [
                {"claim": "groups", "value": "member", "grants": [{"agents": ["alpha"], "actions": ["read"]}]}
              ],
              "sessionSecret": "@SYSENV:HOMER_OIDC_SESSION_SECRET",
              "claimsFrom": "accessToken",
              "cookieSecure": false
            }
            """.trimIndent()
        val parsed = json.decodeFromString(AuthConfig.serializer(), input)
        assertTrue(parsed is AuthConfig.Oidc, "expected AuthConfig.Oidc, got $parsed")
        assertEquals(OidcClaimsSource.ACCESS_TOKEN, parsed.claimsFrom)
        assertEquals("homer-client", parsed.clientId)
        assertEquals("Sign in with SSO", parsed.displayName)
        val encoded = json.encodeToString(AuthConfig.serializer(), parsed)
        assertTrue("\"type\":\"oidc\"" in encoded, encoded)
        assertTrue("\"claimsFrom\":\"accessToken\"" in encoded, encoded)
        assertEquals(parsed, json.decodeFromString(AuthConfig.serializer(), encoded))
    }

    @Test
    fun `YAML config per OidcSettings init rule fails to parse`() {
        val cases =
            listOf(
                "issuer not https or loopback" to validYaml(issuer = "\"http://idp.example.com\""),
                "issuer invalid" to validYaml(issuer = "\"not a url\""),
                "blank clientId" to validYaml(clientId = "\"  \""),
                "blank clientSecret" to validYaml(clientSecret = "\" \""),
                "blank sessionSecret" to validYaml(sessionSecret = "\"\""),
                "blank displayName" to validYaml(extra = "  displayName: \" \""),
                "blank cookieName" to validYaml(extra = "  cookieName: \" \""),
                "blank principalClaim" to validYaml(extra = "  principalClaim: \" \""),
                "relative redirectUri" to validYaml(redirectUri = "\"/api/v1/auth/oidc/callback\""),
                "non-http redirectUri" to validYaml(redirectUri = "\"ftp://homer.example.com/cb\""),
                "empty mappings" to validYaml(mappings = "  mappings: []"),
                "scopes missing openid" to validYaml(extra = "  scopes: [profile, email]"),
                "reserved authParams key" to validYaml(extra = "  authParams:\n    response_type: token"),
                "refreshIntervalSec under 60" to validYaml(extra = "  refreshIntervalSec: 59"),
                "negative refreshGraceSec" to validYaml(extra = "  refreshGraceSec: -1"),
                "non-positive sessionMaxAgeMin" to validYaml(extra = "  sessionMaxAgeMin: 0"),
                "SameSite none without secure" to
                    validYaml(extra = "  cookieSecure: false\n  cookieSameSite: none"),
                "blank access claim" to validYaml(access = "  access:\n    claim: \" \"\n    anyOf: [member]"),
                "blank access claim segment" to validYaml(access = "  access:\n    claim: groups..roles\n    anyOf: [member]"),
                "empty access anyOf" to validYaml(access = "  access:\n    claim: groups\n    anyOf: []"),
                "blank access anyOf value" to validYaml(access = "  access:\n    claim: groups\n    anyOf: [\" \"]"),
                "blank mapping claim" to
                    validYaml(mappings = "  mappings:\n    - claim: \" \"\n      value: member\n      role: admin"),
                "blank mapping claim segment" to
                    validYaml(mappings = "  mappings:\n    - claim: groups..roles\n      value: member\n      role: admin"),
                "blank mapping value" to
                    validYaml(mappings = "  mappings:\n    - claim: groups\n      value: \" \"\n      role: admin"),
                "mapping role not admin" to
                    validYaml(mappings = "  mappings:\n    - claim: groups\n      value: member\n      role: operator"),
                "mapping without role or grants" to
                    validYaml(mappings = "  mappings:\n    - claim: groups\n      value: member"),
            )
        cases.forEach { (name, yaml) ->
            val ex = assertFailsWith<Exception>("$name: expected the config to be rejected") { parseYaml(yaml) }
            assertNotNull(ex.message, "$name: exception must carry a reason")
        }
    }

    @Test
    fun `oidc parse errors name the rule and never echo a secret`() {
        val clientSecret = "client-secret-canary-12345"
        val sessionSecret = "session-secret-canary-12345"
        val previous = "previous-secret-canary-12345"
        val yaml =
            validYaml(
                clientSecret = "\"$clientSecret\"",
                sessionSecret = "\"$sessionSecret\"",
                issuer = "\"http://idp.example.com\"",
                extra = "  sessionSecretPrevious: \"$previous\"",
            )
        val ex = assertFailsWith<Exception> { parseYaml(yaml) }
        val messages = generateSequence<Throwable>(ex) { it.cause }.mapNotNull { it.message }.joinToString("\n")
        assertTrue("OidcSettings.issuer" in messages, messages)
        listOf(clientSecret, sessionSecret, previous).forEach {
            assertFalse(it in messages, "an init error echoed a secret: $messages")
        }
    }

    @Test
    fun `Oidc toString redacts clientSecret and both session secrets`() {
        val oidc =
            AuthConfig.Oidc(
                issuer = "https://idp.example.com",
                clientId = "homer-client",
                clientSecret = "client-secret-canary",
                redirectUri = "https://homer.example.com/api/v1/auth/oidc/callback",
                access = OidcAccessRule("groups", listOf("member")),
                mappings = listOf(OidcMapping("groups", "member", role = "admin")),
                sessionSecret = "session-secret-canary",
                sessionSecretPrevious = "previous-secret-canary",
            )
        val text = oidc.toString()
        listOf("client-secret-canary", "session-secret-canary", "previous-secret-canary").forEach {
            assertFalse(it in text, "toString leaked $it: $text")
        }
        assertTrue("***" in text, text)
        assertTrue("issuer=https://idp.example.com" in text, text)
        assertTrue("clientId=homer-client" in text, text)
        val plain =
            AuthConfig.Oidc(
                issuer = "https://idp.example.com",
                clientId = "homer-client",
                clientSecret = "client-secret-canary",
                redirectUri = "https://homer.example.com/api/v1/auth/oidc/callback",
                access = OidcAccessRule("groups", listOf("member")),
                mappings = listOf(OidcMapping("groups", "member", role = "admin")),
                sessionSecret = "session-secret-canary",
            )
        assertTrue("sessionSecretPrevious=," in plain.toString())
    }

    @Test
    fun `Combined accepts one Oidc alongside other schemes and rejects two`() {
        val oidc =
            AuthConfig.Oidc(
                issuer = "https://idp.example.com",
                clientId = "homer-client",
                clientSecret = "client-secret",
                redirectUri = "https://homer.example.com/api/v1/auth/oidc/callback",
                access = OidcAccessRule("groups", listOf("member")),
                mappings = listOf(OidcMapping("groups", "member", role = "admin")),
                sessionSecret = "session-secret",
            )
        AuthConfig.Combined(listOf(AuthConfig.Bearer(emptyMap()), oidc))
        val ex = assertFailsWith<IllegalArgumentException> { AuthConfig.Combined(listOf(oidc, oidc)) }
        assertTrue("one Oidc" in (ex.message ?: ""), ex.message)
    }

    @Test
    fun `Bearer rejects the reserved oidc prefix with the session message shape`() {
        val ex =
            assertFailsWith<IllegalArgumentException> {
                AuthConfig.Bearer(tokens = mapOf("oidc:x" to TokenConfig(token = "t")))
            }
        assertEquals(
            "AuthConfig.Bearer token key 'oidc:x' must not start with the reserved 'oidc:' prefix " +
                "(claimed by OIDC login principals; see ADR-0120).",
            ex.message,
        )
    }
}
