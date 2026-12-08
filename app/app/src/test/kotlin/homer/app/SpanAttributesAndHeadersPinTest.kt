package homer.app

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Pins the exact string of every span key, span event name and HTTP header name Homer exports.
 * A rename here silently breaks an existing trace query or an API client, so each value is
 * asserted against its literal rather than against another constant.
 */
class SpanAttributesAndHeadersPinTest {
    @Test
    fun `span attribute key and event prefix are byte-identical to the literals`() {
        assertEquals("process.status", SpanAttributes.PROCESS_STATUS)
        assertEquals("process.status.", SpanAttributes.PROCESS_STATUS_EVENT_PREFIX)
    }

    @Test
    fun `the event prefix builds the span event names the executor writes`() {
        assertEquals("process.status.created", "${SpanAttributes.PROCESS_STATUS_EVENT_PREFIX}created")
        assertEquals("process.status.finished", "${SpanAttributes.PROCESS_STATUS_EVENT_PREFIX}finished")
        assertEquals("process.status.failed", "${SpanAttributes.PROCESS_STATUS_EVENT_PREFIX}failed")
        assertEquals("process.status.killed", "${SpanAttributes.PROCESS_STATUS_EVENT_PREFIX}killed")
    }

    @Test
    fun `the run, agent and runner span keys are byte-identical to the literals`() {
        assertEquals("process.id", SpanAttributes.PROCESS_ID)
        assertEquals("parent.process.id", SpanAttributes.PARENT_PROCESS_ID)
        assertEquals("root.process.id", SpanAttributes.ROOT_PROCESS_ID)
        assertEquals("server.id", SpanAttributes.SERVER_ID)
        assertEquals("agent.name", SpanAttributes.AGENT_NAME)
        assertEquals("request.source", SpanAttributes.REQUEST_SOURCE)
        assertEquals("input.value", SpanAttributes.INPUT_VALUE)
        assertEquals("output.value", SpanAttributes.OUTPUT_VALUE)
        assertEquals("retry.attempts.used", SpanAttributes.RETRY_ATTEMPTS_USED)
        assertEquals("telemetry.error", SpanAttributes.TELEMETRY_ERROR)
        assertEquals("telemetry.llm.handoff_shed", SpanAttributes.TELEMETRY_LLM_HANDOFF_SHED)
        assertEquals("runner.alias", SpanAttributes.RUNNER_ALIAS)
        assertEquals("pod.namespace", SpanAttributes.POD_NAMESPACE)
        assertEquals("pod.name", SpanAttributes.POD_NAME)
        assertEquals("job.name", SpanAttributes.JOB_NAME)
    }

    @Test
    fun `the exec loss span keys and event name are byte-identical to the literals`() {
        assertEquals("homer.exec.loss_kind", SpanAttributes.EXEC_LOSS_KIND)
        assertEquals("homer.exec.loss", SpanAttributes.EXEC_LOSS_EVENT)
        assertEquals("homer.exec.close_code", SpanAttributes.EXEC_LOSS_CLOSE_CODE)
        assertEquals("homer.exec.close_reason", SpanAttributes.EXEC_LOSS_CLOSE_REASON)
        assertEquals("homer.exec.status", SpanAttributes.EXEC_LOSS_STATUS)
        assertEquals("homer.exec.status_reason", SpanAttributes.EXEC_LOSS_STATUS_REASON)
        assertEquals("homer.exec.status_message", SpanAttributes.EXEC_LOSS_STATUS_MESSAGE)
        assertEquals("homer.exec.status_causes", SpanAttributes.EXEC_LOSS_STATUS_CAUSES)
        assertEquals("homer.exec.channel_open_ms", SpanAttributes.EXEC_LOSS_CHANNEL_OPEN_MS)
        assertEquals("homer.exec.stdout_bytes", SpanAttributes.EXEC_LOSS_STDOUT_BYTES)
        assertEquals("homer.exec.stderr_bytes", SpanAttributes.EXEC_LOSS_STDERR_BYTES)
        assertEquals("homer.exec.stdin_closed", SpanAttributes.EXEC_LOSS_STDIN_CLOSED)
        assertEquals("homer.exec.stdin_closed_before_end_ms", SpanAttributes.EXEC_LOSS_STDIN_CLOSED_BEFORE_END_MS)
    }

    @Test
    fun `header names are byte-identical to the literals`() {
        assertEquals("X-Process-Status", HomerHeaders.PROCESS_STATUS)
        assertEquals("X-File-Complete", HomerHeaders.FILE_COMPLETE)
        assertEquals("X-Homer-Parent-Process-Id", HomerHeaders.PARENT_PROCESS_ID)
        assertEquals("X-Homer-Callback-Token", HomerHeaders.CALLBACK_TOKEN)
        assertEquals("X-Homer-Agent", HomerHeaders.AGENT)
        assertEquals("X-Homer-Process-Id", HomerHeaders.PROCESS_ID)
    }
}
