package homer.app.infra

import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.PathNotFoundException
import homer.app.models.CommandResult
import homer.app.models.ResultEnvParam
import homer.app.models.ResultTransformer
import homer.app.models.SrcType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import kotlin.reflect.KClass

class ResultToEnvMapper internal constructor(
    private val exitCode: Int,
    readStdOut: () -> String,
    readStdErr: () -> String,
    private val boundedJsonPath: BoundedJsonPath = BoundedJsonPath.shared,
) {
    constructor(result: CommandResult, fileOperations: FileOperations) : this(
        result.exitCode,
        { result.stdOut.boundedRead(fileOperations) },
        { result.stdErr.boundedRead(fileOperations) },
    )

    // LazyThreadSafetyMode.NONE: one mapper per CommandResult, mapToEnv called once
    // from a single coroutine. Don't share a mapper across threads.
    private val stdOutContent by lazy(mode = LazyThreadSafetyMode.NONE) { readStdOut() }
    private val stdErrContent by lazy(mode = LazyThreadSafetyMode.NONE) { readStdErr() }
    private val stdOutJsonPath by lazy(mode = LazyThreadSafetyMode.NONE) { parseJsonPathDocument(stdOutContent) }
    private val stdErrJsonPath by lazy(mode = LazyThreadSafetyMode.NONE) { parseJsonPathDocument(stdErrContent) }

    fun mapToEnv(resultEnvParams: List<ResultEnvParam>): Map<String, String> =
        buildMap {
            // After one regex or JsonPath evaluation is shed, later params of that kind are skipped unevaluated:
            // the stall is one bounded evaluation, not one per param (ADR-0047 rule 4).
            val shedKinds = mutableSetOf<KClass<out ResultTransformer>>()
            resultEnvParams.forEach { param ->
                val kind = param.transformer::class
                if (kind in shedKinds) return@forEach
                val value =
                    when (val transformer = param.transformer) {
                        is ResultTransformer.JsonPath -> {
                            jsonPathValue(param, transformer) { shedKinds += kind }
                        }

                        is ResultTransformer.Regex -> {
                            regexValue(param, transformer) { shedKinds += kind }
                        }

                        ResultTransformer.Pass -> {
                            srcContent(param)
                        }
                    }

                value?.let { put(param.envName, it) }
            }
        }

    private fun srcContent(param: ResultEnvParam): String =
        when (param.src) {
            SrcType.STD_OUT -> stdOutContent
            SrcType.STD_ERR -> stdErrContent
            SrcType.RESULT_CODE -> exitCode.toString()
        } ?: ""

    private fun jsonPathValue(
        param: ResultEnvParam,
        transformer: ResultTransformer.JsonPath,
        onShed: () -> Unit,
    ): String? {
        val jsonPath =
            when (param.src) {
                SrcType.STD_OUT -> stdOutJsonPath
                SrcType.STD_ERR -> stdErrJsonPath
                SrcType.RESULT_CODE -> null
            }
        // A caller-supplied path over agent-written output is a ReDoS vector, so the evaluation is bounded; a
        // timeout or shed omits the value like an unmatched path (ADR-0047 rule 4).
        return try {
            jsonPathText(boundedJsonPath.readOrOmit(jsonPath, transformer.path, param.envName, logger, onShed))
        } catch (_: PathNotFoundException) {
            null
        }
    }

    private fun regexValue(
        param: ResultEnvParam,
        transformer: ResultTransformer.Regex,
        onShed: () -> Unit,
    ): String? {
        // An author-supplied pattern over attacker-influenceable content is a ReDoS vector, so the match is bounded;
        // a timeout or uncompilable pattern omits the value (ADR-0047 rule 4).
        val match = BoundedRegex.findOrOmit(transformer.regex, srcContent(param), param.envName, logger, onShed)
        return match?.let { matchResult ->
            if (transformer.group != null) {
                matchResult.groupValues[transformer.group]
            } else {
                matchResult.value
            }
        }
    }

    /**
     * Builds a JsonPath document from a command's stdout/stderr: single-document JSON as-is, or NDJSON lines
     * (Claude's `stream-json`) re-assembled into one array. Returns null when neither parses.
     */
    private fun parseJsonPathDocument(content: String): DocumentContext? {
        if (content.isBlank()) return null
        // A single JSON value parses strictly; NDJSON fails on the data after its first line's value, which
        // tells the two apart.
        if (runCatching { Json.parseToJsonElement(content) }.isSuccess) {
            return BoundedJsonPath.parse(content)
        }
        return runCatching {
            val events =
                content
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .map { LlmOutputJson.parseToJsonElement(it) }
                    .toList()
            if (events.isEmpty()) null else BoundedJsonPath.parse(JsonArray(events).toString())
        }.getOrNull()
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(ResultToEnvMapper::class.java)
    }
}

/**
 * Sits above the executors' output cap (`server.maxOutputBytes`, 10 MiB by default); raising that config
 * past this fixed cap makes the mapper refuse what a run produced. A linked, non-regular or over-cap
 * file fails like a missing one (CWE-400, CWE-59, ADR-0047 rules 2 and 4).
 */
private const val MAX_RESULT_FILE_BYTES: Long = 64L * 1024 * 1024

/** The file's text, or an [IOException] naming the path and the cap — never its contents. */
private fun Path.boundedRead(fileOperations: FileOperations): String =
    fileOperations.readTextBounded(this, MAX_RESULT_FILE_BYTES)
        ?: throw IOException("Refusing to read $this: not a regular single-link file of at most $MAX_RESULT_FILE_BYTES bytes")
