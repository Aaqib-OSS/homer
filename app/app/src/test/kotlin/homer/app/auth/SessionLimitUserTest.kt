package homer.app.auth

import homer.app.models.AuthConfig
import homer.app.models.PasswordUserConfig
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `SessionLimitVerifier` picks the global limiter's key for a signed-in operator before the auth pipeline runs, so a
 * cookie that does not verify must name no user at all: every refusal here is the null the shared bucket is keyed on
 * (ADR-0014). See ADR-0047 rule 8.
 */
class SessionLimitUserTest {
    private val scheme =
        AuthConfig.Password(
            users = mapOf("alice" to PasswordUserConfig(passwordHash = "irrelevant")),
            sessionSecret = CURRENT_SECRET,
            sessionSecretPrevious = PREVIOUS_SECRET,
            cookieSecure = false,
        )

    private val verifier = SessionLimitVerifier(scheme)

    /** A cookie as the `Sessions` plugin mints one: the transformer's MAC over the serialized payload. */
    private fun cookie(
        username: String,
        exp: Long,
        secret: String = CURRENT_SECRET,
    ): String =
        multiKeyMacTransformer(scheme.copy(sessionSecret = secret, sessionSecretPrevious = null))
            .transformWrite(Json.encodeToString(HomerSession.serializer(), HomerSession(username = username, exp = exp)))

    private fun valid(offsetSec: Long = 600) = cookie("alice", Instant.now().epochSecond + offsetSec)

    @Test
    fun `the verified cookie is the scheme's`() {
        assertEquals(scheme.cookieName, verifier.cookieName)
    }

    @Test
    fun `a cookie signed with the current secret verifies to its configured user`() {
        assertEquals("alice", verifier.sessionLimitUser(valid()))
    }

    @Test
    fun `a cookie signed with the previous secret still verifies during rotation`() {
        assertEquals("alice", verifier.sessionLimitUser(cookie("alice", Instant.now().epochSecond + 600, PREVIOUS_SECRET)))
    }

    @Test
    fun `a cookie whose payload was altered after signing verifies to no user`() {
        assertNull(verifier.sessionLimitUser(valid().replace("alice", "bob")))
    }

    @Test
    fun `a cookie signed with a foreign secret verifies to no user`() {
        assertNull(verifier.sessionLimitUser(cookie("alice", Instant.now().epochSecond + 600, "attacker-secret-aaaaaaaaaaaaaaaa")))
    }

    @Test
    fun `an expired cookie verifies to no user`() {
        val now = Instant.now().epochSecond
        assertNull(verifier.sessionLimitUser(cookie("alice", now)))
        assertNull(verifier.sessionLimitUser(cookie("alice", now - 1)))
    }

    @Test
    fun `a cookie naming a user that is no longer configured verifies to no user`() {
        assertNull(verifier.sessionLimitUser(cookie("carol", Instant.now().epochSecond + 600)))
    }

    @Test
    fun `a missing, blank or unsigned cookie verifies to no user`() {
        assertNull(verifier.sessionLimitUser(null))
        assertNull(verifier.sessionLimitUser(""))
        assertNull(verifier.sessionLimitUser("bogus-value-with-no-valid-mac"))
    }

    @Test
    fun `a signed payload that is not a session verifies to no user`() {
        assertNull(verifier.sessionLimitUser(multiKeyMacTransformer(scheme).transformWrite("not-a-session")))
    }

    private companion object {
        const val CURRENT_SECRET = "secret-key-v1-aaaaaaaaaaaaaaaaaa"
        const val PREVIOUS_SECRET = "old-secret-v0-bbbbbbbbbbbbbbbbbb"
    }
}
