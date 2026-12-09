package homer.app.services

import homer.app.executors.CommandArtifactPaths
import homer.app.executors.llm.LlmHarness
import homer.app.infra.DescriptorOpen
import homer.app.infra.PathSafety
import homer.app.infra.SecretRedactor
import homer.app.models.LlmEvent
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.forCommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import org.slf4j.Logger
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * SSE resume position: the [eventIndex]-th event translated from the stdout line that
 * starts at byte [lineOffset] of one attempt. One line can yield several events.
 */
data class StreamCursor(
    val cmdIndex: Int,
    val attemptIndex: Int,
    val lineOffset: Long,
    val eventIndex: Int,
) {
    val id: String get() = "$cmdIndex:$attemptIndex:$lineOffset:$eventIndex"

    companion object {
        fun parse(id: String?): StreamCursor? {
            val parts = id?.split(':') ?: return null
            if (parts.size != 4) return null
            val c = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val a = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val o = parts[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val e = eventIndexOrNull(parts[3], o) ?: return null
            return StreamCursor(c, a, o, e)
        }

        // The prompt's index (-1) exists only on its own line offset 0; every other negative is rejected.
        private fun eventIndexOrNull(
            part: String,
            lineOffset: Long,
        ): Int? {
            val e = part.toIntOrNull() ?: return null
            return e.takeIf { it >= 0 || (it == LlmEventStreamService.PROMPT_EVENT_INDEX && lineOffset == 0L) }
        }
    }
}

sealed class LlmStreamEvent {
    data class Event(
        val cmdIndex: Int,
        val attemptIndex: Int,
        // Byte position of the start of the line this event was translated from.
        val lineOffset: Long,
        // 0-based index among that line's translated events.
        val eventIndex: Int,
        val event: LlmEvent,
    ) : LlmStreamEvent()

    data object End : LlmStreamEvent()
}

data class LlmArtifact(
    val path: Path,
    val kind: String,
    val attemptIndex: Int,
    val redactor: SecretRedactor,
    // The attempt's compiled prompt, injected as the stream's first event. Null on the restart
    // path: the fallback redactor cannot mask `@SYSENV` values, so no prompt is replayed (ADR-0052).
    val prompt: String? = null,
)

/** The command whose artifact one tail follows: its process, command index and attempt artifact. */
internal data class LlmFollowTarget(
    val processId: Int,
    val cmdIndex: Int,
    val artifact: LlmArtifact,
)

/** Where a tail starts: the byte offset, the event index to skip on that line, and whether to replay the prompt. */
internal data class TailStart(
    val lineOffset: Long,
    val skipThroughEventIndex: Int = -1,
    val emitPrompt: Boolean = false,
) {
    companion object {
        /** A resume from [from]: its line and event, or the beginning with the prompt when there is none. */
        fun resuming(from: StreamCursor?): TailStart =
            TailStart(
                lineOffset = from?.lineOffset ?: 0L,
                skipThroughEventIndex = from?.eventIndex ?: -1,
                emitPrompt = from == null,
            )
    }
}

/** The restart path's rows for one command: its own row, and whether a later command has one. */
private data class PersistedRows(
    val own: Boolean,
    val later: Boolean,
)

/**
 * [cmdIndex]'s persisted execution row and whether a later command has one, both from one read —
 * the restart path's only evidence, the run's job being gone. Null once the process is gone.
 */
private suspend fun persistedRows(
    processManager: ProcessManager,
    processId: Int,
    cmdIndex: Int,
    readDb: Boolean,
): PersistedRows? =
    if (!readDb) {
        PersistedRows(own = false, later = false)
    } else {
        processManager.getProcessInfo(processId)?.let { info ->
            PersistedRows(
                own = info.executions.forCommand(cmdIndex) != null,
                later = info.executions.any { (it.commandIndex ?: -1) > cmdIndex },
            )
        }
    }

/** Whether this tick reads the persisted rows: never for a tracked command, else on the safety cadence. */
private fun readPersisted(
    tracked: Boolean,
    liveness: RunLiveness,
): Boolean = !tracked && liveness.readDue()

/**
 * Per-subscriber tail of an LLM harness command's stdout, translated through its
 * adapter and redacted. A late subscriber gets the whole stream from byte 0, and
 * `Last-Event-ID` resumes. See ADR-0070.
 */
class LlmEventStreamService(
    private val processManager: ProcessManager,
    private val harnesses: Map<String, LlmHarness<*>>,
    private val logger: Logger,
    private val pollIntervalMs: Long = DEFAULT_POLL_MS,
    private val channelFactory: (Path) -> SeekableByteChannel = DescriptorOpen::openRegularChannel,
) {
    private val terminal =
        setOf(
            ProcessStatus.FINISHED,
            ProcessStatus.FAILED,
            ProcessStatus.KILLED,
            // A restart-interrupted run (or a deleted row) reports UNKNOWN; without it here
            // the stream never emits llm.end and holds an SSE slot open forever.
            ProcessStatus.UNKNOWN,
        )

    /** The LLM artifact for (process, cmd), or null when the command is not an LLM harness command or its path cannot be trusted. */
    suspend fun resolve(
        processId: Int,
        cmdIndex: Int,
    ): LlmArtifact? {
        val info = processManager.getProcessInfo(processId) ?: return null
        val dir = info.artifactsDir ?: return null
        // A run can swap its artifacts directory for a symlink, which assertContained follows (CWE-59).
        // Checked once here: a swap before the stream opens the file, at any later poll, is followed (AR-12).
        if (Files.isSymbolicLink(dir)) return null
        val tracked = processManager.getCommandArtifacts(processId, cmdIndex)
        if (tracked != null) return trackedArtifact(dir, tracked)
        // Not tracked (restart since the run): the persisted execution row.
        return persistedArtifact(info, dir, cmdIndex)
    }

    private fun trackedArtifact(
        dir: Path,
        tracked: CommandArtifactPaths,
    ): LlmArtifact? {
        val kind = tracked.kind?.takeIf { it in harnesses } ?: return null
        // Containment guard at the point of use (ADR-0047 rule 2), as LogTailService.resolve.
        if (tracked.stdOut.parent != dir || !isContained(dir, tracked.stdOut)) return null
        return LlmArtifact(tracked.stdOut, kind, tracked.attemptIndex, tracked.redactor, tracked.prompt)
    }

    private fun persistedArtifact(
        info: ProcessInfo,
        dir: Path,
        cmdIndex: Int,
    ): LlmArtifact? {
        val row = info.executions.forCommand(cmdIndex) ?: return null
        if (row.kind !in harnesses) return null
        val path = dir.resolve(row.stdOut ?: return null).normalize()
        if (path.parent != dir || !isContained(dir, path)) return null
        return LlmArtifact(path, row.kind, 0, fallbackRedactor(info))
    }

    // CWE-22/CWE-59 (ADR-0070): no symlink at the artifact name or on the way to it.
    private fun isContained(
        dir: Path,
        path: Path,
    ): Boolean =
        try {
            PathSafety.assertContained(dir, path)
            PathSafety.assertNoSymlinkComponentsBelow(dir, path)
            true
        } catch (_: SecurityException) {
            false
        }

    // The run's redactor is in-memory only; after a restart mask the stored secret input values.
    private fun fallbackRedactor(info: ProcessInfo): SecretRedactor =
        SecretRedactor.from(info.inputParams, info.secretInputKeys.orEmpty(), hostEnv = { null })

    /**
     * Follows one command's stdout from byte 0 (or [resume]), re-targeting each newer
     * attempt, until a later command registers or the process is terminal; then emits
     * [LlmStreamEvent.End].
     */
    fun streamCommand(
        processId: Int,
        cmdIndex: Int,
        resume: StreamCursor?,
    ): Flow<LlmStreamEvent> =
        flow {
            followCommands(processId, cmdIndex, cmdIndex, resume)
            emit(LlmStreamEvent.End)
        }

    /** Follows every LLM harness command of the process in order, from [resume]'s command or command 0. */
    fun streamProcess(
        processId: Int,
        resume: StreamCursor?,
    ): Flow<LlmStreamEvent> =
        flow {
            followCommands(processId, resume?.cmdIndex ?: 0, Int.MAX_VALUE, resume)
            emit(LlmStreamEvent.End)
        }

    /**
     * Follows the LLM commands [firstCmd]..[lastCmd] in order, skipping non-LLM ones. A
     * command's file ends (after a final drain) when a newer attempt of it registers,
     * which is then followed from byte 0, or when a later command registers.
     */
    private suspend fun FlowCollector<LlmStreamEvent>.followCommands(
        processId: Int,
        firstCmd: Int,
        lastCmd: Int,
        resume: StreamCursor?,
    ) {
        var cmdIndex = firstCmd
        var cursor = resume?.takeIf { it.cmdIndex == firstCmd }
        val liveness = RunLiveness(processManager, processId, pollIntervalMs, terminal)
        while (cmdIndex <= lastCmd) {
            val tracked = processManager.getCommandArtifacts(processId, cmdIndex) != null
            // A live run registers each command's artifacts before running it, so the persisted
            // executions (the restart path) are read only when no job is live or on the safety read.
            val readDb = readPersisted(tracked, liveness)
            val persisted = persistedRows(processManager, processId, cmdIndex, readDb) ?: return
            if (tracked || persisted.own) {
                cmdIndex = followRecorded(processId, cmdIndex, cursor, liveness)
            } else if (laterCommandStarted(processId, cmdIndex, persisted.later)) {
                // A run restricted to some commands records nothing for the ones it skips.
                cmdIndex++
            } else if (!liveness.isTerminal(readDb)) {
                delay(pollIntervalMs)
                continue
            } else {
                return
            }
            cursor = null
        }
    }

    /**
     * Follows a recorded command's artifact from [cursor] when it is that attempt's; returns
     * [cmdIndex] again when a newer attempt took over, else the next command's index.
     */
    private suspend fun FlowCollector<LlmStreamEvent>.followRecorded(
        processId: Int,
        cmdIndex: Int,
        cursor: StreamCursor?,
        liveness: RunLiveness,
    ): Int {
        val artifact = resolve(processId, cmdIndex) ?: return cmdIndex + 1
        val from = cursor?.takeIf { it.attemptIndex == artifact.attemptIndex }
        // Only a follow that starts this attempt at its beginning re-injects the prompt; a resume
        // inside it must neither duplicate the prompt nor skip it.
        followFile(
            LlmFollowTarget(processId, cmdIndex, artifact),
            liveness,
            TailStart.resuming(from),
        ) {
            newerAttemptStarted(processId, cmdIndex, artifact.attemptIndex) || laterCommandStarted(processId, cmdIndex)
        }
        return if (newerAttemptStarted(processId, cmdIndex, artifact.attemptIndex)) cmdIndex else cmdIndex + 1
    }

    private suspend fun newerAttemptStarted(
        processId: Int,
        cmdIndex: Int,
        attemptIndex: Int,
    ): Boolean = (processManager.getCommandArtifacts(processId, cmdIndex)?.attemptIndex ?: attemptIndex) > attemptIndex

    private fun laterCommandStarted(
        processId: Int,
        cmdIndex: Int,
        // A run whose job is gone (a restart) has no in-memory registration: its persisted rows
        // are the only evidence that it moved past [cmdIndex].
        persistedLater: Boolean = false,
    ): Boolean = persistedLater || (processManager.latestCommandArtifacts(processId)?.first ?: -1) > cmdIndex

    /**
     * Emits translated events of [LlmFollowTarget.artifact] from [TailStart.lineOffset] (after the
     * optional [TailStart.emitPrompt]), skipping events at or before [TailStart.skipThroughEventIndex],
     * then drains and returns the offset after the last newline; polls until the run ends or [stopWhen].
     */
    internal suspend fun FlowCollector<LlmStreamEvent>.followFile(
        target: LlmFollowTarget,
        liveness: RunLiveness,
        start: TailStart,
        stopWhen: suspend () -> Boolean = { false },
    ): Long {
        val tail =
            LlmLineTail(
                target.processId,
                target.cmdIndex,
                target.artifact,
                harnesses.getValue(target.artifact.kind),
                logger,
                LlmResumePoint(start.lineOffset, start.skipThroughEventIndex),
            )
        if (start.emitPrompt) tail.emitPrompt(this)
        var file: SeekableByteChannel? = null
        // A refused file stays refused: the follow then only waits for its usual end.
        var refused = false
        val openIfPresent = {
            if (file == null && !refused && Files.exists(target.artifact.path, LinkOption.NOFOLLOW_LINKS)) {
                file = open(target.processId, target.cmdIndex, target.artifact)
                refused = file == null
            }
        }
        try {
            while (true) {
                openIfPresent()
                file?.let { tail.drain(this, it) }
                if (liveness.isTerminal() || stopWhen()) {
                    // The writer may have flushed between the drain and the status check.
                    openIfPresent()
                    file?.let { tail.drain(this, it) }
                    tail.dropTrailingPartial()
                    return tail.lineStart
                }
                delay(pollIntervalMs)
            }
        } finally {
            file?.close()
        }
    }

    // CWE-22/CWE-59 (ADR-0070): the file may be swapped after resolve, so the open checks the descriptor itself and
    // refuses a symlink, hard link, FIFO or other non-regular file without blocking.
    private fun open(
        processId: Int,
        cmdIndex: Int,
        artifact: LlmArtifact,
    ): SeekableByteChannel? {
        try {
            return channelFactory(artifact.path)
        } catch (_: IOException) {
            // Falls through to the refusal below.
        }
        logger.warn(
            "llm stream refusing a linked or non-regular stdout artifact (process {} cmd {} attempt {})",
            processId,
            cmdIndex,
            artifact.attemptIndex,
        )
        return null
    }

    companion object {
        const val DEFAULT_POLL_MS = 500L
        const val MAX_READ_BYTES = 1L * 1024 * 1024
        const val MAX_LINE_BYTES = 4L * 1024 * 1024

        /** [StreamCursor.eventIndex] of the injected prompt event, which precedes the attempt's line 0. */
        const val PROMPT_EVENT_INDEX = -1

        /** The prompt event's [StreamCursor.lineOffset]: it is not translated from any line. */
        const val PROMPT_LINE_OFFSET = 0L
    }
}
