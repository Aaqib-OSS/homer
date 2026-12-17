package homer.app.config

import homer.app.models.DispatchConfig
import homer.app.models.QuestionsConfig
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * The dispatch stack's tuning values as one parameter object: the `server.dispatch` and `server.questions`
 * sections, plus the clock every TTL and retention decision reads. It holds no secret. See ADR-0021, ADR-0109.
 */
@OptIn(ExperimentalTime::class)
data class DispatchTuning(
    val dispatch: DispatchConfig = DispatchConfig(),
    val questions: QuestionsConfig = QuestionsConfig(),
    val nowSec: () -> Long = { Clock.System.now().epochSeconds },
)
