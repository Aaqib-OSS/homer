package homer.app.infra

import homer.app.models.When
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * Evaluates a [When] predicate by running `bash -c <expr>` per expression, each with a fixed 5 s timeout. Exit 0 is
 * true, 1 false; ≥2 or a timeout (exit code `-1`) is [Result.EvalError] and the caller fails the agent. Caller
 * cancellation is re-thrown. [When.Operator.ALL] is AND, [When.Operator.ANY] is OR, short-circuiting. See ADR-0009.
 */
class WhenEvaluator(
    private val shell: ShellExecutor,
    private val artifactsDir: Path,
    private val fileOperations: FileOperations,
    // The predicate runs on the same exec channel as the command, so a loss there reaches the
    // caller's sink too; the default keeps every caller that cannot lose a channel unchanged (ADR-0103).
    private val execLoss: ExecLossSink = ExecLossSink.NONE,
) {
    sealed class Result {
        data object Run : Result()

        data class Skip(
            val reason: String,
        ) : Result()

        data class EvalError(
            val expression: String,
            val exitCode: Int,
            val stderrSummary: String,
        ) : Result()
    }

    suspend fun evaluate(
        clause: When?,
        env: Map<String, String>,
        commandIndex: Int,
        // A caller evaluating more than one predicate per command (an LLM step's escalate tiers,
        // ADR-0079) passes its own stem so the artifacts don't overwrite the command's `when` ones.
        artifactStem: String = "when_$commandIndex",
    ): Result {
        if (clause == null) return Result.Run

        clause.expressions.forEachIndexed { i, expr ->
            val outPath = artifactsDir.resolve("${artifactStem}_$i.out")
            val errPath = artifactsDir.resolve("${artifactStem}_$i.err")

            val res =
                try {
                    shell.cmd(
                        ExecRequest(command = listOf("bash", "-c", expr), timeout = EVAL_TIMEOUT, env = env),
                        ExecOutput(stdOut = outPath, stdErr = errPath, execLoss = execLoss),
                    )
                } catch (e: CancellationException) {
                    // Executors signal their own timeout with this class; a still-active caller
                    // means timeout, an inactive one a real kill (see class KDoc).
                    if (!currentCoroutineContext().isActive) throw e
                    return Result.EvalError(
                        expression = expr,
                        exitCode = -1,
                        stderrSummary = "predicate timed out after $EVAL_TIMEOUT",
                    )
                }

            when (res.exitCode) {
                // 0 = true; ALL: continue to next expression
                0 -> {
                    if (clause.operator == When.Operator.ANY) return Result.Run
                }

                // 1 = false; ANY: continue to next expression
                1 -> {
                    if (clause.operator == When.Operator.ALL) {
                        return Result.Skip("when.all expression #${i + 1} false: $expr")
                    }
                }

                // ≥2 = eval error
                else -> {
                    return Result.EvalError(
                        expression = expr,
                        exitCode = res.exitCode,
                        stderrSummary = readErrSummary(errPath),
                    )
                }
            }
        }

        return when (clause.operator) {
            When.Operator.ALL -> Result.Run

            // all expressions true
            When.Operator.ANY -> Result.Skip("when.any: no expression evaluated true")
        }
    }

    private fun readErrSummary(errPath: Path): String {
        // An over-cap `.err` is refused, not windowed: the summary is empty, and takeLast keeps the
        // file's tail only when the whole file fit under the cap (ADR-0047 amendment 2026-12-04).
        val text = fileOperations.readTextBounded(errPath, MAX_ERR_READ_BYTES) ?: return ""
        val tail = if (text.length <= ERR_TAIL_BYTES) text else text.takeLast(ERR_TAIL_BYTES)
        return tail.trim()
    }

    companion object {
        private val EVAL_TIMEOUT = 5.seconds
        private const val ERR_TAIL_BYTES = 200

        /** Well above the 200-byte tail the summary keeps, so no legitimate `.err` is refused. */
        private const val MAX_ERR_READ_BYTES: Long = 64L * 1024
    }
}
