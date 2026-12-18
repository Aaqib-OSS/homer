package homer.app.auth.oidc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A mock IdP for [issuer]: serves discovery with a revocation endpoint and holds every revocation until [release]. */
internal class GatedRevocationDispatcher(
    private val issuer: String,
) : Dispatcher() {
    private val gate = CountDownLatch(1)
    private val arrived = MutableStateFlow(0)
    private val tokens = ConcurrentLinkedQueue<String>()

    val revokedTokens: List<String> get() = tokens.toList()

    override fun dispatch(request: RecordedRequest): MockResponse =
        when {
            request.target.endsWith("/.well-known/openid-configuration") -> {
                json(OidcTestSupport.metadataJson(issuer = issuer, revocationEndpoint = "$issuer/revoke"))
            }

            request.target.endsWith("/revoke") -> {
                tokens += revokedToken(request)
                arrived.update { it + 1 }
                gate.await(HOLD_LIMIT_SEC, TimeUnit.SECONDS)
                MockResponse.Builder().code(200).build()
            }

            else -> {
                MockResponse.Builder().code(404).build()
            }
        }

    suspend fun awaitRevocations(count: Int) {
        withTimeout(HOLD_LIMIT_SEC * 1_000) { arrived.first { it >= count } }
    }

    fun release() = gate.countDown()

    override fun close() = release()

    private fun revokedToken(request: RecordedRequest): String =
        request.body
            ?.utf8()
            .orEmpty()
            .split("&")
            .map { it.split("=", limit = 2) }
            .first { it.first() == "token" }
            .let { URLDecoder.decode(it.last(), StandardCharsets.UTF_8) }

    private fun json(body: String): MockResponse =
        MockResponse
            .Builder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build()

    private companion object {
        const val HOLD_LIMIT_SEC = 10L
    }
}
