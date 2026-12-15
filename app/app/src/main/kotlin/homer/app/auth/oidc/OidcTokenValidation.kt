package homer.app.auth.oidc

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.util.ResourceRetriever
import com.nimbusds.jwt.JWTParser
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.Issuer
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator

internal data class ValidatedIdToken(
    val sub: String,
    val claims: Map<String, Any?>,
)

/**
 * Nimbus ID-token and access-token validation over a cached JWKS source whose refetch is
 * rate-limited on an unknown `kid`; failures surface as fixed Rejected reasons (ADR-0120).
 */
internal class OidcTokenValidation(
    val metadata: OIDCProviderMetadata,
    private val settings: OidcClientSettings,
    retriever: ResourceRetriever,
    jwksRateLimitMs: Long,
) {
    private val allowedAlgorithms = allowedAlgorithms(metadata)
    private val jwkSource = buildJwkSource(metadata, retriever, jwksRateLimitMs)
    private val idTokenValidator =
        IDTokenValidator(
            Issuer(metadata.getIssuer().value),
            ClientID(settings.clientId),
            JWSVerificationKeySelector<SecurityContext>(allowedAlgorithms, jwkSource),
            null,
        )
    private val accessTokenProcessor =
        DefaultJWTProcessor<SecurityContext>().apply {
            setJWSKeySelector(JWSVerificationKeySelector<SecurityContext>(SUPPORTED_ALGORITHMS, jwkSource))
            setJWTClaimsSetVerifier(accessTokenClaimsVerifier(metadata, settings))
        }

    fun validateIdToken(
        rawIdToken: String,
        expectedNonce: String?,
    ): ValidatedIdToken =
        try {
            val claimsSet = idTokenValidator.validate(JWTParser.parse(rawIdToken), expectedNonce?.let(::Nonce))
            val claims = LinkedHashMap(claimsSet.toJSONObject())
            requireAuthorizedParty(claims)
            val sub = claimsSet.getSubject()?.value ?: throw IdpRejectedException("missing subject")
            ValidatedIdToken(sub, claims)
        } catch (e: IdpCallException) {
            throw e
        } catch (_: Exception) {
            throw IdpRejectedException("invalid ID token")
        }

    fun validateAccessToken(rawAccessToken: String): Map<String, Any?> =
        try {
            val jwt = JWTParser.parse(rawAccessToken)
            if (jwt !is SignedJWT) throw IdpRejectedException("invalid access token")
            LinkedHashMap(accessTokenProcessor.process(jwt, null).toJSONObject())
        } catch (e: IdpCallException) {
            throw e
        } catch (_: Exception) {
            throw IdpRejectedException("invalid access token")
        }

    private fun requireAuthorizedParty(claims: Map<String, Any?>) {
        val azp = claims["azp"]
        if (azp != null && azp != settings.clientId) throw IdpRejectedException("invalid authorized party")
        if (azp == null && audienceValues(claims["aud"]).size > 1) throw IdpRejectedException("missing authorized party")
    }

    private fun audienceValues(audience: Any?): List<String> =
        when (audience) {
            is String -> listOf(audience)
            is List<*> -> audience.filterIsInstance<String>()
            else -> emptyList()
        }

    private companion object {
        val SUPPORTED_ALGORITHMS: Set<JWSAlgorithm> =
            LinkedHashSet<JWSAlgorithm>().apply {
                addAll(JWSAlgorithm.Family.RSA)
                addAll(JWSAlgorithm.Family.EC)
            }

        fun allowedAlgorithms(metadata: OIDCProviderMetadata): Set<JWSAlgorithm> {
            val advertised = metadata.getIDTokenJWSAlgs().orEmpty().filter { it in SUPPORTED_ALGORITHMS }
            return if (advertised.isEmpty()) SUPPORTED_ALGORITHMS else advertised.toSet()
        }

        fun buildJwkSource(
            metadata: OIDCProviderMetadata,
            retriever: ResourceRetriever,
            jwksRateLimitMs: Long,
        ): JWKSource<SecurityContext> =
            JWKSourceBuilder
                .create<SecurityContext>(metadata.getJWKSetURI().toURL(), retriever)
                .cache(true)
                .refreshAheadCache(false)
                .rateLimited(jwksRateLimitMs)
                .build()

        fun accessTokenClaimsVerifier(
            metadata: OIDCProviderMetadata,
            settings: OidcClientSettings,
        ): DefaultJWTClaimsVerifier<SecurityContext> {
            val exact =
                com.nimbusds.jwt.JWTClaimsSet
                    .Builder()
                    .issuer(metadata.getIssuer().value)
                    .build()
            return DefaultJWTClaimsVerifier(setOf(settings.clientId), exact, setOf("exp"), emptySet())
        }
    }
}
