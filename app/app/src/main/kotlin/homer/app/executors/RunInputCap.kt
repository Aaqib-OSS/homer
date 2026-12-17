package homer.app.executors

import homer.app.exceptions.RunInputsTooLargeException

/**
 * The per-run input bound [ProcessExecutor] enforces: the resolved inputs' stored size against
 * `server.maxInputBytes`. Split out so the executor keeps only collaborators. ADR-0047 rule 4.
 */
class RunInputCap(
    private val runInputBytes: RunInputBytes,
    private val maxInputBytes: Long,
) {
    /**
     * Refuses inputs whose stored form is over the cap. Bounded here, the funnel every start path passes
     * through, so a refused start writes no row at all: neither `processes` nor its `process_inputs`.
     * CWE-770, ADR-0047 rule 4.
     */
    fun enforce(queryParams: Map<String, String>) {
        val inputBytes = runInputBytes.storedInputBytes(queryParams)
        if (inputBytes > maxInputBytes) {
            throw RunInputsTooLargeException(maxInputBytes, inputBytes)
        }
    }
}
