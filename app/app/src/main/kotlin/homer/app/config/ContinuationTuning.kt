package homer.app.config

import homer.app.models.DispatchConfig
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * The continuation stack's tuning values as one parameter object: the `server.dispatch` section, which
 * carries the pending, join and retention bounds, plus the clock its TTL decisions read. See ADR-0023, ADR-0026.
 */
@OptIn(ExperimentalTime::class)
data class ContinuationTuning(
    val dispatch: DispatchConfig = DispatchConfig(),
    val nowSec: () -> Long = { Clock.System.now().epochSeconds },
)
