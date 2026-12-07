package homer.app.services

import homer.app.services.persistence.RecordedHooks
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The effects a [ProcessManager] transition owes the rest of the process: every one of them optional. */
class ProcessTransitionEffectsTest {
    @Test
    fun `a manager wired with no effects records no hook and calls back nowhere`() =
        runTest {
            val effects = ProcessTransitionEffects.NONE

            assertNull(effects.hookRecording())
            effects.onHooksRecorded(RecordedHooks())
            effects.onProcessEvicted(7)
        }

    @Test
    fun `an override leaves the effects it does not implement at their defaults`() =
        runTest {
            val evicted = mutableListOf<Int>()
            val effects =
                object : ProcessTransitionEffects {
                    override suspend fun onProcessEvicted(processId: Int) {
                        evicted += processId
                    }
                }

            assertNull(effects.hookRecording())
            effects.onHooksRecorded(RecordedHooks())
            effects.onProcessEvicted(7)

            assertEquals(listOf(7), evicted)
        }
}
