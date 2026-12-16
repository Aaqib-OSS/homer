package homer.app.auth.oidc

import kotlinx.coroutines.delay
import java.util.Base64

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
}
