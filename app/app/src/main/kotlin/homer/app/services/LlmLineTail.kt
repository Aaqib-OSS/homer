package homer.app.services

import homer.app.executors.llm.LlmHarness
import homer.app.infra.LlmOutputJson
import homer.app.infra.SecretRedactor
import homer.app.infra.readAt
import homer.app.models.LlmEvent
import homer.app.models.LlmEventJson
import homer.app.models.Translation
import homer.app.services.LlmEventStreamService.Companion.MAX_LINE_BYTES
import homer.app.services.LlmEventStreamService.Companion.MAX_READ_BYTES
import homer.app.services.LlmEventStreamService.Companion.PROMPT_EVENT_INDEX
import homer.app.services.LlmEventStreamService.Companion.PROMPT_LINE_OFFSET
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import org.slf4j.Logger
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * Where a resumed tail picks up: the byte [offset] to start reading at, and the already-delivered event
 * index of the line starting exactly there. A translator that keeps state reads the lines before
 * [offset] too, never emitting or warning about them (ADR-0074).
 */
internal data class LlmResumePoint(
    val offset: Long,
    val skipThroughEventIndex: Int = -1,
)

/**
 * Splits one attempt's artifact into lines without re-reading: [readPos] is how far the file has been
 * read, [lineStart] the position after the last consumed newline. A line longer than
 * [MAX_LINE_BYTES] is dropped whole (ADR-0047 rule 4: the held buffer is per subscriber).
 */
internal class LlmLineTail(
    private val processId: Int,
    private val cmdIndex: Int,
    private val artifact: LlmArtifact,
    harness: LlmHarness<*>,
    private val logger: Logger,
    private val resume: LlmResumePoint,
) {
    private val translate = harness.translator()
    private val held = ByteArrayOutputStream()
    private var readPos = if (harness.translatorKeepsState) 0L else resume.offset
    var lineStart = readPos
        private set

    // Inside a line already over MAX_LINE_BYTES: discard until its newline.
    private var skipping = false

    // Once per tail: a mask that breaks one event usually breaks every one.
    private var maskDropLogged = false

    /**
     * Emits the attempt's prompt once, before its first line. A prompt over [MAX_LINE_BYTES]
     * is replaced whole by a note — truncating could cut a secret and leave part of it unmasked (ADR-0047 rule 7).
     */
    suspend fun emitPrompt(collector: FlowCollector<LlmStreamEvent>) {
        val prompt = artifact.prompt ?: return
        val bytes = prompt.toByteArray(Charsets.UTF_8).size
        val text = if (bytes > MAX_LINE_BYTES) "[prompt of $bytes bytes omitted]" else prompt
        val event = redactEvent(LlmEvent.Prompt(text), artifact.redactor)
        if (event == null) {
            logMaskDrop()
            return
        }
        collector.emit(LlmStreamEvent.Event(cmdIndex, artifact.attemptIndex, PROMPT_LINE_OFFSET, PROMPT_EVENT_INDEX, event))
    }

    suspend fun drain(
        collector: FlowCollector<LlmStreamEvent>,
        file: SeekableByteChannel,
    ) {
        while (true) {
            val length = file.size()
            if (length <= readPos) return
            val buf = ByteBuffer.allocate(minOf(length - readPos, MAX_READ_BYTES).toInt())
            while (buf.hasRemaining() && file.readAt(buf, readPos + buf.position()) >= 0) {}
            // Truncated under us: nothing more to read until it grows again.
            if (buf.position() == 0) return
            val chunkStart = readPos
            readPos += buf.position()
            consume(collector, if (buf.hasRemaining()) buf.array().copyOf(buf.position()) else buf.array(), chunkStart)
        }
    }

    private suspend fun consume(
        collector: FlowCollector<LlmStreamEvent>,
        buf: ByteArray,
        chunkStart: Long,
    ) {
        var i = 0
        while (i < buf.size) {
            val nl = buf.indexOfByte(NEWLINE, i)
            val segmentEnd = if (nl < 0) buf.size else nl
            if (!skipping && held.size().toLong() + (segmentEnd - i) > MAX_LINE_BYTES) startDroppingLine()
            if (!skipping) held.write(buf, i, segmentEnd - i)
            if (nl < 0) return
            endLine(collector, chunkStart + nl + 1)
            i = nl + 1
        }
    }

    private fun startDroppingLine() {
        held.reset()
        skipping = true
        if (lineStart < resume.offset) return
        logger.warn(
            "llm stream dropping a line over {} bytes (process {} cmd {} attempt {})",
            MAX_LINE_BYTES,
            processId,
            cmdIndex,
            artifact.attemptIndex,
        )
    }

    /** Ends the held line at [nextLineStart]; its events are emitted only when it starts at or past the resume point. */
    private suspend fun endLine(
        collector: FlowCollector<LlmStreamEvent>,
        nextLineStart: Long,
    ) {
        val thisLineStart = lineStart
        lineStart = nextLineStart
        val resumed = thisLineStart >= resume.offset
        val skipThrough = if (thisLineStart == resume.offset) resume.skipThroughEventIndex else -1
        val events = if (skipping) emptyList() else translateLine(held.toString(Charsets.UTF_8))
        skipping = false
        held.reset()
        if (!resumed) return
        redact(events).forEachIndexed { index, event ->
            if (index > skipThrough) {
                collector.emit(LlmStreamEvent.Event(cmdIndex, artifact.attemptIndex, thisLineStart, index, event))
            }
        }
    }

    fun dropTrailingPartial() {
        if (held.size() > 0) {
            logger.warn(
                "llm stream dropping a trailing partial line (process {} cmd {} attempt {})",
                processId,
                cmdIndex,
                artifact.attemptIndex,
            )
        }
        held.reset()
    }

    private fun translateLine(rawLine: String): List<LlmEvent> {
        if (rawLine.isBlank()) return emptyList()
        val obj =
            try {
                LlmOutputJson.parseToJsonElement(rawLine) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: return emptyList()
        return (translate(obj) as? Translation.Events)?.events.orEmpty()
    }

    // Redact the decoded event, not the raw line: a \uXXXX-escaped secret is cleartext
    // only after parsing (CWE-200). An event the mask breaks is dropped. See ADR-0070.
    private fun redact(events: List<LlmEvent>): List<LlmEvent> =
        events.mapNotNull { event ->
            val redacted = redactEvent(event, artifact.redactor)
            if (redacted == null) logMaskDrop()
            redacted
        }

    private fun logMaskDrop() {
        if (maskDropLogged) return
        maskDropLogged = true
        logger.warn(
            "llm stream dropping an event the secret mask made undecodable (process {} cmd {} attempt {}); " +
                "further drops on this stream are not logged",
            processId,
            cmdIndex,
            artifact.attemptIndex,
        )
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}

private fun redactEvent(
    event: LlmEvent,
    redactor: SecretRedactor,
): LlmEvent? =
    try {
        val masked = redactor.redact(LlmEventJson.encodeToString(LlmEvent.serializer(), event))
        LlmEventJson.decodeFromString(LlmEvent.serializer(), masked)
    } catch (_: IllegalArgumentException) {
        // SerializationException included: the mask hit the event's own structure.
        null
    }

private fun ByteArray.indexOfByte(
    b: Byte,
    from: Int,
): Int {
    for (j in from until size) if (this[j] == b) return j
    return -1
}
