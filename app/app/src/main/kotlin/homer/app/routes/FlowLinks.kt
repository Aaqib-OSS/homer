package homer.app.routes

/**
 * A run's links into its flow (ADR-0058): the run that caused it, and the flow's first run. Each is null when the
 * run has none, or when the caller may not see it.
 */
internal data class FlowLinks(
    val parentProcessId: Int? = null,
    val rootProcessId: Int? = null,
)
