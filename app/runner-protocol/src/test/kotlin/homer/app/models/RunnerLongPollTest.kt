package homer.app.models

import homer.app.runners.external.RunnerProtocol
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * One long-poll window: the protocol answers 204 after [RUNNER_LONG_POLL_SEC], and `RunnerConfig`'s
 * `heartbeatTimeoutSec` floor is derived from the same constant, so the two cannot drift apart.
 */
class RunnerLongPollTest {
    @Test
    fun `the protocol holds its long-poll for the window the heartbeat floor is derived from`() {
        assertEquals(RUNNER_LONG_POLL_SEC, RunnerProtocol.POLL_SEC)
    }
}
