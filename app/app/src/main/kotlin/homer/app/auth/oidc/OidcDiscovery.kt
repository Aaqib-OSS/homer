package homer.app.auth.oidc

import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.id.Issuer
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.Logger
import java.net.URI

internal data class OidcClientTiming(
    val rediscoveryIntervalMs: Long = 3_600_000L,
    val retryInitialMs: Long = 500L,
    val retryMaxMs: Long = 30_000L,
    val jwksRateLimitMs: Long = 30_000L,
)

/**
 * Single background discovery job: resolves provider metadata through the bounded sender,
 * enforces issuer equality and endpoint origin policy, and re-discovers hourly (ADR-0120).
 */
internal class OidcDiscovery(
    private val settings: OidcClientSettings,
    private val sender: IdpHttpSender,
    private val timing: () -> OidcClientTiming,
    private val logger: Logger = oidcClientLogger,
) {
    @Volatile
    private var current: OIDCProviderMetadata? = null

    private var job: Job? = null

    val ready: Boolean get() = current != null

    /** Whether the background discovery loop's job is running; false once [stop] cancels it. */
    val running: Boolean
        get() = synchronized(this) { job?.isActive == true }

    fun metadata(): OIDCProviderMetadata? = current

    fun start(scope: CoroutineScope) {
        synchronized(this) {
            if (job?.isActive == true) return
            job = scope.launch { runLoop() }
        }
    }

    fun stop() {
        synchronized(this) {
            job?.cancel()
            job = null
        }
    }

    private suspend fun runLoop() {
        var backoffMs = timing().retryInitialMs
        while (currentCoroutineContext().isActive) {
            val discovered = discoverOnce()
            if (discovered != null) {
                current = discovered
                backoffMs = timing().retryInitialMs
                delay(timing().rediscoveryIntervalMs)
            } else {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(timing().retryMaxMs)
            }
        }
    }

    private suspend fun discoverOnce(): OIDCProviderMetadata? =
        try {
            requireHttpsIssuer()
            val metadata = fetchMetadata()
            validateMetadata(metadata)
            metadata
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun fetchMetadata(): OIDCProviderMetadata {
        val url = OIDCProviderMetadata.resolveURL(Issuer(settings.issuer))
        val response = sender.sendSuspend(HTTPRequest(HTTPRequest.Method.GET, url))
        if (response.statusCode != HTTPResponse.SC_OK) throw IdpUnavailableException("IdP discovery HTTP error")
        val body = response.body ?: throw IdpUnavailableException("IdP discovery empty")
        return OIDCProviderMetadata.parse(body)
    }

    private fun validateMetadata(metadata: OIDCProviderMetadata) {
        if (metadata.getIssuer().value != settings.issuer) {
            logger.error("OIDC discovery issuer mismatch for configured issuer")
            throw IdpUnavailableException("IdP issuer mismatch")
        }
        val required =
            listOf(
                metadata.getAuthorizationEndpointURI(),
                metadata.getTokenEndpointURI(),
                metadata.getJWKSetURI(),
            )
        if (required.any { it == null }) throw IdpUnavailableException("IdP discovery incomplete")
        required.filterNotNull().forEach(::requireAllowedEndpoint)
        listOf(metadata.getUserInfoEndpointURI(), metadata.getRevocationEndpointURI())
            .filterNotNull()
            .forEach(::requireAllowedEndpoint)
    }

    /**
     * A cleartext issuer would carry the client secret, codes and tokens in the open (CWE-319);
     * only a test deployment asking for it may have one, and an http endpoint can then only be
     * same-origin with it.
     */
    private fun requireHttpsIssuer() {
        if (settings.allowInsecureHttp) return
        val scheme = issuerUri()?.scheme?.lowercase()
        if (scheme != "https") {
            logger.error("OIDC discovery refused: the configured issuer must use https")
            throw IdpUnavailableException("IdP issuer must use https")
        }
    }

    private fun requireAllowedEndpoint(endpoint: URI) {
        if (!isAllowedEndpoint(endpoint)) throw IdpUnavailableException("IdP endpoint not allowed")
    }

    private fun isAllowedEndpoint(endpoint: URI): Boolean {
        val scheme = endpoint.scheme?.lowercase() ?: return false
        if (scheme == "https") return true
        if (scheme != "http") return false
        return isSameOriginAsIssuer(endpoint)
    }

    private fun isSameOriginAsIssuer(endpoint: URI): Boolean {
        val issuer = issuerUri() ?: return false
        if (issuer.scheme?.lowercase() != "http") return false
        val endpointHost = endpoint.host ?: return false
        val issuerHost = issuer.host ?: return false
        return endpointHost.equals(issuerHost, ignoreCase = true) && effectivePort(endpoint) == effectivePort(issuer)
    }

    private fun issuerUri(): URI? =
        try {
            URI(settings.issuer)
        } catch (_: Exception) {
            null
        }

    private fun effectivePort(uri: URI): Int =
        if (uri.port != -1) {
            uri.port
        } else if (uri.scheme.equals("http", true)) {
            80
        } else {
            443
        }
}
