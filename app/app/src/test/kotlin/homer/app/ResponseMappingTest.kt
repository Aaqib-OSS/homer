package homer.app

import homer.app.models.ExecLoss
import homer.app.models.ExecLossStatus
import homer.app.models.ExecutionInfo
import homer.app.models.LangfuseConfig
import homer.app.models.PodPhase
import homer.app.models.PodTermination
import homer.app.models.PodTerminationResponse
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.RunnerState
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The [toResponse] mappings of `ResponseMapping.kt`: the Langfuse trace deep link and the
 * runner-alias disclosure rule (CWE-200).
 */
class ResponseMappingTest {
    // ---- Langfuse trace deep link ----

    private fun processWithTrace(traceId: String?) =
        ProcessInfo(
            id = 1,
            status = ProcessStatus.FINISHED,
            agentName = "test-agent",
            traceId = traceId,
        )

    @Test
    fun `toResponse builds a Langfuse trace URL from serverUrl, projectId and traceId`() {
        val response =
            processWithTrace("0af7651916cd43dd8448eb211c80319c").toResponse(
                agent = null,
                langfuse = LangfuseConfig(serverUrl = "https://lf.example.test/", projectId = "p1"),
            )

        assertEquals(
            "https://lf.example.test/project/p1/traces/0af7651916cd43dd8448eb211c80319c",
            response.langfuseTraceUrl,
        )
    }

    @Test
    fun `toResponse omits the trace URL when projectId is not configured`() {
        // Langfuse derives the project from the API keys and never sends it back over
        // OTLP, so without the configured id there is no URL that resolves.
        val response =
            processWithTrace("0af7651916cd43dd8448eb211c80319c").toResponse(
                agent = null,
                langfuse = LangfuseConfig(serverUrl = "https://lf.example.test"),
            )

        assertNull(response.langfuseTraceUrl)
    }

    @Test
    fun `toResponse omits the trace URL for a run that has no trace id`() {
        val response =
            processWithTrace(null).toResponse(
                agent = null,
                langfuse = LangfuseConfig(serverUrl = "https://lf.example.test", projectId = "p1"),
            )

        assertNull(response.langfuseTraceUrl)
    }

    @Test
    fun `toResponse strips credentials from the trace URL it returns`() {
        // The field reaches every caller who can see the process and the browser as a link; an operator
        // credential in serverUrl must not ride along, as the log sink already guarantees.
        val response =
            processWithTrace("0af7651916cd43dd8448eb211c80319c").toResponse(
                agent = null,
                langfuse = LangfuseConfig(serverUrl = "https://user:pa55w0rd@lf.example.test", projectId = "p1"),
            )

        assertEquals(
            "https://lf.example.test/project/p1/traces/0af7651916cd43dd8448eb211c80319c",
            response.langfuseTraceUrl,
        )
    }

    @Test
    fun `toResponse strips a query token and fragment from the trace URL`() {
        val response =
            processWithTrace("0af7651916cd43dd8448eb211c80319c").toResponse(
                agent = null,
                langfuse = LangfuseConfig(serverUrl = "https://lf.example.test?token=s3cret#f", projectId = "p1"),
            )

        assertEquals(
            "https://lf.example.test/project/p1/traces/0af7651916cd43dd8448eb211c80319c",
            response.langfuseTraceUrl,
        )
    }

    @Test
    fun `toResponse keeps a base path and an explicit port in the trace URL`() {
        val response =
            processWithTrace("0af7651916cd43dd8448eb211c80319c").toResponse(
                agent = null,
                langfuse = LangfuseConfig(serverUrl = "http://localhost:3000/langfuse", projectId = "p1"),
            )

        assertEquals(
            "http://localhost:3000/langfuse/project/p1/traces/0af7651916cd43dd8448eb211c80319c",
            response.langfuseTraceUrl,
        )
    }

    @Test
    fun `toResponse omits the trace URL when serverUrl will not parse`() {
        // No link beats a guessed one: an unparseable value is where deciding which
        // part is sensitive is least safe.
        val response =
            processWithTrace("0af7651916cd43dd8448eb211c80319c").toResponse(
                agent = null,
                langfuse = LangfuseConfig(serverUrl = "http://ho st:/// not a uri", projectId = "p1"),
            )

        assertNull(response.langfuseTraceUrl)
    }

    // ---- Runner alias disclosure (CWE-200) ----

    private fun processWithRunner(alias: String) =
        ProcessInfo(
            id = 1,
            status = ProcessStatus.FINISHED,
            agentName = "test-agent",
            runner =
                RunnerState(
                    alias = alias,
                    podPhase = PodPhase.READY,
                ),
        )

    @Test
    fun `RunnerState toResponse withholds the alias by default but always emits the type`() {
        // Fail-closed default: a caller that does not pass `aliasVisible = true`
        // (a non-admin) gets the generic backend kind, never the operator-chosen alias.
        val response =
            RunnerState(alias = "k8s-prod-eu", podPhase = PodPhase.READY)
                .toResponse(type = "kubernetes", aliasVisible = false)

        assertNull(response.alias, "a non-admin response must not carry the raw alias")
        assertEquals("kubernetes", response.type)
    }

    @Test
    fun `RunnerState termination maps to the response`() {
        val mapped =
            RunnerState(alias = "k", termination = PodTermination("DeadlineExceeded", "late"))
                .toResponse(type = "kubernetes", aliasVisible = false)

        assertEquals(PodTerminationResponse("DeadlineExceeded", "late"), mapped.termination)
        assertNull(RunnerState(alias = "k").toResponse(type = "kubernetes", aliasVisible = false).termination)
    }

    @Test
    fun `a termination records whether the command had launched, and a stored one without the field reads as unknown`() {
        val mapped =
            RunnerState(alias = "k", termination = PodTermination("ExecChannelLost", "lost", launched = false))
                .toResponse(type = "kubernetes", aliasVisible = false)

        assertEquals(PodTerminationResponse("ExecChannelLost", "lost", launched = false), mapped.termination)
        val stored = Json.decodeFromString(PodTermination.serializer(), """{"reason":"ExecChannelLost","message":"lost"}""")
        assertNull(stored.launched, "a state stored before the field existed is unknown, not false")
        assertEquals(true, Json.decodeFromString(PodTermination.serializer(), """{"reason":"r","message":"m","launched":true}""").launched)
    }

    @Test
    fun `an ExecChannelLost termination's recorded exec loss survives the mapping to the response`() {
        // The console reads the loss off this response, so a dropped pass-through would silently
        // remove the diagnostics from every status response (ADR-0103).
        val loss =
            ExecLoss(
                kind = "failure_status_no_exit",
                closeCode = 1006,
                closeReason = "gone",
                status = ExecLossStatus("Failure", "InternalError", "boom", listOf("Cause: see ***")),
                channelOpenMs = 12,
                stdoutBytes = 3,
                stderrBytes = 4,
                stdinClosed = true,
                stdinClosedBeforeEndMs = 5,
            )
        val mapped =
            RunnerState(
                alias = "k",
                termination = PodTermination("ExecChannelLost", "lost", launched = true, execLoss = loss),
            ).toResponse(type = "kubernetes", aliasVisible = true)

        val termination = assertNotNull(mapped.termination)
        assertEquals(loss, termination.execLoss)
        assertEquals("failure_status_no_exit", termination.execLoss?.kind)
        assertEquals(1006, termination.execLoss?.closeCode)
        assertEquals(ExecLossStatus("Failure", "InternalError", "boom", listOf("Cause: see ***")), termination.execLoss?.status)
    }

    @Test
    fun `a non-admin response keeps the exec loss's counts but none of its status text`() {
        val loss =
            ExecLoss(
                kind = "failure_status_no_exit",
                closeCode = 1006,
                closeReason = "error dialing backend: dial tcp 10.0.0.1:10250",
                status = ExecLossStatus("Failure", "InternalError", "dial tcp 10.0.0.1:10250", listOf("Cause: see 10.0.0.1")),
                channelOpenMs = 12,
                stdoutBytes = 3,
                stderrBytes = 4,
                stdinClosed = true,
                stdinClosedBeforeEndMs = 5,
            )
        val mapped =
            RunnerState(
                alias = "k8s-prod-eu",
                termination = PodTermination("ExecChannelLost", "lost", launched = true, execLoss = loss),
            ).toResponse(type = "kubernetes", aliasVisible = false)

        val termination = assertNotNull(mapped.termination)
        assertNull(mapped.alias)
        val recorded = assertNotNull(termination.execLoss)
        assertEquals("failure_status_no_exit", recorded.kind)
        // Only the close reason and the status frame are admin-only text; the numeric close
        // code reaches every caller, so a non-admin can still tell how the channel ended.
        assertEquals(1006, recorded.closeCode)
        assertEquals("", recorded.closeReason, "the close reason can name a host, like the alias")
        assertNull(recorded.status, "the status frame's text can name a host")
        assertEquals(12, recorded.channelOpenMs)
        assertEquals(3, recorded.stdoutBytes)
        assertEquals(4, recorded.stderrBytes)
        assertTrue(recorded.stdinClosed)
        assertEquals(5, recorded.stdinClosedBeforeEndMs)
    }

    @Test
    fun `a response termination with a recorded exec loss round-trips it whole`() {
        val response =
            PodTerminationResponse(
                reason = "ExecChannelLost",
                message = "lost",
                launched = true,
                execLoss = ExecLoss(kind = "client_closed", closeCode = 1000, closeReason = "bye"),
            )

        assertEquals(response, apiJson.decodeFromString(PodTerminationResponse.serializer(), apiJson.encodeToString(response)))
    }

    @Test
    fun `RunnerState jobName maps to the response`() {
        val mapped =
            RunnerState(alias = "k", jobName = "homer-7-abcdef")
                .toResponse(type = "kubernetes", aliasVisible = false)

        assertEquals("homer-7-abcdef", mapped.jobName)
        assertNull(mapped.podName)
        assertNull(RunnerState(alias = "k").toResponse(type = "kubernetes", aliasVisible = false).jobName)
    }

    @Test
    fun `RunnerState toResponse keeps the alias for an admin caller`() {
        val response =
            RunnerState(alias = "k8s-prod-eu", podPhase = PodPhase.READY)
                .toResponse(type = "kubernetes", aliasVisible = true)

        assertEquals("k8s-prod-eu", response.alias)
        assertEquals("kubernetes", response.type)
    }

    @Test
    fun `ProcessInfo toResponse withholds the runner alias for a non-admin and emits the type`() {
        val response =
            processWithRunner("ssh-build-01").toResponse(
                agent = null,
                runnerType = "ssh",
                disclosure = RunDisclosure(aliasVisible = false),
            )

        val runner = assertNotNull(response.runner)
        assertNull(runner.alias, "a non-admin row must not leak the runner alias")
        assertEquals("ssh", runner.type)
    }

    @Test
    fun `ProcessInfo toResponse keeps the runner alias for an admin`() {
        val response =
            processWithRunner("ssh-build-01").toResponse(
                agent = null,
                runnerType = "ssh",
                disclosure = RunDisclosure(aliasVisible = true),
            )

        assertEquals("ssh-build-01", response.runner?.alias)
        assertEquals("ssh", response.runner?.type)
    }

    @Test
    fun `ProcessInfo toResponse has no runner block when the run never got a session`() {
        val response =
            processWithTrace(null).toResponse(
                agent = null,
                runnerType = null,
                disclosure = RunDisclosure(aliasVisible = true),
            )

        assertNull(response.runner)
    }

    @Test
    fun `ProcessInfo toResponse maps each execution's command index`() {
        val response =
            ProcessInfo(
                id = 1,
                status = ProcessStatus.FINISHED,
                agentName = "test-agent",
                executions =
                    listOf(
                        ExecutionInfo("l", 0, 1, 0, null, null, null, commandIndex = 2),
                        ExecutionInfo("l", 0, 1, 0, null, null, null),
                    ),
            ).toResponse(agent = null)

        assertEquals(2, response.executions[0].commandIndex)
        assertNull(response.executions[1].commandIndex, "a row written before the field existed carries no index")
    }
}
