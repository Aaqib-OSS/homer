package homer.app.executors

import homer.app.exceptions.RunInputsTooLargeException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Unit tests for the per-run input bound [ProcessExecutor] enforces: the size is measured through
 * [RunInputBytes] and one byte over the cap is refused before any row exists (ADR-0047 rule 4, CWE-770).
 */
class RunInputCapTest {
    /** A [RunInputBytes] answering [size] for every map, recording the map it was handed. */
    private class FixedInputBytes(
        private val size: Long,
    ) : RunInputBytes {
        var measured: Map<String, String>? = null

        override fun storedInputBytes(params: Map<String, String>): Long {
            measured = params
            return size
        }
    }

    @Test
    fun `enforce admits inputs exactly at the cap`() {
        val cap = RunInputCap(runInputBytes = FixedInputBytes(size = 64), maxInputBytes = 64)

        cap.enforce(mapOf("TOKEN" to "value"))
    }

    @Test
    fun `enforce refuses one byte over the cap naming both sizes and no value`() {
        val secret = "s3cr3t-value"
        val cap = RunInputCap(runInputBytes = FixedInputBytes(size = 65), maxInputBytes = 64)

        val refused = assertFailsWith<RunInputsTooLargeException> { cap.enforce(mapOf("TOKEN" to secret)) }

        assertEquals(64, refused.maxBytes)
        assertEquals(65, refused.actualBytes)
        assertFalse(secret in refused.message!!, refused.message)
        assertFalse("TOKEN" in refused.message!!, refused.message)
    }

    @Test
    fun `enforce measures the run's own query params`() {
        val bytes = FixedInputBytes(size = 1)
        val params = mapOf("TOKEN" to "value", "N" to "2")

        RunInputCap(runInputBytes = bytes, maxInputBytes = 64).enforce(params)

        assertEquals(params, bytes.measured)
    }
}
