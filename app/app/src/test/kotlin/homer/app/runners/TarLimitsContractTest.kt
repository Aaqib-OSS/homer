package homer.app.runners

import homer.app.models.RunnerConfig
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/** The shared pack budget must stay under the ceiling the external domain enforces on the same transfer. */
class TarLimitsContractTest {
    @Test
    fun `the pack budget stays at or under the transfer ceiling an external domain applies (ADR-0066)`() {
        assertTrue(TarStreams.MAX_PACKED_BYTES <= RunnerConfig.External(token = "t").maxTransferBytes)
    }
}
