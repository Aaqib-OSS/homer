package homer.app.auth.oidc

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OidcEndedSessionsTest {
    @Test
    fun `a key is ended once and remembered until its own deadline`() {
        var now = 1_000L
        val ended = OidcEndedSessions(nowMillis = { now })
        val deadline = now + 10 * ENDED_SESSION_FLOOR_MILLIS
        assertFalse(ended.isEnded("key"))
        assertTrue(ended.end("key", deadline))
        assertFalse(ended.end("key", deadline), "a second logout of the same token is not new")
        now = deadline - 1
        assertTrue(ended.isEnded("key"), "the mark outlives the floor until the deadline")
        now = deadline
        assertFalse(ended.isEnded("key"))
        assertTrue(ended.end("key", now + ENDED_SESSION_FLOOR_MILLIS), "an expired key is ended afresh")
    }

    @Test
    fun `each key keeps its own deadline`() {
        var now = 1_000L
        val ended = OidcEndedSessions(nowMillis = { now })
        ended.end("long", now + 3 * ENDED_SESSION_FLOOR_MILLIS)
        ended.end("short", now + 2 * ENDED_SESSION_FLOOR_MILLIS)
        now += 2 * ENDED_SESSION_FLOOR_MILLIS
        assertFalse(ended.isEnded("short"))
        assertTrue(ended.isEnded("long"), "an earlier deadline inserted later does not expire an older key")
    }

    @Test
    fun `a deadline already past is kept for the floor`() {
        var now = 1_000L
        val ended = OidcEndedSessions(nowMillis = { now })
        assertTrue(ended.end("expired-cookie", now - 1))
        now += ENDED_SESSION_FLOOR_MILLIS - 1
        assertTrue(ended.isEnded("expired-cookie"), "a renewal in flight at logout must still see the mark")
        now += 1
        assertFalse(ended.isEnded("expired-cookie"))
    }

    @Test
    fun `a full set drops expired keys before live ones`() {
        var now = 1_000L
        val ended = OidcEndedSessions(capacity = 2, nowMillis = { now })
        ended.end("expiring", now + ENDED_SESSION_FLOOR_MILLIS)
        ended.end("live", now + 3 * ENDED_SESSION_FLOOR_MILLIS)
        now += 2 * ENDED_SESSION_FLOOR_MILLIS
        assertTrue(ended.end("new", now + ENDED_SESSION_FLOOR_MILLIS))
        assertTrue(ended.isEnded("live"))
        assertTrue(ended.isEnded("new"))
        assertEquals(2, ended.size())
    }

    @Test
    fun `a full set of live keys evicts the one that expires soonest`() {
        val now = 1_000L
        val ended = OidcEndedSessions(capacity = 2, nowMillis = { now })
        ended.end("late", now + 5 * ENDED_SESSION_FLOOR_MILLIS)
        ended.end("soon", now + 2 * ENDED_SESSION_FLOOR_MILLIS)
        assertTrue(ended.end("third", now + 3 * ENDED_SESSION_FLOOR_MILLIS))
        assertFalse(ended.isEnded("soon"))
        assertTrue(ended.isEnded("late"), "the oldest key outlives a sooner deadline")
        assertTrue(ended.isEnded("third"))
        assertEquals(2, ended.size())
    }

    @Test
    fun `the set never holds more than its capacity and always keeps the latest key`() =
        runTest {
            checkAll(Arb.int(1..8), Arb.list(Arb.pair(Arb.int(0..20), Arb.int(0..10)), 0..64)) { capacity, ends ->
                var now = 1_000L
                val ended = OidcEndedSessions(capacity = capacity, nowMillis = { now })
                ends.forEach { (key, minutes) ->
                    now += 1_000
                    ended.end("key-$key", now + minutes * ENDED_SESSION_FLOOR_MILLIS)
                    assertTrue(ended.size() <= capacity)
                    assertTrue(ended.isEnded("key-$key"))
                }
            }
        }
}
