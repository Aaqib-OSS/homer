package homer.app.models

/**
 * The create request a single and a grouped dispatch share: the origin run, the target agent, the
 * answer's param and the params and TTL the registration carries. Built once at the entry point.
 */
data class DispatchRegistration(
    val originProcessId: Int,
    val agent: String,
    val answerParam: String,
    val params: Map<String, String>,
    val ttlSec: Int?,
) {
    // Param values can be secret: keys only (ADR-0047 rule 7).
    override fun toString() =
        "DispatchRegistration(originProcessId=$originProcessId, agent=$agent, answerParam=$answerParam, " +
            "paramKeys=${params.keys}, ttlSec=$ttlSec)"
}
