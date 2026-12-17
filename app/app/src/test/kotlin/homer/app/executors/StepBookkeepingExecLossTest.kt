package homer.app.executors

import homer.app.SpanAttributes
import homer.app.models.ExecLoss
import homer.app.models.ExecLossStatus
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The step span's record of a lost exec channel: one event, and the same fields as attributes (ADR-0103). */
class StepBookkeepingExecLossTest {
    private val exporter = CollectingExporter()

    private fun span(): Span =
        SdkTracerProvider
            .builder()
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build()
            .get("test")
            .spanBuilder("command_execution_1")
            .startSpan()

    private fun exported(): SpanData = exporter.spans.single()

    @Test
    fun `the loss is one event and the same fields as span attributes`() {
        val span = span()

        span.execLossSink().record(loss)

        span.end()
        val data = exported()
        val event = data.events.single()
        assertEquals("homer.exec.loss", event.name)
        assertEquals(12, data.attributes.size(), "every field of the loss: ${data.attributes.asMap()}")
        assertEquals(12, event.attributes.size(), "the event carries what the span was given: ${event.attributes.asMap()}")
        assertEquals("failure_status_no_exit", data.attributes.get(KIND))
        assertEquals(1006L, event.attributes.get(CLOSE_CODE))
        assertEquals("Cause: see ***", event.attributes.get(STATUS_CAUSES))
    }

    @Test
    fun `the fields absent from the loss are absent from the span`() {
        val span = span()

        span.execLossSink().record(ExecLoss(kind = "client_closed"))

        span.end()
        val data = exported()
        assertEquals("client_closed", data.attributes.get(KIND))
        assertNull(data.attributes.get(CLOSE_CODE), "no close code was seen")
        assertNull(data.attributes.get(STATUS), "no status frame arrived")
        assertNull(data.attributes.get(STDIN_CLOSED_BEFORE_END_MS))
        assertEquals(false, data.attributes.get(STDIN_CLOSED))
        assertEquals("", data.attributes.get(CLOSE_REASON))
    }

    @Test
    fun `a second loss on the same span overwrites the fields it carries, and both events stand`() {
        val span = span()

        span.execLossSink().record(ExecLoss(kind = "no_status_close", closeCode = 1006, closeReason = "gone"))
        span.execLossSink().record(ExecLoss(kind = "client_closed"))

        span.end()
        val data = exported()
        assertEquals("client_closed", data.attributes.get(KIND))
        assertEquals("", data.attributes.get(CLOSE_REASON), "the later loss's own field overwrites the first's")
        assertEquals(1006L, data.attributes.get(CLOSE_CODE), "a field only the first loss carried is not cleared")
        assertEquals(listOf("no_status_close", "client_closed"), data.events.map { it.attributes.get(KIND) })
    }

    private class CollectingExporter : SpanExporter {
        val spans = mutableListOf<SpanData>()

        override fun export(spans: Collection<SpanData>): CompletableResultCode {
            this.spans.addAll(spans)
            return CompletableResultCode.ofSuccess()
        }

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    private companion object {
        val KIND = AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_KIND)
        val CLOSE_CODE = AttributeKey.longKey(SpanAttributes.EXEC_LOSS_CLOSE_CODE)
        val CLOSE_REASON = AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_CLOSE_REASON)
        val STATUS = AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_STATUS)
        val STATUS_CAUSES = AttributeKey.stringKey(SpanAttributes.EXEC_LOSS_STATUS_CAUSES)
        val STDIN_CLOSED = AttributeKey.booleanKey(SpanAttributes.EXEC_LOSS_STDIN_CLOSED)
        val STDIN_CLOSED_BEFORE_END_MS = AttributeKey.longKey(SpanAttributes.EXEC_LOSS_STDIN_CLOSED_BEFORE_END_MS)

        val loss =
            ExecLoss(
                kind = "failure_status_no_exit",
                closeCode = 1006,
                closeReason = "gone",
                status =
                    ExecLossStatus(
                        status = "Failure",
                        reason = "InternalError",
                        message = "boom",
                        causes = listOf("Cause: see ***"),
                    ),
                channelOpenMs = 12,
                stdoutBytes = 3,
                stderrBytes = 4,
                stdinClosed = true,
                stdinClosedBeforeEndMs = 5,
            )
    }
}
