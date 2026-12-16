package homer.app.auth.oidc

import com.nimbusds.jose.util.Resource
import com.nimbusds.jose.util.ResourceRetriever
import com.nimbusds.oauth2.sdk.http.HTTPRequest
import com.nimbusds.oauth2.sdk.http.HTTPRequestSender
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.http.ReadOnlyHTTPRequest
import com.nimbusds.oauth2.sdk.http.ReadOnlyHTTPResponse
import homer.app.infra.BoundedHttp
import homer.app.infra.coRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import java.io.IOException
import java.net.URL

internal sealed class IdpCallException(
    val reason: String,
) : Exception(reason)

internal class IdpBusyException : IdpCallException("IdP call limit reached")

internal class IdpTimeoutException(
    cause: Throwable? = null,
) : IdpCallException("IdP timeout") {
    init {
        if (cause != null) initCause(cause)
    }
}

internal class IdpUnavailableException(
    reason: String,
) : IdpCallException(reason)

internal class IdpRejectedException(
    reason: String,
) : IdpCallException(reason)

/**
 * Bounded Nimbus HTTP sender: every call shares a 16-permit semaphore, an overall deadline,
 * connect/read timeouts and a 1 MiB streaming response cap (ADR-0120, ADR-0047 rules 4–5).
 */
internal class IdpHttpSender(
    private val timeoutMs: Int,
    engine: HttpClientEngine = CIO.create(),
) : HTTPRequestSender,
    AutoCloseable {
    private val permits = Semaphore(MAX_CONCURRENT_IDP_CALLS)

    private val http: HttpClient = BoundedHttp.client(engine, timeoutMs.toLong())

    override fun close() {
        http.close()
    }

    override fun send(httpRequest: ReadOnlyHTTPRequest): ReadOnlyHTTPResponse = runBlocking(Dispatchers.IO) { sendSuspend(httpRequest) }

    suspend fun sendSuspend(httpRequest: ReadOnlyHTTPRequest): HTTPResponse {
        if (!permits.tryAcquire()) throw IdpBusyException()
        return try {
            executeWithinDeadline(httpRequest)
        } finally {
            permits.release()
        }
    }

    fun resourceRetriever(): ResourceRetriever =
        ResourceRetriever { url ->
            retrieveResource(url)
        }

    private fun retrieveResource(url: URL): Resource {
        val response = runBlocking(Dispatchers.IO) { sendSuspend(HTTPRequest(HTTPRequest.Method.GET, url)) }
        if (response.statusCode != HTTPResponse.SC_OK) throw IdpUnavailableException("IdP HTTP error")
        val body = response.body ?: throw IOException("JWKS response empty")
        return Resource(body, response.entityContentType?.toString() ?: ContentType.Application.Json.toString())
    }

    private suspend fun executeWithinDeadline(httpRequest: ReadOnlyHTTPRequest): HTTPResponse {
        val outcome =
            try {
                coRunCatching { withTimeoutOrNull(timeoutMs.toLong()) { execute(httpRequest) } }
            } catch (e: TimeoutCancellationException) {
                // Ktor times a stalled request out by cancelling it: a stalled IdP is a timeout,
                // a cancelled caller is not ours to map.
                currentCoroutineContext().ensureActive()
                throw IdpTimeoutException(e)
            }
        val response = outcome.getOrElse { throw mapTransportException(it) }
        return response ?: throw IdpTimeoutException()
    }

    private suspend fun execute(httpRequest: ReadOnlyHTTPRequest): HTTPResponse {
        val method = ktorMethod(httpRequest.method)
        val url = httpRequest.uri.toString()
        if (!isHttpUrl(httpRequest.uri.scheme)) throw IdpUnavailableException("unsupported IdP URL")
        return http
            .prepareRequest(url) {
                this.method = method
                copyHeaders(this, httpRequest)
            }.execute { response ->
                val bytes = response.bodyAsChannel().readRemaining(MAX_IDP_RESPONSE_BYTES + 1).readByteArray()
                if (bytes.size > MAX_IDP_RESPONSE_BYTES) throw IdpUnavailableException("IdP response too large")
                HTTPResponse(response.status.value).also { nimbus ->
                    nimbus.setStatusMessage(response.status.description)
                    response.headers.entries().forEach { (name, values) ->
                        nimbus.setHeader(name, *values.toTypedArray())
                    }
                    nimbus.setBody(bytes.decodeToString())
                }
            }
    }

    private fun copyHeaders(
        builder: io.ktor.client.request.HttpRequestBuilder,
        httpRequest: ReadOnlyHTTPRequest,
    ) {
        var contentType: String? = null
        httpRequest.headerMap.forEach { (name, values) ->
            if (name.equals("Content-Type", ignoreCase = true)) {
                contentType = values.firstOrNull()
            } else if (name != null && !isSkippedHeader(name)) {
                values.forEach { value -> builder.header(name, value) }
            }
        }
        val body = httpRequest.body
        if (body != null) {
            val type = contentType?.let(::parseContentType) ?: ContentType.Application.FormUrlEncoded
            builder.setBody(TextContent(body, type))
        }
    }

    private fun parseContentType(value: String): ContentType =
        runCatching {
            ContentType.parse(value)
        }.getOrDefault(ContentType.Application.FormUrlEncoded)

    private fun ktorMethod(method: HTTPRequest.Method): HttpMethod =
        when (method) {
            HTTPRequest.Method.GET -> HttpMethod.Get
            HTTPRequest.Method.POST -> HttpMethod.Post
            else -> throw IdpUnavailableException("unsupported IdP method")
        }

    private fun mapTransportException(e: Throwable): Exception =
        when (e) {
            is IdpCallException -> {
                e
            }

            else -> {
                when (BoundedHttp.transportExceptionReason(e)) {
                    BoundedHttp.REASON_TIMEOUT -> IdpTimeoutException()
                    BoundedHttp.REASON_CONNECTION_FAILED -> IdpUnavailableException("IdP connection failed")
                    else -> IdpUnavailableException("IdP call failed")
                }
            }
        }

    private fun isHttpUrl(scheme: String?): Boolean = scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)

    private fun isSkippedHeader(name: String): Boolean = SKIPPED_REQUEST_HEADERS.any { it.equals(name, ignoreCase = true) }

    private companion object {
        val SKIPPED_REQUEST_HEADERS = setOf("Content-Length", "Transfer-Encoding", "Host", "Connection")
    }
}

internal const val MAX_IDP_RESPONSE_BYTES = 1024 * 1024L
