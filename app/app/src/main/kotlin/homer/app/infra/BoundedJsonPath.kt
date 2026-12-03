package homer.app.infra

import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.spi.json.JsonSmartJsonProvider
import org.slf4j.Logger
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs JsonPath evaluation under a wall-clock bound so a caller-supplied `=~` filter cannot pin a CPU
 * (CWE-1333); a timeout raises [JsonPathTimeoutException]. The pool and queue are bounded, and past them a
 * submission is shed as [JsonPathShedException]. Mirrors [BoundedRegex]; see ADR-0047 rules 4-5.
 */
internal class BoundedJsonPath(
    workers: Int = WORKER_THREADS,
    queueCapacity: Int = QUEUE_CAPACITY,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private val executor =
        ThreadPoolExecutor(
            workers,
            workers,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(queueCapacity),
            { r -> Thread(r, "bounded-jsonpath").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )

    open class JsonPathTimeoutException(
        timeoutMs: Long,
        message: String = "JsonPath evaluation exceeded ${timeoutMs}ms (possible catastrophic backtracking)",
    ) : RuntimeException(message)

    /**
     * The evaluation never ran: the pool and its queue were full, so the submission was shed.
     * A [JsonPathTimeoutException], so a caller failing closed on a timeout fails closed on a shed too.
     */
    class JsonPathShedException(
        timeoutMs: Long,
    ) : JsonPathTimeoutException(timeoutMs, "JsonPath submission shed: all evaluation workers are busy (pool saturated)")

    /** Evaluates [path] against [document]; `null` when there is no document to evaluate. */
    fun read(
        document: DocumentContext?,
        path: String,
    ): Any? = if (document == null) null else run { document.read<Any>(path) }

    /**
     * Reads [path] from [document], or `null` when the evaluation times out or the pool sheds it; [onShed] runs on
     * both. Only [envName] and the path's length are logged, as neither the path nor the result is safe to log
     * (ADR-0047 rule 7).
     */
    fun readOrOmit(
        document: DocumentContext?,
        path: String,
        envName: String,
        logger: Logger,
        onShed: () -> Unit = {},
    ): Any? =
        try {
            read(document, path)
        } catch (_: JsonPathShedException) {
            onShed()
            logger.warn("JsonPath ({} chars) for '{}' was shed: evaluation pool saturated; omitting value", path.length, envName)
            null
        } catch (_: JsonPathTimeoutException) {
            onShed()
            logger.warn("JsonPath ({} chars) for '{}' exceeded the time bound; omitting value", path.length, envName)
            null
        }

    private fun <T> run(block: () -> T): T {
        val future =
            try {
                // The flag is cleared at start and on completion: a cancel landing after the completion
                // clear would otherwise poison the next evaluation on that thread as a phantom timeout (AR-18).
                executor.submit(
                    Callable {
                        Thread.interrupted()
                        try {
                            block()
                        } finally {
                            Thread.interrupted()
                        }
                    },
                )
            } catch (_: RejectedExecutionException) {
                // Pool and queue are full: shed the caller rather than let the backlog grow.
                throw JsonPathShedException(timeoutMs)
            }
        // Each catch yields the failure to throw, so the block's own exception is rethrown as itself rather
        // than wrapped in an ExecutionException, and a worker cancelled by the timeout reads as a timeout.
        val failure =
            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true) // interrupts the worker; its next provider call throws
                JsonPathTimeoutException(timeoutMs)
            } catch (e: ExecutionException) {
                when (val cause = e.cause) {
                    is InterruptedException, is InterruptedJsonPathException -> JsonPathTimeoutException(timeoutMs)
                    null -> e
                    else -> cause
                }
            }
        throw failure
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5000L

        /** Evaluations at once; a submission waits for a worker at most [DEFAULT_TIMEOUT_MS]. */
        private const val WORKER_THREADS = 4

        /** Submissions queued behind those workers; past this one a caller is shed, never left waiting. */
        private const val QUEUE_CAPACITY = 16

        /** Documents a bounded read evaluates: parsed with the interrupt-checking provider, results unchanged. */
        val configuration: Configuration = Configuration.builder().jsonProvider(InterruptibleJsonProvider()).build()

        /**
         * Parses [content] with [configuration], the only documents a bounded [read] can interrupt (AR-18);
         * `null` when it does not parse. Every document handed to [read] must come through here.
         */
        fun parse(content: String): DocumentContext? = runCatching { JsonPath.using(configuration).parse(content) }.getOrNull()

        val shared = BoundedJsonPath()
    }
}

/** Thrown by [InterruptibleJsonProvider] when the evaluating thread is interrupted mid-evaluation. */
private class InterruptedJsonPathException : RuntimeException()

/**
 * [JsonSmartJsonProvider] that checks the worker's interrupt flag before each element access, so a filter
 * cancelled by [BoundedJsonPath] stops between array elements. It only adds the check, so results are
 * unchanged; a single `=~` match runs on a plain `String` and is not interruptible (AR-18).
 */
private class InterruptibleJsonProvider : JsonSmartJsonProvider() {
    override fun getMapValue(
        obj: Any?,
        key: String?,
    ): Any? {
        checkInterrupted()
        return super.getMapValue(obj, key)
    }

    override fun getArrayIndex(
        obj: Any?,
        index: Int,
    ): Any? {
        checkInterrupted()
        return super.getArrayIndex(obj, index)
    }

    override fun toIterable(obj: Any?): Iterable<*> {
        checkInterrupted()
        return super.toIterable(obj)
    }

    private fun checkInterrupted() {
        if (Thread.interrupted()) throw InterruptedJsonPathException()
    }
}
