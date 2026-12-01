package homer.app.infra

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.jayway.jsonpath.DocumentContext
import com.jayway.jsonpath.JsonPath
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * [BoundedJsonPath]'s denial paths (ADR-0047 rule 8): a `=~` filter that backtracks is bounded, the pool never
 * runs more evaluations at once than its permits, and a cancelled evaluation stops at the next element it reads.
 */
class BoundedJsonPathTest {
    // The ticket's `(a+)+$` is linearized by the JDK engine (measured: ~0ms over 30 a's), so the measurements use
    // a backreference, which cannot be linearized — the pattern BoundedRegexTest bounds too.
    private val catastrophicPath = "\$[?(@.v =~ /(a+)+\\1b/)]"

    private fun documentOf(aRun: Int): DocumentContext =
        JsonPath.using(BoundedJsonPath.configuration).parse("{\"v\":\"" + "a".repeat(aRun) + "\"}")

    @Test
    fun `an unbounded filter evaluation backtracks far past any ordinary path`() {
        val started = System.nanoTime()
        val value = documentOf(26).read<Any>(catastrophicPath)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertEquals("[]", jsonPathText(value))
        assertTrue(
            elapsedMs > 200,
            "the unbounded evaluation should take far longer than an ordinary path, took ${elapsedMs}ms",
        )
    }

    // A RESULT_CODE src pairs a JsonPath transformer with no document at all: the null branch returns
    // before any pool submission, so it can never fail with a timeout-shaped error.
    @Test
    fun `a read of a null document returns null without submitting to the pool`() {
        val bounded = BoundedJsonPath(timeoutMs = 200)

        assertEquals(null, bounded.read(null, "\$.a"))
    }

    @Test
    fun `a catastrophic filter fails its evaluation within the budget instead of blocking the caller`() {
        val bounded = BoundedJsonPath(timeoutMs = 200)
        val document = documentOf(26)

        val started = System.nanoTime()
        val failure = assertThrows<BoundedJsonPath.JsonPathTimeoutException> { bounded.read(document, catastrophicPath) }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue(elapsedMs < 1_000, "the caller must return at the budget, not after the match: ${elapsedMs}ms")
        assertFalse(failure.message.orEmpty().contains("aaaa"), "the failure must not carry the document: ${failure.message}")
        assertFalse(failure.message.orEmpty().contains("(a+)+"), "the failure must not carry the path: ${failure.message}")
    }

    @Test
    fun `the pool never runs more evaluations than its permits and sheds the excess at once`() {
        val workers = 2
        val bounded = BoundedJsonPath(workers = workers, queueCapacity = 2, timeoutMs = 1_000)
        val release = CountDownLatch(1)
        val inFlight = AtomicInteger()
        val threads = ConcurrentHashMap.newKeySet<Long>()
        val document = blockingDocument(release, inFlight, threads)
        val callers = Executors.newFixedThreadPool(workers + 3)
        try {
            // Five callers for two permits and a two-slot queue: whichever way they race, at least one
            // submission is past the pool and its queue, and every caller still comes back within the bound.
            val outcomes =
                (1..workers + 3)
                    .map {
                        callers.submit(
                            Callable {
                                val started = System.nanoTime()
                                val failure = runCatching { bounded.read(document, "\$.MARKER_PATH") }.exceptionOrNull()
                                (System.nanoTime() - started) / 1_000_000 to failure?.let { it::class.simpleName }
                            },
                        )
                    }.map { it.get(30, TimeUnit.SECONDS) }

            val shed = outcomes.filter { it.second == "JsonPathShedException" }
            assertTrue(shed.isNotEmpty(), "a submission past the pool and its queue must be shed: $outcomes")
            assertTrue(shed.all { it.first < 100 }, "a shed submission must be refused at once: $outcomes")
            assertEquals(workers, inFlight.get(), "the pool should have been saturated by the test")
            assertTrue(threads.size <= workers, "the pool must not create more than $workers workers, saw ${threads.size}")
        } finally {
            release.countDown()
            callers.shutdownNow()
        }
    }

    @Test
    fun `a shed submission is logged with the env name and the path length, never the path itself`() {
        val workers = 2
        val bounded = BoundedJsonPath(workers = workers, queueCapacity = 2, timeoutMs = 1_000)
        val release = CountDownLatch(1)
        val document = blockingDocument(release, AtomicInteger(), ConcurrentHashMap.newKeySet())
        val callers = Executors.newFixedThreadPool(workers + 3)
        val logger = LoggerFactory.getLogger(BoundedJsonPathTest::class.java) as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            (1..workers + 3)
                .map {
                    callers.submit(Callable { bounded.readOrOmit(document, "\$.SECRET_PATH_MARKER", "SECRET_ENV", logger) })
                }.forEach { it.get(30, TimeUnit.SECONDS) }

            val warnings = appender.list.filter { it.level.levelStr == "WARN" }.map { it.formattedMessage }
            assertTrue(warnings.any { it.contains("was shed") }, "a submission past the pool and its queue must be shed: $warnings")
            assertTrue(warnings.all { it.contains("SECRET_ENV") }, "every warning must name the env var, got $warnings")
            assertTrue(warnings.none { it.contains("SECRET_PATH_MARKER") }, "a warning must not carry the path: $warnings")
        } finally {
            release.countDown()
            callers.shutdownNow()
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `a permit comes back once an evaluation that outlives its cancel ends`() {
        val bounded = BoundedJsonPath(workers = 1, queueCapacity = 1, timeoutMs = 200)
        val release = CountDownLatch(1)
        val document = blockingDocument(release, AtomicInteger(), ConcurrentHashMap.newKeySet())

        assertThrows<BoundedJsonPath.JsonPathTimeoutException> { bounded.read(document, "\$.a") }
        // The evaluation holds its permit past the cancel (AR-18), so the queued one times out too.
        assertThrows<BoundedJsonPath.JsonPathTimeoutException> { bounded.read(document, "\$.a") }

        release.countDown()

        // The worker still holds the permit while it finishes the abandoned evaluation and drains the cancelled
        // submission behind it, so a read taken now is shed; once both are done the permit is back for good.
        val ordinary = JsonPath.using(BoundedJsonPath.configuration).parse("{\"a\":1}")
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            var value: Any? = null
            while (value == null) value = readOrNull(bounded, ordinary)
            assertEquals(1, value, "the permit is back once the evaluation ended")
        }
    }

    /** Reads `$.a`, or `null` while the single permit is still held. */
    private fun readOrNull(
        bounded: BoundedJsonPath,
        document: DocumentContext,
    ): Any? =
        try {
            bounded.read(document, "\$.a")
        } catch (_: BoundedJsonPath.JsonPathTimeoutException) {
            null
        }

    @Test
    fun `a cancelled filter stops between array elements instead of running to the end`() {
        // 1,000 elements of a moderately slow match: the whole evaluation is seconds, the one element in
        // flight at the cancel is milliseconds.
        val elements = (1..1_000).joinToString(",", "[", "]") { "{\"v\":\"" + "a".repeat(16) + "\"}" }
        val bounded = BoundedJsonPath(workers = 1, queueCapacity = 1, timeoutMs = 100)
        val document = JsonPath.using(BoundedJsonPath.configuration).parse(elements)

        assertThrows<BoundedJsonPath.JsonPathTimeoutException> { bounded.read(document, catastrophicPath) }

        // The interrupt is checked before the next element's property read, so the worker aborts long before
        // the elements it had left; the single permit is back well inside this evaluation's own budget.
        val ordinary = JsonPath.using(BoundedJsonPath.configuration).parse("{\"a\":1}")
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            assertEquals(1, bounded.read(ordinary, "\$.a"), "the cancelled evaluation must stop, freeing its permit")
        }
    }
}

/**
 * A document whose every read blocks until [release] opens, counting the evaluations in flight and the workers
 * they run on. It ignores the cancel's interrupt, as a `=~` match on a plain `String` does (AR-18).
 */
private fun blockingDocument(
    release: CountDownLatch,
    inFlight: AtomicInteger,
    threads: MutableSet<Long>,
): DocumentContext =
    mockk {
        every { read<Any>(any<String>()) } answers {
            inFlight.incrementAndGet()
            threads += Thread.currentThread().threadId()
            while (true) {
                try {
                    release.await()
                    break
                } catch (_: InterruptedException) {
                    // keep waiting
                }
            }
            "blocked"
        }
    }
