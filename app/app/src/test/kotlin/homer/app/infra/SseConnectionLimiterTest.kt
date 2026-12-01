package homer.app.infra

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SseConnectionLimiterTest {
    @Test
    fun `allows up to the cap then rejects, and frees a slot on release`() {
        val limiter = SseConnectionLimiter(maxPerCaller = 2)
        assertTrue(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("a"))
        assertFalse(limiter.tryAcquire("a"), "third concurrent stream is over the cap")

        limiter.release("a")
        assertTrue(limiter.tryAcquire("a"), "a released slot can be reacquired")
    }

    @Test
    fun `separate callers have separate budgets`() {
        val limiter = SseConnectionLimiter(maxPerCaller = 1)
        assertTrue(limiter.tryAcquire("a"))
        assertTrue(limiter.tryAcquire("b"))
        assertFalse(limiter.tryAcquire("a"))
    }

    @Test
    fun `release of an unknown key is a no-op`() {
        val limiter = SseConnectionLimiter(maxPerCaller = 1)
        limiter.release("never-acquired")
        assertTrue(limiter.tryAcquire("never-acquired"))
    }

    @Test
    fun `any sequence of acquires and releases matches a per-caller count capped at the limit`() =
        runTest {
            val ops = Arb.list(Arb.pair(Arb.boolean(), Arb.element("a", "b", "c")), 0..200)
            checkAll(Arb.int(0..4), ops) { max, sequence ->
                val limiter = SseConnectionLimiter(maxPerCaller = max)
                val model = mutableMapOf<String, Int>()
                sequence.forEach { (acquire, key) ->
                    val held = model[key] ?: 0
                    if (acquire) {
                        assertEquals(held < max, limiter.tryAcquire(key), "acquire $key holding $held of $max")
                        if (held < max) model[key] = held + 1
                    } else if (held > 0) {
                        limiter.release(key)
                        model[key] = held - 1
                    }
                }
            }
        }

    @Test
    fun `streams opened and closed in parallel never exceed the cap, and leave every slot free`() {
        val max = 2
        val threads = 8
        val rounds = 20_000
        val limiter = SseConnectionLimiter(maxPerCaller = max)
        val open = AtomicInteger()
        val peak = AtomicInteger()
        val start = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val workers =
                List(threads) {
                    pool.submit {
                        start.await()
                        repeat(rounds) {
                            if (limiter.tryAcquire("a")) {
                                peak.accumulateAndGet(open.incrementAndGet(), ::maxOf)
                                open.decrementAndGet()
                                limiter.release("a")
                            }
                        }
                    }
                }
            workers.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertTrue(peak.get() <= max, "peak ${peak.get()} open streams over the cap of $max")
        repeat(max) { assertTrue(limiter.tryAcquire("a"), "slot ${it + 1} is free again") }
        assertFalse(limiter.tryAcquire("a"), "the cap still holds after the churn")
    }
}
