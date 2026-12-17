package homer.app.auth.oidc

import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcCookieCodecTest {
    private val codec = OidcCookieCodec(SECRET_A, null)

    private val state =
        OidcStatePayload(
            state = "state-value",
            nonce = "nonce-value",
            codeVerifier = "verifier-value",
            returnTo = "https://homer.example/runs",
            exp = 1_800_000_000,
        )
    private val session =
        OidcSessionPayload(
            principal = "alice",
            sub = "subject-1",
            claimValues = mapOf("groups" to setOf("ops", "dev"), "email" to setOf("alice@example.com")),
            refreshToken = "refresh-secret",
            renewAt = 1_800_000_000,
            sessionExp = 1_800_100_000,
        )

    @Test
    fun `round trip state and session payloads`() {
        assertEquals(
            state,
            codec.open(
                codec.seal(state, OidcStatePayload.serializer(), OidcCookiePurpose.STATE),
                OidcStatePayload.serializer(),
                OidcCookiePurpose.STATE,
            ),
        )
        assertEquals(
            session,
            codec.open(
                codec.seal(session, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION),
                OidcSessionPayload.serializer(),
                OidcCookiePurpose.SESSION,
            ),
        )
    }

    @Test
    fun `token sealed with the previous secret opens after rotation, and fails once previous is dropped`() {
        val token = codec.seal(session, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        val rotated = OidcCookieCodec(SECRET_B, SECRET_A)
        assertEquals(session, rotated.open(token, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
        assertNull(OidcCookieCodec(SECRET_B, null).open(token, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
    }

    @Test
    fun `token sealed with an unknown secret does not open`() {
        val token = codec.seal(state, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
        assertNull(OidcCookieCodec(SECRET_B, null).open(token, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
    }

    @Test
    fun `state token does not open as a session token`() {
        val token = codec.seal(state, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
        assertNull(codec.open(token, OidcStatePayload.serializer(), OidcCookiePurpose.SESSION))
        val sessionToken = codec.seal(session, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        assertNull(codec.open(sessionToken, OidcSessionPayload.serializer(), OidcCookiePurpose.STATE))
    }

    @Test
    fun `decryption that succeeds but decodes with the wrong payload serializer returns null`() {
        val stateToken = codec.seal(state, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
        assertNull(codec.open(stateToken, OidcSessionPayload.serializer(), OidcCookiePurpose.STATE))
        val sessionToken = codec.seal(session, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        assertNull(codec.open(sessionToken, OidcStatePayload.serializer(), OidcCookiePurpose.SESSION))
    }

    @Test
    fun `flipping any byte makes open return null`() {
        val token = codec.seal(session, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        val raw = Base64.getUrlDecoder().decode(token)
        val encoder = Base64.getUrlEncoder().withoutPadding()
        for (i in raw.indices) {
            val flipped = raw.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertNull(
                codec.open(encoder.encodeToString(flipped), OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION),
                "byte $i",
            )
        }
    }

    @Test
    fun `two seals of the same value differ`() {
        val first = codec.seal(state, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
        val second = codec.seal(state, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
        assertFalse(first == second)
        assertEquals(state, codec.open(first, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
        assertEquals(state, codec.open(second, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
    }

    @Test
    fun `expired payload still opens`() {
        val expired = state.copy(exp = 1)
        assertEquals(
            expired,
            codec.open(
                codec.seal(expired, OidcStatePayload.serializer(), OidcCookiePurpose.STATE),
                OidcStatePayload.serializer(),
                OidcCookiePurpose.STATE,
            ),
        )
    }

    @Test
    fun `token over MAX_COOKIE_BYTES returns null without decrypting`() {
        val huge = "A".repeat(1024 * 1024)
        assertNull(codec.open(huge, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
        assertNull(codec.open("A".repeat(MAX_COOKIE_BYTES + 1), OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
    }

    @Test
    fun `token of exactly MAX_COOKIE_BYTES characters seals and opens`() {
        // a 4096-character base64url token carries 3072 bytes: 1 version + 12 nonce + payload + 16 tag,
        // and every extra refreshToken character is one payload byte, so the token length is exact
        val probe = codec.seal(session, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        val payloadBytes = Base64.getUrlDecoder().decode(probe).size - (1 + 12 + 16)
        val filler =
            session.copy(refreshToken = session.refreshToken + "x".repeat(3 * MAX_COOKIE_BYTES / 4 - (1 + 12 + 16) - payloadBytes))
        val token = codec.seal(filler, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
        assertEquals(MAX_COOKIE_BYTES, token.length)
        assertEquals(filler, codec.open(token, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
    }

    @Test
    fun `seal refuses payload exceeding MAX_COOKIE_BYTES`() {
        val huge = session.copy(refreshToken = "x".repeat(MAX_COOKIE_BYTES))
        val error =
            assertFailsWith<IllegalStateException> {
                codec.seal(huge, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
            }
        assertFalse(error.message.orEmpty().contains("xxxx"))
    }

    @Test
    fun `short input and wrong version byte return null`() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        assertNull(codec.open("", OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
        assertNull(codec.open("!!! not base64 !!!", OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
        assertNull(codec.open(encoder.encodeToString(ByteArray(28)), OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
        assertNull(
            codec.open(encoder.encodeToString(byteArrayOf(0x02) + ByteArray(28)), OidcStatePayload.serializer(), OidcCookiePurpose.STATE),
        )
    }

    @Test
    fun `blank or short current secret rejected, blank previous ignored`() {
        assertFailsWith<IllegalArgumentException> { OidcCookieCodec("", null) }
        assertFailsWith<IllegalArgumentException> { OidcCookieCodec("short", null) }
        assertFailsWith<IllegalArgumentException> { OidcCookieCodec(SECRET_A, "short") }
        val token =
            OidcCookieCodec(SECRET_A, "   ").seal(state, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
        assertEquals(
            state,
            OidcCookieCodec(SECRET_A, "   ").open(token, OidcStatePayload.serializer(), OidcCookiePurpose.STATE),
        )
    }

    @Test
    fun `payload and codec toString redact secrets`() {
        val stateText = state.toString()
        assertFalse(stateText.contains("state-value"))
        assertFalse(stateText.contains("nonce-value"))
        assertFalse(stateText.contains("verifier-value"))
        assertTrue(stateText.contains("***"))

        val sessionText = session.toString()
        assertFalse(sessionText.contains("refresh-secret"))
        assertTrue(sessionText.contains("principal=alice"))

        val codecText = OidcCookieCodec(SECRET_A, SECRET_B).toString()
        assertFalse(codecText.contains(SECRET_A))
        assertFalse(codecText.contains(SECRET_B))
    }

    private companion object {
        // obviously-fake low-entropy values, so the secret scan never flags them (ADR-0090)
        const val SECRET_A = "secret-current-v1-aaaaaaaaaaaaaaaaa"
        const val SECRET_B = "secret-previous-v0-bbbbbbbbbbbbbbbb"
    }
}
