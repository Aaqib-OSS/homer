package homer.app.auth.oidc

import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.alphanumeric
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.printableAscii
import io.kotest.property.arbitrary.set
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OidcCookieCodecPropertyTest {
    private val codec = OidcCookieCodec(SECRET, PREVIOUS)

    @Test
    fun `open never throws on arbitrary strings`() =
        runTest {
            checkAll(Arb.string(0..80, Codepoint.printableAscii())) { token ->
                assertNull(codec.open(token, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
            }
            checkAll(Arb.byteArray(Arb.int(0..60), Arb.byte())) { bytes ->
                val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                assertNull(codec.open(token, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
            }
        }

    @Test
    fun `open of a sealed payload returns it for arbitrary payloads`() =
        runTest {
            checkAll(statePayloads) { payload ->
                val token = codec.seal(payload, OidcStatePayload.serializer(), OidcCookiePurpose.STATE)
                assertEquals(payload, codec.open(token, OidcStatePayload.serializer(), OidcCookiePurpose.STATE))
            }
            checkAll(sessionPayloads) { payload ->
                val token = codec.seal(payload, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION)
                assertEquals(payload, codec.open(token, OidcSessionPayload.serializer(), OidcCookiePurpose.SESSION))
            }
        }

    private companion object {
        // obviously-fake low-entropy value, so the secret scan never flags it (ADR-0090)
        const val SECRET = "secret-current-v1-aaaaaaaaaaaaaaaaa"
        const val PREVIOUS = "fedcba9876543210fedcba9876543210"

        // every round-trip string carries a multi-byte UTF-8 character, so seal/open pin the charset
        val text = Arb.string(0..24, Codepoint.printableAscii()).map { it + "ě" }
        val claimValues =
            Arb.map(
                Arb.string(1..8, Codepoint.alphanumeric()),
                Arb.set(Arb.string(0..8, Codepoint.alphanumeric()), 0..2),
                0,
                3,
            )
        val statePayloads =
            Arb.bind(text, text, text, text, Arb.long(), Arb.int(1..3)) { state, nonce, verifier, returnTo, exp, ver ->
                OidcStatePayload(state, nonce, verifier, returnTo, exp, ver)
            }
        val sessionPayloads =
            Arb.bind(
                text,
                text,
                claimValues,
                text,
                Arb.long(),
                Arb.long().orNull(0.3),
                Arb.long(),
                Arb.int(1..3),
            ) { principal, sub, claims, refreshToken, renewAt, graceUntil, sessionExp, ver ->
                OidcSessionPayload(principal, sub, claims, refreshToken, renewAt, graceUntil, sessionExp, ver)
            }
    }
}
