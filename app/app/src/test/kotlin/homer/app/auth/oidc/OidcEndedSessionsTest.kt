package homer.app.auth.oidc

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OidcEndedSessionsTest {
    @Test
    fun `a key is ended once and remembered until its expiry`() {
        var now = 1_000L
        val ended = OidcEndedSessions(nowMillis = { now })
        assertFalse(ended.isEnded("key"))
        assertTrue(ended.end("key"))
        assertFalse(ended.end("key"), "a second logout of the same token is not new")
        now += ENDED_SESSION_TTL_MILLIS - 1
        assertTrue(ended.isEnded("key"))
        now += 1
        assertFalse(ended.isEnded("key"))
        assertTrue(ended.end("key"), "an expired key is ended afresh")
    }

    @Test
    fun `a full set of live keys evicts the oldest and keeps the newest`() {
        val ended = OidcEndedSessions(capacity = 2, nowMillis = { 1_000L })
        ended.end("first")
        ended.end("second")
        assertTrue(ended.end("third"))
        assertFalse(ended.isEnded("first"))
        assertTrue(ended.isEnded("second"))
        assertTrue(ended.isEnded("third"))
        assertEquals(2, ended.size())
    }

    @Test
    fun `the set never holds more than its capacity and always keeps the latest key`() =
        runTest {
            checkAll(Arb.int(1..8), Arb.list(Arb.int(0..20), 0..64)) { capacity, keys ->
                val ended = OidcEndedSessions(capacity = capacity, nowMillis = { 1_000L })
                keys.forEach { key ->
                    ended.end("key-$key")
                    assertTrue(ended.size() <= capacity)
                    assertTrue(ended.isEnded("key-$key"))
                }
            }
        }
}
