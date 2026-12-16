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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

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
    private val jwksGate = Semaphore(MAX_CONCURRENT_JWKS_LOOKUPS)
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

    // Nimbus's validators are synchronous, block on the JWKS fetch and run on the IO dispatcher
    // (ADR-0120); the gate keeps a cold-cache burst from parking one IO thread per validation (CWE-400).
    suspend fun validateIdToken(
        rawIdToken: String,
        expectedNonce: String?,
    ): ValidatedIdToken {
        jwksGate.acquire()
        try {
            return withContext(Dispatchers.IO) {
                try {
                    val claimsSet = idTokenValidator.validate(JWTParser.parse(rawIdToken), expectedNonce?.let(::Nonce))
                    val claims = LinkedHashMap(claimsSet.toJSONObject())
                    requireAuthorizedParty(claims)
                    val sub = claimsSet.getSubject()?.value ?: throw IdpRejectedException("missing subject")
                    ValidatedIdToken(sub, claims)
                } catch (e: IdpCallException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw IdpRejectedException("invalid ID token")
                }
            }
        } finally {
            jwksGate.release()
        }
    }

    suspend fun validateAccessToken(rawAccessToken: String): Map<String, Any?> {
        jwksGate.acquire()
        try {
            return withContext(Dispatchers.IO) {
                try {
                    val jwt = JWTParser.parse(rawAccessToken)
                    if (jwt !is SignedJWT) throw IdpRejectedException("invalid access token")
                    LinkedHashMap(accessTokenProcessor.process(jwt, null).toJSONObject())
                } catch (e: IdpCallException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw IdpRejectedException("invalid access token")
                }
            }
        } finally {
            jwksGate.release()
        }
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

/**
 * The handful of Nimbus validations that may block on a JWKS fetch at once (CWE-400): every one
 * beyond them suspends at the gate instead of parking another IO dispatcher thread.
 */
internal const val MAX_CONCURRENT_JWKS_LOOKUPS = 4
