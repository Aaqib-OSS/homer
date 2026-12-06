package homer.app.config

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The tuning parameter objects carry config sections and a clock lambda; a data class renders its fields, so
 * neither the lambda nor a section may carry a value into that text. ADR-0047 rule 7.
 */
class TuningSecrecyTest {
    private val secret = "tok-tuning-secret-value"

    @Test
    fun `a dispatch tuning prints no secret captured by its clock lambda`() {
        assertSecretFree(DispatchTuning(nowSec = { secret.length.toLong() }))
    }

    @Test
    fun `a continuation tuning prints no secret captured by its clock lambda`() {
        assertSecretFree(ContinuationTuning(nowSec = { secret.length.toLong() }))
    }

    @Test
    fun `a tuning's toString never runs the clock lambda`() {
        assertSecretFree(DispatchTuning(nowSec = { error("toString must not read the clock") }))
        assertSecretFree(ContinuationTuning(nowSec = { error("toString must not read the clock") }))
    }

    private fun assertSecretFree(tuning: Any) {
        val text = tuning.toString()

        assertTrue("DispatchConfig" in text, text)
        assertFalse(secret in text, text)
    }
}
