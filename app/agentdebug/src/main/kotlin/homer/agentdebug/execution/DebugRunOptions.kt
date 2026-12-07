package homer.agentdebug.execution

/**
 * What one debug run carries beyond its config and agent: the resolved env overrides and inputs and
 * the `run` command's switches. Bundled so [DebugAgentRunner] takes one parameter object instead of
 * five loose values (root CLAUDE.md section 2).
 */
data class DebugRunOptions(
    val envOverrides: Map<String, String> = emptyMap(),
    val inputMap: Map<String, String> = emptyMap(),
    val dryRun: Boolean = false,
    val keepWorkspace: Boolean = false,
    val cmdIndex: Int? = null,
) {
    // Overridden env values and input values can be secret: names only. ADR-0047 rule 7, CWE-532.
    override fun toString() =
        "DebugRunOptions(envOverrideKeys=${envOverrides.keys}, inputKeys=${inputMap.keys}, " +
            "dryRun=$dryRun, keepWorkspace=$keepWorkspace, cmdIndex=$cmdIndex)"
}
