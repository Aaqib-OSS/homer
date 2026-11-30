package homer.app.infra

import homer.app.models.FAILURE_REASON_TRUNCATION_MARKER
import homer.app.models.MAX_FAILURE_REASON_LENGTH
import io.kotest.property.Arb
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.printableAscii
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FailureMessagesTest {
    private val secret = "HMR-CANARY-SECRET-abcdefghijklmnop"

    private val redactor = SecretRedactor.from(mapOf("TOKEN" to secret), setOf("TOKEN"))

    /** Credential shapes a step can echo: an opaque token, one JSON-escaped, and one behind a scheme. */
    private val needles = listOf("s3cr3t-token-value", """pa"ss\word""", "Bearer abcdefghijklmnop")

    @Test
    fun `a message below the limit is redacted and otherwise kept whole`() {
        assertEquals("step failed: *** (exit 1)", redactor.screenFailure("step failed: $secret (exit 1)"))
    }

    @Test
    fun `a null message gives the generic text`() {
        assertEquals(UNKNOWN_FAILURE_MESSAGE, SecretRedactor.NONE.screenFailure(null))
    }

    @Test
    fun `nothing flagged secret leaves the message alone`() {
        assertEquals("boom", SecretRedactor.NONE.screenFailure("boom"))
    }

    @Test
    fun `an escaped form of the secret is masked too`() {
        val quoted = SecretRedactor.from(mapOf("TOKEN" to "pa\"ss"), setOf("TOKEN"))
        assertEquals("""{"error":"***"}""", quoted.screenFailure("""{"error":"pa\"ss"}"""))
    }

    @Test
    fun `a secret straddling the limit leaves no partial match behind`() {
        // 490 filler characters put the secret's first character just before the cut, so truncating
        // before redacting would persist the secret's head where no needle can match it.
        val message = "x".repeat(490) + secret + "y".repeat(50)

        val screened = redactor.screenFailure(message)

        assertEquals(MAX_FAILURE_REASON_LENGTH, screened.length)
        assertTrue(screened.endsWith(FAILURE_REASON_TRUNCATION_MARKER), "the cut must be visible: $screened")
        assertTrue(SecretRedactor.REDACTED in screened, "the secret must be masked: $screened")
        assertFalse(secret.take(8) in screened, "no prefix of the secret may survive the cut")
    }

    @Test
    fun `a redactor that throws gives the withheld text, never the raw one`() {
        val failing = mockk<SecretRedactor>()
        every { failing.redact(any()) } throws IllegalStateException("the needles are gone")

        assertEquals(WITHHELD_FAILURE_MESSAGE, failing.screenFailure("step failed: $secret"))
    }

    @Test
    fun `no needle survives the screen, wherever the cut falls in the text`() =
        runTest {
            checkAll(Arb.string(0..900, Codepoint.printableAscii())) { filler ->
                for (needle in needles) {
                    val redactor = SecretRedactor.from(mapOf("TOKEN" to needle), setOf("TOKEN"))
                    // The filler decides where the 500-char cut lands, including inside the needle.
                    val screened = redactor.screenFailure(filler + needle + filler.reversed())

                    assertTrue(needle !in screened, "the screen let '$needle' through: ${screened.take(80)}")
                    assertTrue(screened.length <= MAX_FAILURE_REASON_LENGTH, "the screen must bound the text: ${screened.length}")
                }
            }
        }
}
