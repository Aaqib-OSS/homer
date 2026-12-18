package homer.app.auth.oidc

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.Resource
import com.nimbusds.jose.util.ResourceRetriever
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import homer.app.models.OidcClaimsSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class OidcTokenValidationTest {
    private val signingKey: RSAKey = RSAKeyGenerator(2048).keyID(KEY_ID).generate()
    private val otherKey: RSAKey = RSAKeyGenerator(2048).keyID(KEY_ID).generate()

    @Test
    fun `valid id token exposes subject and claims`() {
        val validation = validation()
        val result = runBlocking { validation.validateIdToken(sign(claims()), "nonce-1") }
        assertEquals("user-1", result.sub)
        assertEquals(listOf("admins"), result.claims["groups"])
    }

    @Test
    fun `id token without nonce validates on refresh`() {
        val validation = validation()
        val result = runBlocking { validation.validateIdToken(sign(claims(nonce = null)), null) }
        assertEquals("user-1", result.sub)
    }

    @Test
    fun `bad signature wrong issuer wrong audience and wrong nonce are rejected`() {
        val validation = validation()
        assertRejected("invalid ID token") { validation.validateIdToken(sign(claims(), key = otherKey), "nonce-1") }
        assertRejected("invalid ID token") { validation.validateIdToken(sign(claims(issuer = "https://other.example")), "nonce-1") }
        assertRejected("invalid ID token") { validation.validateIdToken(sign(claims(audience = listOf("other-client"))), "nonce-1") }
        assertRejected("invalid ID token") { validation.validateIdToken(sign(claims(nonce = "wrong")), "nonce-1") }
    }

    @Test
    fun `expired id token is rejected`() {
        val validation = validation()
        val expired = claims(expiration = Instant.now().minusSeconds(120))
        assertRejected("invalid ID token") { validation.validateIdToken(sign(expired), "nonce-1") }
    }

    @Test
    fun `azp must equal client id when present and when audience is multiple`() {
        val validation = validation()
        assertRejected("invalid authorized party") { validation.validateIdToken(sign(claims(azp = "other-client")), "nonce-1") }
        assertRejected("missing authorized party") {
            validation.validateIdToken(sign(claims(audience = listOf(CLIENT_ID, "other-client"), azp = null)), "nonce-1")
        }
    }

    @Test
    fun `unsupported advertised id token algorithms fall back to RSA and EC`() {
        val metadata = metadata(idTokenAlgs = listOf("HS256"))
        val validation = OidcTokenValidation(metadata, settings(), staticRetriever(), 60_000)
        assertEquals("user-1", runBlocking { validation.validateIdToken(sign(claims()), "nonce-1") }.sub)
    }

    @Test
    fun `access token claims are validated and mapped`() {
        val validation = validation()
        val raw = sign(accessClaims(), key = signingKey, kid = KEY_ID)
        val claims = runBlocking { validation.validateAccessToken(raw) }
        assertEquals("user-1", claims["sub"])
        assertEquals(listOf("staff"), claims["groups"])
    }

    @Test
    fun `invalid access tokens are rejected`() {
        val validation = validation()
        assertRejected("invalid access token") {
            validation.validateAccessToken(sign(accessClaims(issuer = "https://other.example"), key = signingKey, kid = KEY_ID))
        }
        assertRejected("invalid access token") {
            validation.validateAccessToken(sign(accessClaims(audience = listOf("other-client")), key = signingKey, kid = KEY_ID))
        }
        assertRejected("invalid access token") {
            validation.validateAccessToken(
                sign(accessClaims(expiration = Instant.now().minusSeconds(120)), key = signingKey, kid = KEY_ID),
            )
        }
        assertRejected("invalid access token") {
            validation.validateAccessToken(sign(accessClaims(), key = otherKey, kid = KEY_ID))
        }
        assertRejected("invalid access token") {
            validation.validateAccessToken(PlainJWT(JWTClaimsSet.Builder().build()).serialize())
        }
        assertRejected("invalid access token") { validation.validateAccessToken("not-a-jwt") }
    }

    @Test
    fun `a cancellation from the JWKS fetch is not read as a rejection`() {
        val validation =
            OidcTokenValidation(
                metadata(),
                settings(),
                ResourceRetriever { throw CancellationException("engine timeout") },
                60_000,
            )
        val caught =
            runBlocking<Throwable> {
                try {
                    validation.validateIdToken(sign(claims()), "nonce-1")
                    error("expected a cancellation")
                } catch (e: Throwable) {
                    e
                }
            }
        assertIs<CancellationException>(caught)
    }

    @Test
    fun `unknown kid refetches JWKS at most once per rate limit interval`() {
        val server = MockWebServer()
        server.start()
        try {
            val jwksBody = JWKSet(signingKey.toPublicJWK()).toString()
            repeat(4) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(200)
                        .addHeader("Content-Type", "application/json")
                        .body(jwksBody)
                        .build(),
                )
            }
            val metadata = metadata(jwksUri = server.url("/jwks").toString())
            val validation = OidcTokenValidation(metadata, settings(), IdpHttpSender(500).resourceRetriever(), 60_000)
            assertEquals("user-1", runBlocking { validation.validateIdToken(sign(claims(), kid = KEY_ID), "nonce-1") }.sub)
            val unknownKid = sign(claims(), kid = "unknown-kid")
            repeat(3) {
                assertRejected("invalid ID token") { validation.validateIdToken(unknownKid, "nonce-1") }
            }
            assertEquals(2, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `a cold jwks burst parks at most the gated number of dispatcher threads`() {
        coldBurstParksAtMostTheGate { validation -> validation.validateIdToken(sign(claims(), kid = KEY_ID), "nonce-1").sub }
    }

    @Test
    fun `a cold jwks burst through the access token parks at most the gated number of dispatcher threads`() {
        coldBurstParksAtMostTheGate { validation -> validation.validateAccessToken(sign(accessClaims(), kid = KEY_ID))["sub"] }
    }

    private fun coldBurstParksAtMostTheGate(validate: suspend (OidcTokenValidation) -> Any?) {
        val server = MockWebServer()
        server.start()
        val jwksReached = CountDownLatch(1)
        val releaseJwks = CountDownLatch(1)
        try {
            val jwksBody = JWKSet(signingKey.toPublicJWK()).toString()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        jwksReached.countDown()
                        assertTrue(releaseJwks.await(10, TimeUnit.SECONDS), "the stalled JWKS fetch was never released")
                        return MockResponse
                            .Builder()
                            .code(200)
                            .addHeader("Content-Type", "application/json")
                            .body(jwksBody)
                            .build()
                    }
                }
            val metadata = metadata(jwksUri = server.url("/jwks").toString())
            val validation = OidcTokenValidation(metadata, settings(), IdpHttpSender(10_000).resourceRetriever(), 60_000)
            val results =
                runBlocking {
                    val validations =
                        (1..24 * MAX_CONCURRENT_JWKS_LOOKUPS).map {
                            async(Dispatchers.Default) {
                                runCatching { validate(validation) }
                            }
                        }
                    assertTrue(jwksReached.await(5, TimeUnit.SECONDS), "the burst never reached the JWKS fetch")
                    delay(500)
                    try {
                        withTimeout(2_000) { withContext(Dispatchers.IO) { true } }
                    } catch (e: TimeoutCancellationException) {
                        fail(
                            "a cold burst parked the whole IO dispatcher, expected at most $MAX_CONCURRENT_JWKS_LOOKUPS validations past the gate",
                        )
                    }
                    releaseJwks.countDown()
                    validations.awaitAll()
                }
            results.forEach { result -> assertEquals("user-1", result.getOrThrow()) }
        } finally {
            releaseJwks.countDown()
            server.close()
        }
    }

    @Test
    fun `a caller cancelled while queued at the gate does not inflate it`() {
        val jwksReached = CountDownLatch(1)
        val releaseJwks = CountDownLatch(1)
        val validation =
            OidcTokenValidation(
                metadata(),
                settings(),
                ResourceRetriever {
                    jwksReached.countDown()
                    assertTrue(releaseJwks.await(10, TimeUnit.SECONDS), "the stalled JWKS fetch was never released")
                    Resource(JWKSet(signingKey.toPublicJWK()).toString(), "application/json")
                },
                60_000,
            )
        runBlocking {
            val rawIdToken = sign(claims(), kid = KEY_ID)
            val rawAccessToken = sign(accessClaims(), kid = KEY_ID)
            val holders =
                (1..MAX_CONCURRENT_JWKS_LOOKUPS).map {
                    async(Dispatchers.Default) { validation.validateIdToken(rawIdToken, "nonce-1") }
                }
            assertTrue(jwksReached.await(5, TimeUnit.SECONDS), "the burst never reached the JWKS fetch")
            val queued = CountDownLatch(24 * MAX_CONCURRENT_JWKS_LOOKUPS)
            val waiters =
                (1..24 * MAX_CONCURRENT_JWKS_LOOKUPS).map { index ->
                    async(Dispatchers.Default) {
                        queued.countDown()
                        if (index % 2 == 0) {
                            validation.validateAccessToken(rawAccessToken)
                        } else {
                            validation.validateIdToken(rawIdToken, "nonce-1")
                        }
                    }
                }
            assertTrue(queued.await(5, TimeUnit.SECONDS), "the callers never queued at the gate")
            delay(500)
            waiters.forEach { it.cancel() }
            waiters.forEach { assertIs<CancellationException>(runCatching { it.await() }.exceptionOrNull()) }
            val probes =
                (1..24 * MAX_CONCURRENT_JWKS_LOOKUPS).map {
                    async(Dispatchers.Default) { runCatching { validation.validateIdToken(rawIdToken, "nonce-1") } }
                }
            delay(500)
            try {
                withTimeout(2_000) { withContext(Dispatchers.IO) { true } }
            } catch (e: TimeoutCancellationException) {
                fail(
                    "a cancelled wait released a permit, expected at most $MAX_CONCURRENT_JWKS_LOOKUPS validations past the gate",
                )
            }
            releaseJwks.countDown()
            holders.forEach { assertEquals("user-1", it.await().sub) }
            probes.forEach { assertEquals("user-1", it.await().getOrThrow().sub) }
        }
    }

    @Test
    fun `JWKS HTTP error surfaces as unavailable`() {
        val server = MockWebServer()
        server.start()
        try {
            repeat(3) {
                server.enqueue(
                    MockResponse
                        .Builder()
                        .code(503)
                        .body("unavailable")
                        .build(),
                )
            }
            val metadata = metadata(jwksUri = server.url("/jwks").toString())
            val validation = OidcTokenValidation(metadata, settings(), IdpHttpSender(2000).resourceRetriever(), 60_000)
            val failure =
                assertIs<IdpUnavailableException>(
                    kotlin.runCatching { runBlocking { validation.validateIdToken(sign(claims()), "nonce-1") } }.exceptionOrNull(),
                )
            assertEquals("IdP HTTP error", failure.reason)
        } finally {
            server.close()
        }
    }

    private fun validation(): OidcTokenValidation = OidcTokenValidation(metadata(), settings(), staticRetriever(), 60_000)

    private fun staticRetriever(): ResourceRetriever =
        ResourceRetriever { Resource(JWKSet(signingKey.toPublicJWK()).toString(), "application/json") }

    private fun metadata(
        jwksUri: String = "https://idp.example/jwks",
        idTokenAlgs: List<String> = listOf("RS256"),
    ): OIDCProviderMetadata =
        OIDCProviderMetadata.parse(
            OidcTestSupport.metadataJson(issuer = ISSUER, jwksUri = jwksUri, idTokenAlgs = idTokenAlgs),
        )

    private fun settings(): OidcClientSettings =
        OidcClientSettings(
            issuer = ISSUER,
            clientId = CLIENT_ID,
            clientSecret = "secret",
            redirectUri = "http://localhost/callback",
            scopes = listOf("openid"),
            authParams = emptyMap(),
            claimsFrom = OidcClaimsSource.ID_TOKEN,
        )

    private fun claims(
        issuer: String = ISSUER,
        subject: String = "user-1",
        audience: List<String> = listOf(CLIENT_ID),
        expiration: Instant = Instant.now().plusSeconds(120),
        azp: String? = CLIENT_ID,
        nonce: String? = "nonce-1",
    ): JWTClaimsSet {
        val now = Instant.now()
        return JWTClaimsSet
            .Builder()
            .issuer(issuer)
            .subject(subject)
            .audience(audience)
            .expirationTime(Date.from(expiration))
            .issueTime(Date.from(now))
            .claim("groups", listOf("admins"))
            .apply {
                if (azp != null) claim("azp", azp)
                if (nonce != null) claim("nonce", nonce)
            }.build()
    }

    private fun accessClaims(
        issuer: String = ISSUER,
        audience: List<String> = listOf(CLIENT_ID),
        expiration: Instant = Instant.now().plusSeconds(120),
    ): JWTClaimsSet {
        val now = Instant.now()
        return JWTClaimsSet
            .Builder()
            .issuer(issuer)
            .subject("user-1")
            .audience(audience)
            .expirationTime(Date.from(expiration))
            .issueTime(Date.from(now))
            .claim("groups", listOf("staff"))
            .build()
    }

    private fun sign(
        claims: JWTClaimsSet,
        key: RSAKey = signingKey,
        kid: String = KEY_ID,
    ): String {
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(), claims)
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    private fun assertRejected(
        reason: String,
        block: suspend () -> Unit,
    ) {
        val failure = assertIs<IdpRejectedException>(kotlin.runCatching { runBlocking { block() } }.exceptionOrNull())
        assertEquals(reason, failure.reason)
    }

    private companion object {
        const val ISSUER = "https://idp.example"
        const val CLIENT_ID = "homer-client"
        const val KEY_ID = "known-key"
    }
}
