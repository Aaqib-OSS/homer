package homer.app.infra

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.channels.UnresolvedAddressException

/**
 * The bounded outbound-HTTP shape shared by the infra's outbound integrations (ADR-0047 rules 4–5):
 * the client with every phase timed out at the call's bound that never follows a redirect, and the
 * transport-exception to fixed-reason mapping both callers share.
 */
internal object BoundedHttp {
    const val REASON_TIMEOUT = "timeout"
    const val REASON_CONNECTION_FAILED = "connection failed"

    /**
     * A client that never follows a redirect — a followed redirect would send the request's
     * credential to its target — and times the request, connect and socket phases out at [timeoutMs].
     */
    fun client(
        engine: HttpClientEngine,
        timeoutMs: Long,
    ): HttpClient =
        HttpClient(engine) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = timeoutMs
                connectTimeoutMillis = timeoutMs
                socketTimeoutMillis = timeoutMs
            }
        }

    /**
     * The fixed-vocabulary reason for a transport failure ([REASON_TIMEOUT] or
     * [REASON_CONNECTION_FAILED]), or null when the exception is not one — each caller maps its own
     * fallback, and its cancellations, which are not transport failures.
     */
    fun transportExceptionReason(e: Throwable): String? =
        when (e) {
            is HttpRequestTimeoutException, is SocketTimeoutException, is ConnectTimeoutException -> REASON_TIMEOUT
            is IOException, is UnresolvedAddressException -> REASON_CONNECTION_FAILED
            else -> null
        }
}
