package homer.app.services

import homer.app.infra.FileOperations
import homer.app.infra.LocalFileOperations
import homer.app.infra.PathSafety
import homer.app.infra.ResultToEnvMapper
import homer.app.models.ExecutionInfo
import homer.app.models.ProcessStatus
import homer.app.models.ResultEnvParam
import homer.app.models.ResultRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import org.slf4j.Logger
import java.nio.file.Files
import java.nio.file.Path

/**
 * Reads a watched run's result into the payload a continuation resumes with: the transform over its last
 * stdout, or a minted [ResultRef] when the result is over the inline bound. The reads are bounded and
 * refuse a linked artifact. See ADR-0025, ADR-0026.
 */
internal class ContinuationResultReader(
    private val processManager: ProcessManager,
    private val resultTokenService: ResultTokenService,
    private val logger: Logger,
    private val fileOperations: FileOperations = LocalFileOperations(),
) {
    /**
     * The inline result and/or read-by-reference [ResultRef] for a continuation's resume payload;
     * [tooLarge] when the result was dropped for being over [RESULT_TRANSFORM_MAX_BYTES].
     */
    internal data class ExtractedResult(
        val result: String?,
        val ref: ResultRef?,
        val tooLarge: Boolean = false,
    )

    /**
     * The [transformer]'s value of [watchedProcessId]'s last stdout, or over [MAX_RESULT_BYTES] a minted
     * [ResultRef] instead. Empty without a transformer or a readable stdout. See ADR-0025.
     */
    suspend fun extractResult(
        watchedProcessId: Int,
        transformer: ResultEnvParam?,
        consumerAgent: String,
    ): ExtractedResult {
        val none = ExtractedResult(null, null)
        if (transformer == null) return none
        val (execution, artifactsDir) = lastExecution(watchedProcessId) ?: return none
        val stdOutRel = execution.stdOut ?: return none
        val stdOut = readableStdOut(stdOutRel, artifactsDir) ?: return none
        val size = runCatching { fileOperations.fileSize(stdOut) }.getOrNull() ?: return none
        if (size > MAX_RESULT_BYTES) return oversizedResult(watchedProcessId, stdOutRel, transformer, size, consumerAgent)
        return mapStdOut(execution, stdOut, transformer)
    }

    /**
     * The persisted stdOut is attacker-written: only a link-free regular child of an unlinked artifacts
     * dir is read, so a FIFO cannot pin the fire (CWE-22/CWE-59, ADR-0070); the swap races are AR-12.
     */
    private fun readableStdOut(
        stdOutRel: Path,
        artifactsDir: Path,
    ): Path? {
        if (Files.isSymbolicLink(artifactsDir)) return null
        val stdOut = artifactsDir.resolve(stdOutRel).normalize()
        return stdOut.takeIf { it.parent == artifactsDir && !PathSafety.isLinkedOrSpecial(it) }
    }

    private fun mapStdOut(
        execution: ExecutionInfo,
        stdOut: Path,
        transformer: ResultEnvParam,
    ): ExtractedResult {
        val text = fileOperations.readTextBounded(stdOut, MAX_RESULT_BYTES) ?: return ExtractedResult(null, null)
        val result =
            runCatching {
                ResultToEnvMapper(execution.resultCode, readStdOut = { text }, readStdErr = { "" })
                    .mapToEnv(listOf(transformer))[transformer.envName]
            }.getOrNull()
        return ExtractedResult(result, null)
    }

    /** [watchedProcessId]'s last execution and the artifacts dir its paths are relative to; null when either is unknown. */
    private suspend fun lastExecution(watchedProcessId: Int): Pair<ExecutionInfo, Path>? {
        val execution = processManager.getProcessExecutions(watchedProcessId).lastOrNull() ?: return null
        val artifactsDir = processManager.getProcessInfo(watchedProcessId)?.artifactsDir ?: return null
        return execution to artifactsDir
    }

    /**
     * A result over [MAX_RESULT_BYTES] resumes by reference with a minted [ResultRef]; past
     * [RESULT_TRANSFORM_MAX_BYTES], where a ref could never be redeemed, with none and `tooLarge` set.
     */
    private suspend fun oversizedResult(
        watchedProcessId: Int,
        stdOutRel: Path,
        transformer: ResultEnvParam,
        size: Long,
        consumerAgent: String,
    ): ExtractedResult {
        if (size > RESULT_TRANSFORM_MAX_BYTES) {
            // The fetch endpoint answers 413 for a transform this large, so mint no ref and
            // mark the payload `resultTooLarge` instead. ADR-0025.
            logger.warn(
                "Watched process {} result of {} bytes exceeds the transform cap {}; resuming with resultTooLarge",
                watchedProcessId,
                size,
                RESULT_TRANSFORM_MAX_BYTES,
            )
            return ExtractedResult(null, null, tooLarge = true)
        }
        val token =
            resultTokenService.mint(
                watchedProcessId = watchedProcessId,
                path = stdOutRel.toString(),
                transformer = transformer,
                sizeBytes = size,
                consumerAgent = consumerAgent,
            )
        logger.info(
            "Watched process {} result of {} bytes exceeds cap {}; resuming by reference (token minted)",
            watchedProcessId,
            size,
            MAX_RESULT_BYTES,
        )
        return ExtractedResult(
            result = null,
            ref = ResultRef(watchedProcessId, stdOutRel.toString(), token, size),
        )
    }

    /** The resume payload a continuation delivers: the watched run's status and its extracted result. */
    fun buildResumePayload(
        status: ProcessStatus,
        processId: Int,
        extracted: ExtractedResult,
    ): String =
        Json.encodeToString(
            JsonObject.serializer(),
            JsonObject(
                buildMap {
                    put("status", JsonPrimitive(status.name))
                    put("processId", JsonPrimitive(processId))
                    put("result", extracted.result?.let { JsonPrimitive(it) } ?: JsonNull)
                    if (extracted.ref != null) put("resultRef", Json.encodeToJsonElement(extracted.ref))
                    if (extracted.tooLarge) put("resultTooLarge", JsonPrimitive(true))
                },
            ),
        )

    internal companion object {
        // Inline results over this size resume by reference (result = null) rather than
        // inflating the resume payload / env. See ADR-0023.
        const val MAX_RESULT_BYTES = 64L * 1024
    }
}
