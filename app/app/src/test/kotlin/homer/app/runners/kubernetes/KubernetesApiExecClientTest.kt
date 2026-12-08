package homer.app.runners.kubernetes

import io.kubernetes.client.util.WebSocketStreamHandler
import io.mockk.mockk
import okhttp3.WebSocket
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KubernetesApiExecClientTest {
    @Test
    fun `the exec error line keeps the class, drops the URL and stays on one line`() {
        val argvValue = "s3cr3t/t0ken+value"
        val encoded = URLEncoder.encode("TOKEN=$argvValue", StandardCharsets.UTF_8)
        val url = "wss://api/api/v1/namespaces/homer/pods/pod-1/exec?command=env&command=$encoded&command=true"

        val line = unhandledErrorLine(IOException("$url failed\nsecond line"))

        assertFalse(line.contains(encoded.substringAfter("%3D")), "the URL-encoded argv must not be kept: $line")
        assertFalse(line.contains("command="), "the exec URL must not be kept: $line")
        assertTrue(line.contains("[exec URL]"), "the URL is masked, not dropped: $line")
        assertTrue(line.contains("IOException"), "the line keeps the error's class: $line")
        assertFalse(line.contains('\n'), "the line stays one line: $line")
    }

    @Test
    fun `the exec path is the one the pod's kubelet answers`() {
        assertEquals(
            "/api/v1/namespaces/homer/pods/pod-1/exec?stdin=true&stdout=true&stderr=true&tty=false" +
                "&container=main&command=sh&command=-c&command=echo+hi%2Fthere",
            execPath("homer", "pod-1", listOf("sh", "-c", "echo hi/there"), stdin = true, container = "main"),
        )
    }

    @Test
    fun `a frame that is not the status channel reaches client-java unchanged and is not a status`() {
        val handler = RecordingHandler()
        val probe = ExecEndingProbe()
        val payload = "hello stdout".toByteArray()

        ObservingFrames(handler, probe).bytesMessage(channelFrame(1, payload))

        assertEquals(listOf(1 to "hello stdout"), handler.frames)
        assertNull(probe.snapshot().statusBytes, "a stdout frame is not the pod's status")
    }

    @Test
    fun `a status frame reaches client-java whole and its bytes are kept`() {
        val handler = RecordingHandler()
        val probe = ExecEndingProbe()
        val payload = """{"status":"Failure","message":"boom"}""".toByteArray()

        ObservingFrames(handler, probe).bytesMessage(channelFrame(STATUS_CHANNEL, payload))

        assertEquals(listOf(STATUS_CHANNEL to String(payload)), handler.frames, "client-java must parse the frame itself")
        assertEquals(String(payload), probe.snapshot().statusBytes?.let { String(it) })
    }

    @Test
    fun `a frame handler that throws does not reach the exec`() {
        val frames = ObservingFrames(ThrowingHandler(), ExecEndingProbe())

        frames.bytesMessage(channelFrame(1, "hello".toByteArray()))
    }

    @Test
    fun `a close records its code and reason before client-java is told`() {
        val handler = RecordingHandler()
        val probe = ExecEndingProbe()

        ObservedListener(handler, probe).onClosed(mockk<WebSocket>(relaxed = true), 1006, "gone")

        val ending = probe.snapshot()
        assertEquals(1006, ending.closeCode)
        assertEquals("gone", ending.closeReason)
        assertTrue(handler.closed, "client-java's own close still runs")
    }

    @Test
    fun `a websocket failure records its class and client-java's failure still runs`() {
        val handler = RecordingHandler()
        val probe = ExecEndingProbe()

        ObservedListener(handler, probe).onFailure(mockk<WebSocket>(relaxed = true), IOException("reset"), null)

        val ending = probe.snapshot()
        assertEquals("IOException", ending.closeReason)
        assertTrue(handler.failed, "client-java's own failure still runs")
    }

    @Test
    fun `a probe that throws is swallowed and client-java still closes`() {
        val handler = RecordingHandler()
        var calls = 0
        val probe = ExecEndingProbe { if (calls++ == 0) 0L else throw IllegalStateException("clock gone") }

        ObservedListener(handler, probe).onClosed(mockk<WebSocket>(relaxed = true), 1000, "bye")

        assertTrue(handler.closed, "the probe's failure never stops client-java's own close")
    }

    /** The one-byte channel id client-java reads off the stream itself, then the frame's payload. */
    private fun channelFrame(
        channel: Int,
        payload: ByteArray,
    ): InputStream = ByteArrayInputStream(byteArrayOf(channel.toByte()) + payload)

    private class RecordingHandler : WebSocketStreamHandler() {
        val frames = mutableListOf<Pair<Int, String>>()
        var closed = false
        var failed = false

        override fun handleMessage(
            channel: Int,
            stream: InputStream,
        ) {
            frames += channel to String(stream.readBytes())
        }

        override fun close() {
            closed = true
        }

        override fun failure(error: Throwable) {
            failed = true
        }
    }

    private class ThrowingHandler : WebSocketStreamHandler() {
        override fun handleMessage(
            channel: Int,
            stream: InputStream,
        ): Unit = throw IOException("no channel $channel")
    }
}
