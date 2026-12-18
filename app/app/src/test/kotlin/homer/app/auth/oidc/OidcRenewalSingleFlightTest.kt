package homer.app.auth.oidc

import io.kotest.property.Arb
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OidcRenewalSingleFlightTest {
    @Test
    fun `refreshTokenKey is the lowercase SHA-256 hex of the token`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            refreshTokenKey("abc"),
        )
        assertNotEquals(refreshTokenKey("abc"), refreshTokenKey("abd"))
        assertNotEquals("abc", refreshTokenKey("abc"))
    }

    @Test
    fun `refreshTokenKey always produces 64 lowercase hex characters and separates distinct tokens`() =
        runTest {
            val hex = Regex("[0-9a-f]{64}")
            checkAll(Arb.string(0..64)) { token ->
                val key = refreshTokenKey(token)
                assertTrue(hex.matches(key), "$key is not 64 lowercase hex characters")
                assertEquals(key, refreshTokenKey(token))
            }
            checkAll(Arb.string(0..64), Arb.string(0..64)) { first, second ->
                if (first != second) assertNotEquals(refreshTokenKey(first), refreshTokenKey(second))
            }
        }

    @Test
    fun `concurrent calls for one key share one operation`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>()
            val calls = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val jobs =
                (1..3).map {
                    async {
                        flight.run("key") {
                            calls.incrementAndGet()
                            started.complete(Unit)
                            gate.await()
                            42
                        }
                    }
                }
            started.await()
            gate.complete(Unit)
            jobs.awaitAll().forEach { assertEquals(RenewalFlightResult.Completed(42), it) }
            assertEquals(1, calls.get())
        }

    @Test
    fun `a finished result is reused inside the tail and recomputed after it`() =
        runTest {
            var now = 1_000L
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { now })
            val calls = AtomicInteger()

            suspend fun operation(): Int = calls.incrementAndGet()
            assertEquals(RenewalFlightResult.Completed(1), flight.run("key") { operation() })
            now += RENEWAL_TAIL_MILLIS - 1
            assertEquals(RenewalFlightResult.Completed(1), flight.run("key") { operation() })
            assertEquals(1, calls.get())
            assertEquals(1, flight.size())
            now += 1
            assertEquals(RenewalFlightResult.Completed(2), flight.run("key") { operation() })
            assertEquals(2, calls.get())
        }

    @Test
    fun `a full map answers Busy without evicting tail entries`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { 1_000L })
            repeat(MAX_RENEWAL_ENTRIES) { index ->
                assertEquals(RenewalFlightResult.Completed(index), flight.run("key-$index") { index })
            }
            assertEquals(MAX_RENEWAL_ENTRIES, flight.size())
            assertEquals(RenewalFlightResult.Busy, flight.run("key-extra") { error("must not run") })
            assertEquals(MAX_RENEWAL_ENTRIES, flight.size())
            assertEquals(RenewalFlightResult.Completed(0), flight.run("key-0") { error("must not run") })
        }

    @Test
    fun `a result the predicate refuses is not kept`() =
        runTest {
            val flight =
                OidcRenewalSingleFlight<Int>(
                    nowMillis = { 1_000L },
                    shouldCache = { it >= 0 },
                )
            val calls = AtomicInteger()

            suspend fun operation(): Int {
                calls.incrementAndGet()
                return -1
            }
            assertEquals(RenewalFlightResult.Completed(-1), flight.run("key") { operation() })
            assertEquals(0, flight.size())
            assertEquals(RenewalFlightResult.Completed(-1), flight.run("key") { operation() })
            assertEquals(2, calls.get())
            assertEquals(RenewalFlightResult.Completed(5), flight.run("key") { 5 })
            assertEquals(1, flight.size())
        }

    @Test
    fun `a call over the in-flight bound answers Busy and is not stored`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(maxInFlight = 1)
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val first =
                async {
                    flight.run("first") {
                        started.complete(Unit)
                        gate.await()
                        1
                    }
                }
            started.await()
            var secondCalls = 0
            assertEquals(
                RenewalFlightResult.Busy,
                flight.run("second") {
                    secondCalls++
                    2
                },
            )
            assertEquals(0, secondCalls)
            assertEquals(1, flight.size())
            gate.complete(Unit)
            assertEquals(RenewalFlightResult.Completed(1), first.await())
            assertEquals(
                RenewalFlightResult.Completed(2),
                flight.run("second") {
                    secondCalls++
                    2
                },
            )
            assertEquals(1, secondCalls)
        }

    @Test
    fun `an exception removes the entry and propagates to the caller`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { 1_000L })
            assertFailsWith<IllegalStateException> {
                flight.run("key") { throw IllegalStateException("boom") }
            }
            assertEquals(0, flight.size())
            assertEquals(RenewalFlightResult.Completed(7), flight.run("key") { 7 })
        }

    @Test
    fun `cancellation removes the entry so a later call runs`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { 1_000L })
            val started = CompletableDeferred<Unit>()
            val job =
                launch {
                    flight.run("key") {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }
            started.await()
            assertEquals(RenewalFlightResult.Completed(1), flight.run("other") { 1 })
            assertEquals(2, flight.size())
            job.cancelAndJoin()
            assertEquals(1, flight.size())
            assertEquals(RenewalFlightResult.Completed(5), flight.run("key") { 5 })
        }

    @Test
    fun `a cancelled leader answers its waiters with the shed result instead of its cancellation`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { 1_000L })
            val started = CompletableDeferred<Unit>()
            val leader =
                launch {
                    flight.run("key") {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }
            started.await()
            val waiter = async { flight.run("key") { error("a waiter never runs the operation") } }
            runCurrent()
            leader.cancelAndJoin()
            assertEquals(RenewalFlightResult.Busy, waiter.await())
            assertEquals(0, flight.size())
            assertEquals(RenewalFlightResult.Completed(5), flight.run("key") { 5 })
        }

    @Test
    fun `forget drops a kept result so the next call runs afresh`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { 1_000L })
            assertEquals(RenewalFlightResult.Completed(1), flight.run("key") { 1 })
            assertEquals(RenewalFlightResult.Completed(1), flight.run("other") { 1 })
            flight.forget("key")
            assertEquals(1, flight.size())
            assertEquals(RenewalFlightResult.Completed(2), flight.run("key") { 2 })
            assertEquals(RenewalFlightResult.Completed(1), flight.run("other") { error("must not run") })
        }

    @Test
    fun `forget during a call keeps its waiters and lets the next call run`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { 1_000L })
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val leader =
                async {
                    flight.run("key") {
                        started.complete(Unit)
                        gate.await()
                        1
                    }
                }
            started.await()
            val waiter = async { flight.run("key") { error("a waiter never runs the operation") } }
            runCurrent()
            flight.forget("key")
            val nextStarted = CompletableDeferred<Unit>()
            val nextGate = CompletableDeferred<Unit>()
            val next =
                async {
                    flight.run("key") {
                        nextStarted.complete(Unit)
                        nextGate.await()
                        2
                    }
                }
            nextStarted.await()
            gate.complete(Unit)
            assertEquals(RenewalFlightResult.Completed(1), leader.await())
            assertEquals(RenewalFlightResult.Completed(1), waiter.await())
            val joiner = async { flight.run("key") { error("the newer call is still in flight") } }
            runCurrent()
            nextGate.complete(Unit)
            assertEquals(RenewalFlightResult.Completed(2), next.await())
            assertEquals(RenewalFlightResult.Completed(2), joiner.await())
        }

    @Test
    fun `a forgotten call that fails leaves the newer entry in place`() =
        runTest {
            val flight = OidcRenewalSingleFlight<Int>(nowMillis = { 1_000L })
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val leader =
                async {
                    runCatching {
                        flight.run("key") {
                            started.complete(Unit)
                            gate.await()
                            error("boom")
                        }
                    }
                }
            started.await()
            flight.forget("key")
            assertEquals(RenewalFlightResult.Completed(2), flight.run("key") { 2 })
            gate.complete(Unit)
            assertTrue(leader.await().isFailure)
            assertEquals(RenewalFlightResult.Completed(2), flight.run("key") { error("must not run") })
        }
}
