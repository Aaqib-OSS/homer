package homer.app.infra

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HmacReplayCacheTest {
    @Test
    fun `first use is accepted, immediate reuse within ttl is a replay`() {
        val cache = HmacReplayCache(nowMs = { 1_000L })
        assertTrue(cache.firstUse("k:sig", ttlMillis = 10_000))
        assertFalse(cache.firstUse("k:sig", ttlMillis = 10_000))
    }

    @Test
    fun `distinct keys do not collide`() {
        val cache = HmacReplayCache(nowMs = { 1_000L })
        assertTrue(cache.firstUse("k:sigA", ttlMillis = 10_000))
        assertTrue(cache.firstUse("k:sigB", ttlMillis = 10_000))
    }

    @Test
    fun `reuse after the ttl lapses is accepted again`() {
        var now = 1_000L
        val cache = HmacReplayCache(nowMs = { now })
        assertTrue(cache.firstUse("k:sig", ttlMillis = 5_000))
        now = 6_001L // past expiry (1_000 + 5_000)
        assertTrue(cache.firstUse("k:sig", ttlMillis = 5_000))
    }

    @Test
    fun `stays bounded and evicts under the entry cap`() {
        var now = 0L
        val cache = HmacReplayCache(nowMs = { now }, maxEntries = 8)
        // Insert well past the cap with short ttls; expired entries are pruned so
        // the cache never grows unbounded.
        repeat(100) { i ->
            now = i.toLong()
            assertTrue(cache.firstUse("k:sig$i", ttlMillis = 3))
        }
        // A fresh, never-seen signature is still accepted after all that churn.
        now = 1_000L
        assertTrue(cache.firstUse("k:final", ttlMillis = 3))
    }

    @Test
    fun `does not evict a live marker under the cap and fails closed on a new signature`() {
        val cache = HmacReplayCache(nowMs = { 1_000L }, maxEntries = 4)
        // Fill the cache with live (unexpired) markers at a fixed time.
        repeat(4) { i -> assertTrue(cache.firstUse("victim:sig$i", ttlMillis = 10_000)) }
        // A new distinct signature cannot be recorded without evicting a live marker,
        // so it is rejected (fail closed) rather than dropping a victim's entry.
        assertFalse(cache.firstUse("attacker:flood", ttlMillis = 10_000))
        // Every victim marker survived the flood — a replay of each is still detected.
        repeat(4) { i -> assertFalse(cache.firstUse("victim:sig$i", ttlMillis = 10_000)) }
    }

    @Test
    fun `reclaims expired entries to admit a new signature at the cap`() {
        var now = 1_000L
        val cache = HmacReplayCache(nowMs = { now }, maxEntries = 4)
        repeat(4) { i -> assertTrue(cache.firstUse("k:sig$i", ttlMillis = 5_000)) }
        // Once the live markers expire, a new signature is admitted again (the cap
        // reclaims expired entries, it does not permanently wedge).
        now = 6_001L
        assertTrue(cache.firstUse("k:new", ttlMillis = 5_000))
    }

    @Test
    fun `a new marker that brings the cache to exactly the cap is accepted without reclaiming`() {
        var now = 1_000L
        val cache = HmacReplayCache(nowMs = { now }, maxEntries = 4)
        assertTrue(cache.firstUse("k:expired", ttlMillis = 1_000))
        assertTrue(cache.firstUse("k:liveA", ttlMillis = 10_000))
        assertTrue(cache.firstUse("k:liveB", ttlMillis = 10_000))
        now = 2_001L // k:expired lapsed; the cache holds 3 entries
        // The 4th marker reaches the cap without reclaiming; the 5th is one over and reclaims k:expired.
        assertTrue(cache.firstUse("k:at-cap", ttlMillis = 10_000))
        assertTrue(cache.firstUse("k:over-cap", ttlMillis = 10_000))
        // With nothing left expired, a further marker fails closed (ADR-0010).
        assertFalse(cache.firstUse("k:rejected", ttlMillis = 10_000))
    }

    @Test
    fun `one over the cap reclaims only expired markers and every live marker is still a replay`() {
        var now = 1_000L
        val cache = HmacReplayCache(nowMs = { now }, maxEntries = 4)
        assertTrue(cache.firstUse("k:expired0", ttlMillis = 1_000))
        assertTrue(cache.firstUse("k:expired1", ttlMillis = 1_000))
        assertTrue(cache.firstUse("k:live0", ttlMillis = 10_000))
        assertTrue(cache.firstUse("k:live1", ttlMillis = 10_000))
        now = 2_001L

        assertTrue(cache.firstUse("k:new", ttlMillis = 10_000))

        assertFalse(cache.firstUse("k:live0", ttlMillis = 10_000), "a live marker must not be evicted (ADR-0010)")
        assertFalse(cache.firstUse("k:live1", ttlMillis = 10_000), "a live marker must not be evicted (ADR-0010)")
        assertFalse(cache.firstUse("k:new", ttlMillis = 10_000), "the admitted marker is live")
    }

    @Test
    fun `a marker rejected by a full cache is not recorded`() {
        var now = 1_000L
        val cache = HmacReplayCache(nowMs = { now }, maxEntries = 4)
        repeat(4) { i -> assertTrue(cache.firstUse("k:live$i", ttlMillis = 5_000)) }

        // The rejection's ttl outlives the live markers': a recorded rejection would still be
        // live after they expire, so the accept below proves it was never stored (ADR-0010).
        assertFalse(cache.firstUse("k:retry", ttlMillis = 100_000))

        now = 6_001L // past the live markers' expiry only
        assertTrue(cache.firstUse("k:retry", ttlMillis = 5_000))
    }
}
