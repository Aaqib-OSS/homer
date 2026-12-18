package homer.app.auth.oidc

import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.OidcSettings
import homer.app.models.flattenAuthSchemes
import kotlinx.coroutines.delay
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal object OidcTestSupport {
    fun metadataJson(
        issuer: String,
        authorizationEndpoint: String = "$issuer/authorize",
        tokenEndpoint: String? = "$issuer/token",
        jwksUri: String = "$issuer/jwks",
        userInfoEndpoint: String? = null,
        revocationEndpoint: String? = null,
        issuerValue: String = issuer,
        idTokenAlgs: List<String> = listOf("RS256"),
    ): String {
        val token = tokenEndpoint?.let { ""","token_endpoint":"$it"""" }.orEmpty()
        val userInfo = userInfoEndpoint?.let { ""","userinfo_endpoint":"$it"""" }.orEmpty()
        val revocation = revocationEndpoint?.let { ""","revocation_endpoint":"$it"""" }.orEmpty()
        val algs = idTokenAlgs.joinToString(",") { "\"$it\"" }
        return """{"issuer":"$issuerValue","authorization_endpoint":"$authorizationEndpoint"$token,""" +
            """"jwks_uri":"$jwksUri","response_types_supported":["code"],""" +
            """"subject_types_supported":["public"],"id_token_signing_alg_values_supported":[$algs],""" +
            """"code_challenge_methods_supported":["S256"]$userInfo$revocation}"""
    }

    fun codeChallengeS256(verifier: String): String {
        val digest =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    suspend fun awaitReady(
        client: OidcProviderClient,
        timeoutMs: Long = 15_000,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!client.ready) {
            if (System.currentTimeMillis() >= deadline) throw AssertionError("client not ready")
            delay(10)
        }
    }

    fun awaitCondition(
        timeoutMs: Long = 3_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) throw AssertionError("condition not met")
            Thread.sleep(10)
        }
    }

    /** TLS for the mock IdP: the committed self-signed localhost certificate the tests pin. */
    fun idpTlsContext(): SSLContext {
        val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagerFactory.init(testKeyStore(), KEYSTORE_PASSWORD)
        return SSLContext.getInstance("TLS").apply { init(keyManagerFactory.keyManagers, null, SecureRandom()) }
    }

    /** The client-side trust for that one certificate: the test pins it, production verifies a real chain. */
    fun idpTrustManager(): X509TrustManager {
        val certificate = testKeyStore().getCertificate(IDP_CERTIFICATE_ALIAS) as X509Certificate
        return object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) = throw CertificateException("the test IdP accepts no client certificates")

            override fun checkServerTrusted(
                chain: Array<X509Certificate>,
                authType: String,
            ) {
                if (chain.isEmpty() || chain[0] != certificate) throw CertificateException("unexpected test IdP certificate")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(certificate)
        }
    }

    private fun testKeyStore(): KeyStore {
        val keyStore = KeyStore.getInstance("PKCS12")
        OidcTestSupport::class.java.getResourceAsStream("/auth/oidc/oidc-test-idp.p12").use { stream ->
            keyStore.load(stream, KEYSTORE_PASSWORD)
        }
        return keyStore
    }

    private val KEYSTORE_PASSWORD = "homer-oidc-test".toCharArray()
    private const val IDP_CERTIFICATE_ALIAS = "oidc-test-idp"
}

/** The same OIDC settings as a config scheme, for tests that wire OIDC through the parsed config. */
internal fun OidcSettings.toAuthConfig(): AuthConfig.Oidc =
    AuthConfig.Oidc(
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
        claimsFrom = claimsFrom,
        cookieName = cookieName,
        cookieSecure = cookieSecure,
        cookieSameSite = cookieSameSite,
        refreshIntervalSec = refreshIntervalSec,
        refreshGraceSec = refreshGraceSec,
        sessionMaxAgeMin = sessionMaxAgeMin,
    )

/** Adds [settings] to the config's auth schemes (or replaces an existing Oidc entry, or uses it alone). */
internal fun AppConfig.withOidc(settings: OidcSettings): AppConfig {
    val existing = flattenAuthSchemes(server.apiAuth)
    val oidc = settings.toAuthConfig()
    val next =
        if (existing.any { it is AuthConfig.Oidc }) {
            existing.map { if (it is AuthConfig.Oidc) oidc else it }
        } else {
            existing + oidc
        }
    val apiAuth = if (next.size == 1) next.single() else AuthConfig.Combined(next)
    return copy(server = server.copy(apiAuth = apiAuth))
}
