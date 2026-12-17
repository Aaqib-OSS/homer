package homer.app.infra

/**
 * The operator-level tuning values [WorkspaceConfigFactory] composes every run's [WorkspaceConfig]
 * from, bundled so the factory takes one parameter object (root CLAUDE.md section 2).
 */
data class WorkspaceEnvConfig(
    val workspaceRoot: String,
    val globalEnv: Map<String, String>,
    val parentEnvAllowlist: List<String> = emptyList(),
    val maxOutputBytes: Long = Long.MAX_VALUE,
    // `globalEnv` keys sourced from the host env via `@SYSENV:`: that declares them credentials, so every run
    // redacts them.
    val sysEnvBackedGlobalEnvNames: Set<String> = emptySet(),
    // Same contract, per runner alias: names behind a runner's `env` whose raw
    // value referenced `@SYSENV:`. Resolved by alias in createWorkspaceConfig.
    val sysEnvBackedRunnerEnvNames: Map<String, Set<String>> = emptyMap(),
) {
    // `globalEnv` values can be credentials: names only. ADR-0047 rule 7, CWE-532.
    override fun toString() =
        "WorkspaceEnvConfig(workspaceRoot=$workspaceRoot, globalEnvKeys=${globalEnv.keys}, " +
            "parentEnvAllowlist=$parentEnvAllowlist, maxOutputBytes=$maxOutputBytes, " +
            "sysEnvBackedGlobalEnvNames=$sysEnvBackedGlobalEnvNames, " +
            "sysEnvBackedRunnerEnvNames=${sysEnvBackedRunnerEnvNames.keys})"
}
