package homer.app.auth.oidc

import homer.app.models.Action
import homer.app.models.Grant
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcAuthorityDirectoryTest {
    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this
    }

    private fun settings(
        access: OidcAccessRule = OidcAccessRule("groups", listOf("member")),
        mappings: List<OidcMapping> =
            listOf(
                OidcMapping(
                    "groups",
                    "member",
                    grants = listOf(Grant(listOf("alpha"), listOf(Action.READ))),
                ),
            ),
        sessionMaxAgeMin: Int = 60,
    ): OidcSettings =
        OidcSettings(
            issuer = "https://idp.example.com",
            clientId = "homer-client",
            clientSecret = "client-secret-value",
            redirectUri = "https://homer.example.com/api/v1/auth/oidc/callback",
            access = access,
            mappings = mappings,
            sessionSecret = "s".repeat(40),
            sessionMaxAgeMin = sessionMaxAgeMin,
        )

    private fun memberClaims() = mapOf("groups" to setOf("member"))

    @Test
    fun `confirm grantsFor and remove manage one principal entry`() {
        val directory = OidcAuthorityDirectory({ settings() }, MutableClock(Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(directory.confirm("alice", memberClaims()))
        val held = assertNotNull(directory.grantsFor("alice"))
        assertFalse(held.admin)
        assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), held.grants)
        directory.remove("alice")
        assertNull(directory.grantsFor("alice"))
    }

    @Test
    fun `a mapping uses the current settings on each read`() {
        var current = settings()
        val directory = OidcAuthorityDirectory({ current }, MutableClock(Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(directory.confirm("alice", memberClaims()))
        assertFalse(assertNotNull(directory.grantsFor("alice")).admin)
        current =
            settings(
                mappings = listOf(OidcMapping("groups", "member", role = "admin")),
            )
        assertTrue(assertNotNull(directory.grantsFor("alice")).admin)
    }

    @Test
    fun `a lapsed entry counts as absent`() {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val directory = OidcAuthorityDirectory({ settings(sessionMaxAgeMin = 10) }, clock)
        assertTrue(directory.confirm("alice", memberClaims()))
        clock.now = clock.now.plus(Duration.ofMinutes(10))
        assertNull(directory.grantsFor("alice"))
    }

    @Test
    fun `capacity refuses a new principal and a lapsed entry frees a slot`() {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val directory = OidcAuthorityDirectory({ settings(sessionMaxAgeMin = 10) }, clock)
        repeat(MAX_OIDC_PRINCIPALS) { i ->
            assertTrue(directory.confirm("user-$i", memberClaims()))
        }
        assertFalse(directory.confirm("one-too-many", memberClaims()))
        assertTrue(directory.confirm("user-0", memberClaims()), "an existing principal still confirms at capacity")
        clock.now = clock.now.plus(Duration.ofMinutes(11))
        assertTrue(directory.confirm("after-lapse", memberClaims()))
    }

    @Test
    fun `null settings grant nothing and refuse confirmation`() {
        val directory = OidcAuthorityDirectory({ null }, MutableClock(Instant.parse("2026-01-01T00:00:00Z")))
        assertFalse(directory.confirm("alice", memberClaims()))
        assertNull(directory.grantsFor("alice"))
    }

    @Test
    fun `not-allowed and no-mapping entries grant nothing`() {
        val directory = OidcAuthorityDirectory({ settings() }, MutableClock(Instant.parse("2026-01-01T00:00:00Z")))
        assertTrue(directory.confirm("outsider", mapOf("groups" to setOf("other"))))
        assertNull(directory.grantsFor("outsider"))
        val unmappedDirectory =
            OidcAuthorityDirectory(
                { settings(mappings = listOf(OidcMapping("groups", "staff", role = "admin"))) },
                MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
            )
        assertTrue(unmappedDirectory.confirm("unmapped", mapOf("groups" to setOf("member"))))
        assertNull(unmappedDirectory.grantsFor("unmapped"))
    }

    @Test
    fun `seedIfAbsent seeds an absent principal and respects capacity`() {
        val directory = OidcAuthorityDirectory({ settings() }, MutableClock(Instant.parse("2026-01-01T00:00:00Z")))
        directory.seedIfAbsent("alice", memberClaims())
        assertNotNull(directory.grantsFor("alice"))
        directory.seedIfAbsent("alice", mapOf("groups" to setOf("other")))
        assertNotNull(directory.grantsFor("alice"), "an existing entry is not reseeded")
        repeat(MAX_OIDC_PRINCIPALS - 1) { i ->
            assertTrue(directory.confirm("user-$i", memberClaims()))
        }
        directory.seedIfAbsent("overflow", memberClaims())
        assertNull(directory.grantsFor("overflow"), "seeding refuses a new principal at capacity")
        assertNotNull(directory.grantsFor("alice"), "an existing principal still reads at capacity")
    }
}
