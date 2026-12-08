package homer.app.runners.kubernetes

import io.kubernetes.client.openapi.ApiClient
import io.kubernetes.client.openapi.apis.CoreV1Api
import io.kubernetes.client.util.WebSocketStreamHandler
import io.kubernetes.client.util.WebSockets
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.Reader
import java.io.SequenceInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.function.Consumer
import io.kubernetes.client.Exec as UpstreamExec

/**
 * Production KubernetesExecClient: opens the exec websocket itself and records how it ends, because client-java
 * collapses every status-less ending into one `-1` and hands its own listener neither the close code nor the
 * status frame (ADR-0103). Every frame still reaches client-java's handler unchanged (ADR-0043).
 */
class KubernetesApiExecClient(
    private val upstream: UpstreamExec,
) : KubernetesExecClient {
    override fun start(
        namespace: String,
        podName: String,
        argv: List<String>,
        stdin: Boolean,
    ): Process {
        val probe = ExecEndingProbe()
        val process = ProbedExecProcess(upstream.apiClient) { onUnhandledError(podName, it) }
        upstream.apiClient.httpClient.newWebSocket(
            execRequest(namespace, podName, argv, stdin),
            ObservedListener(ObservingFrames(process.streamHandler, probe), probe),
        )
        return ObservedExecProcess(process, probe)
    }

    /**
     * The request client-java's own builder would build, from the path its `makePath` renders and the container
     * Homer's pod spec names. Built here because the client offers no seam to observe the channel (ADR-0103).
     */
    private fun execRequest(
        namespace: String,
        podName: String,
        argv: List<String>,
        stdin: Boolean,
    ): Request {
        val apiClient = upstream.apiClient
        val headers =
            mapOf(
                WebSockets.STREAM_PROTOCOL_HEADER to WebSockets.K8S_STREAM_PROTOCOL,
                WebSockets.CONNECTION to "Upgrade",
                WebSockets.UPGRADE to WebSockets.SPDY_3_1,
            )
        return apiClient.buildRequest(
            apiClient.basePath,
            execPath(namespace, podName, argv, stdin, containerOf(apiClient, namespace, podName)),
            "GET",
            emptyList(),
            emptyList(),
            null,
            headers,
            emptyMap(),
            emptyMap(),
            arrayOf("BearerToken"),
            null,
        )
    }

    private fun onUnhandledError(
        podName: String,
        error: Throwable,
    ) {
        logger.warn("Exec channel to pod {} failed: {}", podName, unhandledErrorLine(error))
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(KubernetesApiExecClient::class.java)
    }
}

/** The exec path client-java's builder renders, which is the one format the pod's kubelet answers (ADR-0103). */
internal fun execPath(
    namespace: String,
    podName: String,
    argv: List<String>,
    stdin: Boolean,
    container: String,
): String =
    "/api/v1/namespaces/$namespace/pods/$podName/exec?stdin=$stdin&stdout=true&stderr=true&tty=false" +
        "&container=$container" +
        argv.joinToString("") { "&command=${URLEncoder.encode(it, StandardCharsets.UTF_8)}" }

/** The pod's own first container, which the exec path names: read as client-java's builder reads it (ADR-0103). */
private fun containerOf(
    apiClient: ApiClient,
    namespace: String,
    podName: String,
): String {
    val pod = CoreV1Api(apiClient).readNamespacedPod(podName, namespace).execute()
    val containers = pod.spec?.containers.orEmpty()
    return containers.firstOrNull()?.name ?: PodSpecBuilder.MAIN_CONTAINER_NAME
}

/** [error]'s class and one-line message, without the exec URL. */
internal fun unhandledErrorLine(error: Throwable): String =
    "${error.javaClass.simpleName}: ${withoutExecUrl(error.message.orEmpty())}".toOneLine()

/** An upstream exec process exposing the frame handler its own class keeps protected (ADR-0103). */
private class ProbedExecProcess(
    apiClient: ApiClient,
    onUnhandledError: Consumer<Throwable>,
) : UpstreamExec.ExecProcess(apiClient, onUnhandledError) {
    val streamHandler: WebSocketStreamHandler get() = handler
}

/** Client-java's frame handler, with every frame passed on unchanged and stream 3's payload copied into [probe]. */
internal class ObservingFrames(
    private val handler: WebSocketStreamHandler,
    private val probe: ExecEndingProbe,
) : WebSockets.SocketListener {
    override fun open(
        protocol: String,
        webSocket: WebSocket,
    ) = handler.open(protocol, webSocket)

    override fun bytesMessage(stream: InputStream) {
        handler.bytesMessage(runCatching { observed(stream) }.getOrElse { stream })
    }

    override fun textMessage(reader: Reader) = handler.textMessage(reader)

    override fun failure(error: Throwable) = handler.failure(error)

    override fun close() = handler.close()

    /** [stream] with its one-byte channel id still readable: stream 3's payload is copied on the way past. */
    private fun observed(stream: InputStream): InputStream {
        val channel = stream.read()
        if (channel < 0) return stream
        val id = ByteArrayInputStream(byteArrayOf(channel.toByte()))
        if (channel != STATUS_CHANNEL) return SequenceInputStream(id, stream)
        probe.statusFrameArrived()
        return SequenceInputStream(id, StatusFrameStream(stream, probe))
    }
}

/** [source]'s bytes copied into [probe] as client-java reads them, so it still parses the whole frame. */
private class StatusFrameStream(
    source: InputStream,
    private val probe: ExecEndingProbe,
) : FilterInputStream(source) {
    override fun read(): Int = super.read().also { if (it >= 0) copy(byteArrayOf(it.toByte()), 0, 1) }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int = super.read(b, off, len).also { if (it > 0) copy(b, off, it) }

    private fun copy(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        runCatching { probe.statusChunk(bytes, offset, length) }
    }
}

/** Client-java's listener with the close code and reason recorded first: it is handed neither (ADR-0103). */
internal class ObservedListener(
    frames: WebSockets.SocketListener,
    private val probe: ExecEndingProbe,
) : WebSockets.Listener(frames) {
    override fun onClosing(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        runCatching { probe.closed(code, reason) }
        super.onClosing(webSocket, code, reason)
    }

    override fun onClosed(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        runCatching { probe.closed(code, reason) }
        super.onClosed(webSocket, code, reason)
    }

    override fun onFailure(
        webSocket: WebSocket,
        t: Throwable,
        response: Response?,
    ) {
        runCatching { probe.failed(t) }
        super.onFailure(webSocket, t, response)
    }
}
