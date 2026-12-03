package homer.app.services

import homer.app.executors.llm.LlmStepInfo
import homer.app.executors.llm.LlmStepTelemetry
import homer.app.infra.LlmTurnCosts
import homer.app.infra.SecretRedactor
import homer.app.infra.TelemetryService
import homer.app.infra.TranslatedStream
import homer.app.infra.coRunCatching
import homer.app.models.FALLBACK_REASON_NO_RESULT_EVENT
import homer.app.models.LlmEvent
import homer.app.models.LlmEventJson
import homer.app.models.LlmUsage
import homer.app.models.TurnStatus
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.Logger
import java.time.Instant
import java.util.UUID

/**
 * Builds OpenTelemetry spans (exported to Langfuse) from a harness-neutral [TranslatedStream] of
 * [LlmEvent]s; no harness wire dialect is read here, the adapter already translated it. See ADR-0070.
 */
class LlmTelemetryService(
    private val telemetryService: TelemetryService,
    private val logger: Logger,
) : LlmStepTelemetry {
    override val tracer: Tracer get() = telemetryService.tracer
    private val spanEmitter = LlmSpanEmitter({ telemetryService.tracer }, logger)

    override suspend fun process(
        stream: TranslatedStream,
        prompt: String,
        parentSpan: Span,
        redactor: SecretRedactor,
        step: LlmStepInfo,
        // Split across the attempt's turn ends by [LlmTurnCosts.allocate].
        resolvedCostUsd: Double?,
    ) {
        coRunCatching {
            if (stream.events.isEmpty() && stream.raw.isEmpty()) {
                logger.warn("LLM output is empty, skipping telemetry")
                return
            }
            emitTelemetry(stream, prompt, parentSpan, redactor, step, resolvedCostUsd)
        }.onFailure { e ->
            parentSpan.setStatus(StatusCode.ERROR, e.message ?: "Unknown error")
            parentSpan.recordException(e)
            logger.error("Failed to process LLM telemetry", e)
        }
    }

    /** The spans and logs of a non-empty [stream]; see [process] for the parameters. */
    private suspend fun emitTelemetry(
        stream: TranslatedStream,
        prompt: String,
        parentSpan: Span,
        redactor: SecretRedactor,
        step: LlmStepInfo,
        resolvedCostUsd: Double?,
    ) {
        // [improper_input_validation / CWE-20] the adapter's preview lines are
        // agent-controlled stdout; redact before they reach app.log. See ADR-0061.
        stream.malformedPreview.forEach {
            logger.warn("Adapter flagged an LLM event as malformed (may indicate a CLI schema change); raw: {}", redactor.redact(it))
        }
        val spans = linkedMapOf<String, LlmSpanData>()
        val turnEnds = stream.events.filterIsInstance<LlmEvent.TurnEnd>()
        val turnCosts = LlmTurnCosts.allocate(turnEnds, resolvedCostUsd)
        logger.info("Processing ${stream.events.size} LLM events for Langfuse")
        var state = EventState()
        for (event in stream.events) {
            state = onEvent(event, state, spans, parentSpan, prompt, redactor, step, turnCosts)
        }
        parentSpan.setAttribute("telemetry.llm.ignored_events", stream.ignored)
        parentSpan.setAttribute("telemetry.llm.malformed_events", stream.malformed)
        // A resolved charge with no turn end to carry it still gets a generation.
        resolvedCostUsd?.takeIf { turnEnds.isEmpty() }?.let { unattributedCost ->
            emitNoResultGeneration(step, prompt, state.seen, unattributedCost, parentSpan, redactor)
        }
        spanEmitter.emitGenerationSpans(spans, parentSpan, redactor)
    }

    /** The loop-local scalars one LLM event can change, carried through [onEvent]. */
    private data class EventState(
        val seen: SeenModel? = null,
        // Claude also emits model-less SessionStarts (a `system/hook_*` line before `init`, and one off the result
        // line): only the first one with a model sets the parent metadata and logs, and a model-less one never blocks it.
        val sessionStartSeen: Boolean = false,
        val completionStart: Instant = Instant.now(),
        val turnIndex: Int = 0,
    )

    /** Spans and logs one [event]; one synthetic second per event keeps the spans' start order stable. */
    private fun onEvent(
        event: LlmEvent,
        state: EventState,
        spans: MutableMap<String, LlmSpanData>,
        parentSpan: Span,
        prompt: String,
        redactor: SecretRedactor,
        step: LlmStepInfo,
        turnCosts: List<Double?>,
    ): EventState {
        val completionStart = state.completionStart.plusSeconds(1)
        when (event) {
            is LlmEvent.SessionStart -> {
                val sessionStartSeen = onSessionStart(event, state.sessionStartSeen, parentSpan)
                return state.copy(
                    sessionStartSeen = sessionStartSeen,
                    seen = seenFromSession(state.seen, event),
                    completionStart = completionStart,
                )
            }

            is LlmEvent.AssistantMessage -> {
                return state.copy(
                    seen = onAssistantMessage(event, state.seen, spans, completionStart),
                    completionStart = completionStart,
                )
            }

            is LlmEvent.ToolCall -> {
                spans[event.id] = toolCallSpan(event, state.seen, completionStart)
                logger.info("Tool called: id={}, name={}", event.id, event.name)
            }

            is LlmEvent.ToolResult -> {
                applyToolResult(event, spans)
            }

            // The prompt is already the generation span's `langfuse.observation.input` (ADR-0070).
            is LlmEvent.Prompt -> {}

            is LlmEvent.TurnEnd -> {
                handleTurnEnd(event, state.seen, spans, parentSpan, prompt, completionStart, redactor, step, turnCosts[state.turnIndex])
                return state.copy(turnIndex = state.turnIndex + 1, completionStart = completionStart)
            }

            is LlmEvent.TransientError -> {
                parentSpan.addEvent("llm.transient_error")
                logger.warn("LLM transient error: {}", redactor.redact(event.message))
            }
        }
        return state.copy(completionStart = completionStart)
    }

    /** A tool result's output lands on the span its call opened. */
    private fun applyToolResult(
        event: LlmEvent.ToolResult,
        spans: MutableMap<String, LlmSpanData>,
    ) {
        spans[event.id]?.let { spans[event.id] = it.copy(output = event.output) }
    }

    /** The model seen so far, else the one [event] names — the first SessionStart with a model wins. */
    private fun seenFromSession(
        seen: SeenModel?,
        event: LlmEvent.SessionStart,
    ): SeenModel? = seen ?: event.model?.let { SeenModel(it, MODEL_SOURCE_SESSION) }

    /**
     * Sets the parent-span model metadata and logs the session from the first [event] that
     * names a model; returns whether that has now happened.
     */
    private fun onSessionStart(
        event: LlmEvent.SessionStart,
        sessionStartSeen: Boolean,
        parentSpan: Span,
    ): Boolean {
        if (!sessionStartSeen && event.model != null) {
            parentSpan.setAttribute("metadata.model", event.model)
            parentSpan.setAttribute("metadata.tools", event.tools.toString())
            logger.info(
                "LLM session: sessionId={}, model={}, tools={}",
                event.sessionId ?: "<none>",
                event.model,
                event.tools.size,
            )
            return true
        }
        return sessionStartSeen
    }

    /**
     * Adds [event]'s "Message" span and returns the run's model: [seen] if one is already
     * known, else the model this top-level message names (a subagent's never counts).
     */
    private fun onAssistantMessage(
        event: LlmEvent.AssistantMessage,
        seen: SeenModel?,
        spans: MutableMap<String, LlmSpanData>,
        completionStart: Instant,
    ): SeenModel? {
        // A thinking-only message carries no text; it must not create an
        // empty "Message" span, but it can still be the first to name a model.
        if (event.text.isNotBlank()) {
            spans[UUID.randomUUID().toString()] = messageSpan(event, seen, completionStart)
        }
        if (seen != null || event.subagent) return seen
        return event.model?.takeIf { it.isNotBlank() }?.let { SeenModel(it, MODEL_SOURCE_ASSISTANT) }
    }

    private fun toolCallSpan(
        event: LlmEvent.ToolCall,
        seen: SeenModel?,
        completionStart: Instant,
    ) = LlmSpanData(
        name = event.name,
        model = seen?.name ?: UNKNOWN_MODEL,
        completionStartTime = completionStart,
        input = event.input,
        usageDetails = emptyUsageDetails(),
    )

    private fun messageSpan(
        event: LlmEvent.AssistantMessage,
        seen: SeenModel?,
        completionStart: Instant,
    ) = LlmSpanData(
        name = "Message",
        model = seen?.name ?: event.model ?: UNKNOWN_MODEL,
        completionStartTime = completionStart,
        output = JsonPrimitive(event.text),
        usageDetails = emptyUsageDetails(),
    )

    /** A CLI killed before its result line wrote no turn end, yet the ledger charged the attempt. See ADR-0074. */
    private fun emitNoResultGeneration(
        step: LlmStepInfo,
        prompt: String,
        seen: SeenModel?,
        resolvedCostUsd: Double,
        parentSpan: Span,
        redactor: SecretRedactor,
    ) {
        val now = Instant.now()
        val model = resolveModel(seen, turnEndModel = null, step)
        spanEmitter.emitGeneration(
            LlmGeneration(generationName(step), prompt, metadata = null, model, LlmUsage(), resolvedCostUsd, now, now),
            buildJsonObject { put("reason", FALLBACK_REASON_NO_RESULT_EVENT) },
            parentSpan,
            redactor,
            errorReason = FALLBACK_REASON_NO_RESULT_EVENT,
        )
        logger.error("LLM execution ended without a result event: cost={}", resolvedCostUsd)
    }

    private fun handleTurnEnd(
        event: LlmEvent.TurnEnd,
        seen: SeenModel?,
        spans: MutableMap<String, LlmSpanData>,
        parentSpan: Span,
        prompt: String,
        completionStart: Instant,
        redactor: SecretRedactor,
        step: LlmStepInfo,
        cost: Double?,
    ) {
        val name = generationName(step)
        val resolved = resolveModel(seen, event.model, step)
        val usage = event.usage.nonNegative()
        val metadata = redactor.redact(LlmEventJson.encodeToString(LlmEvent.serializer(), event.copy(usage = usage)))
        val endTime = Instant.now()
        val startTime = event.durationMs?.let { endTime.minusMillis(it) } ?: endTime

        val generation = LlmGeneration(name, prompt, metadata, resolved, usage, cost, startTime, endTime)

        if (event.status == TurnStatus.Success) {
            spanEmitter.emitGeneration(generation, successOutput(event, name, resolved.name, usage, cost), parentSpan, redactor)

            logger.info(
                """
                LLM execution completed:
                - Model: ${resolved.name}
                - Duration: ${event.durationMs}ms (API: ${event.durationApiMs}ms)
                - Turns: ${event.numTurns}
                - Tokens: input=${usage.input}, output=${usage.output}, cache_read=${usage.cacheRead}
                - Cost: ${cost ?: "unknown"}
                """.trimIndent(),
            )
        } else {
            val reason = failureReason(event.status)
            if (cost != null) {
                // Priced only as the last turn end of an attempt with no successful one. See ADR-0074.
                val output = buildJsonObject { put("reason", reason) }
                spanEmitter.emitGeneration(generation, output, parentSpan, redactor, reason)
            } else {
                spans[UUID.randomUUID().toString()] =
                    LlmSpanData(
                        name = name,
                        model = resolved.name,
                        completionStartTime = completionStart,
                        usageDetails = emptyUsageDetails(),
                        metadata = buildJsonObject { put("reason", reason) },
                    )
            }
            logger.error("LLM execution failed: reason={}", redactor.redact(reason))
        }
    }

    /** The output a successful turn end's generation carries: its run summary under `metadata`. */
    private fun successOutput(
        event: LlmEvent.TurnEnd,
        name: String,
        model: String,
        usage: LlmUsage,
        cost: Double?,
    ): JsonObject =
        buildJsonObject {
            put(
                "metadata",
                buildJsonObject {
                    put("name", name)
                    put("model", model)
                    put("input", usage.input)
                    put("output", usage.output)
                    put("cache_read_input_tokens", usage.cacheRead)
                    put("duration_ms", event.durationMs ?: 0)
                    put("duration_api_ms", event.durationApiMs ?: 0)
                    put("num_turns", event.numTurns ?: 0)
                    put("result", event.resultText ?: "")
                    put("total_cost", cost)
                },
            )
        }

    /** The reason a non-successful turn end carries. */
    private fun failureReason(status: TurnStatus): String =
        when (status) {
            is TurnStatus.Failed -> status.reason
            is TurnStatus.Stopped -> status.reason
            TurnStatus.Success -> error("unreachable: a successful turn end has no failure reason")
        }

    /**
     * The generation observation's name: the step's label (`implement`, `commit-message`), so one step's
     * cost can be told from another's, or `Result` for a step with no label.
     */
    private fun generationName(step: LlmStepInfo): String = step.label?.takeIf { it.isNotBlank() } ?: DEFAULT_GENERATION_NAME

    /**
     * The model that ran, most authoritative first: the harness report ([seen]), the turn end's own
     * accounting, then the step's configured model — last, since it may be an alias (`sonnet`) or a
     * `fallbackModel` may have served the run instead.
     */
    private fun resolveModel(
        seen: SeenModel?,
        turnEndModel: String?,
        step: LlmStepInfo,
    ): SeenModel =
        seen
            ?: turnEndModel?.let { SeenModel(it, MODEL_SOURCE_TURN_END) }
            ?: step.configuredModel?.takeIf { it.isNotBlank() }?.let { SeenModel(it, MODEL_SOURCE_CONFIGURED) }
            ?: SeenModel(UNKNOWN_MODEL, MODEL_SOURCE_UNKNOWN)

    companion object {
        private const val DEFAULT_GENERATION_NAME = "Result"
        private const val UNKNOWN_MODEL = "unknown"
        private const val MODEL_SOURCE_SESSION = "session_start"
        private const val MODEL_SOURCE_ASSISTANT = "assistant"
        private const val MODEL_SOURCE_TURN_END = "turn_end"
        private const val MODEL_SOURCE_CONFIGURED = "configured"
        private const val MODEL_SOURCE_UNKNOWN = "unknown"
    }
}

/** The model reported for the run, and which rung of [LlmTelemetryService.resolveModel] reported it. */
internal data class SeenModel(
    val name: String,
    val source: String,
)
