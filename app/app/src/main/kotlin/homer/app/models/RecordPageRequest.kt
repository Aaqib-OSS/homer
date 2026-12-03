package homer.app.models

/**
 * One page of a question, dispatch or continuation list read, as one caller may see it: [limit] rows from [offset].
 * Null [visibleAgents] is an admin (no visibility filter); else a row matches when [visibleOwner] owns it or its
 * agent is in [visibleAgents], so an empty set is the owner alone (ADR-0038, ADR-0039).
 */
data class RecordPageRequest(
    val visibleOwner: String?,
    val visibleAgents: Set<String>?,
    val offset: Int,
    val limit: Int,
)
