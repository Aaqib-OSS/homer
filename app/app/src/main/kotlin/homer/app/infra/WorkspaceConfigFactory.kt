package homer.app.infra

import homer.app.EnvConstants.ARTIFACTS_DIR
import homer.app.EnvConstants.CALLBACK_TOKEN
import homer.app.EnvConstants.INVOCATION_CHAIN
import homer.app.EnvConstants.PARENT_PROCESS_ID
import homer.app.EnvConstants.PROCESS_ID
import homer.app.EnvConstants.ROOT_PROCESS_ID
import homer.app.EnvConstants.WORK_DIR
import homer.app.exceptions.UnresolvedLockKeyPlaceholderException
import homer.app.exceptions.WorkspaceException
import homer.app.models.Agent
import java.nio.file.Path
import kotlin.io.path.Path

class WorkspaceConfigFactory(
    private val workspaceRoot: String,
    private val globalEnv: Map<String, String>,
    private val textCompiler: DefaultTextCompiler,
    private val parentEnvAllowlist: List<String> = emptyList(),
    // Injected for testability; production wiring passes `System::getenv`.
    private val hostEnvSupplier: () -> Map<String, String> = { emptyMap() },
    private val maxOutputBytes: Long = Long.MAX_VALUE,
    // `globalEnv` keys sourced from the host env via `@SYSENV:`: that declares them credentials, so every run
    // redacts them.
    private val sysEnvBackedGlobalEnvNames: Set<String> = emptySet(),
    // Same contract, per runner alias: names behind a runner's `env` whose raw
    // value referenced `@SYSENV:`. Resolved by alias in createWorkspaceConfig.
    private val sysEnvBackedRunnerEnvNames: Map<String, Set<String>> = emptyMap(),
) {
    fun createWorkspaceConfig(
        lineage: RunLineage,
        agent: Agent,
        queryParams: Map<String, String>,
        secretEnvNames: Set<String> = emptySet(),
        runner: RunnerEnvLayer = RunnerEnvLayer(),
    ): WorkspaceConfig {
        // A blank alias would silently drop every @SYSENV:-backed runner env name from the redacted set.
        require(runner.alias.isNotBlank() || sysEnvBackedRunnerEnvNames.isEmpty()) {
            "runnerAlias must not be blank when sysEnvBackedRunnerEnvNames is non-empty"
        }
        val hostEnv = hostEnvSupplier()
        val env = composeEnv(hostEnv, runner, agent.env, queryParams, lineage)

        val serverRoot = Path(textCompiler.replaceArguments(workspaceRoot, globalEnv))
        val requestedRoot =
            serverRoot.resolve(textCompiler.replaceArguments(agent.workspace.path, env))
        val projectRoot = resolveProjectRoot(serverRoot, requestedRoot, agent.workspace.path)
        val artifacts: Path = projectRoot.resolve("artifacts")
        val workdir: Path = projectRoot.resolve("workdir")
        return WorkspaceConfig(
            serverRoot = serverRoot,
            projectRoot = projectRoot,
            artifacts = artifacts,
            workdir = workdir,
            env =
                env +
                    buildMap {
                        put(ARTIFACTS_DIR, artifacts.toString())
                        put(WORK_DIR, workdir.toString())
                    },
            clearAfterFinish = agent.workspace.cleanAfterFinish,
            lockKey = renderTemplatedKey(agent.lockStrategy.key, env, textCompiler),
            ancestorLockKeys = lineage.ancestorLockKeys,
            maxOutputBytes = maxOutputBytes,
            parentEnvLayerNames = if (runner.includeParentEnv) parentEnvLayerNames(hostEnv, env) else emptySet(),
            // Union of declared secrets, host-sourced globals and the callback token Homer appends to env after this
            // call; the redactor resolves names at redact time, so the name still hits.
            secretEnvNames =
                secretEnvNames +
                    sysEnvBackedGlobalEnvNames +
                    (sysEnvBackedRunnerEnvNames[runner.alias] ?: emptySet()) +
                    CALLBACK_TOKEN,
        )
    }

    /**
     * The run's env, lowest precedence first: the allowlisted host env (only when
     * [RunnerEnvLayer.includeParentEnv]), globalEnv, the runner's env, [agentEnv], [queryParams], then the
     * `HMR_*` ids Homer sets itself.
     */
    private fun composeEnv(
        hostEnv: Map<String, String>,
        runner: RunnerEnvLayer,
        agentEnv: Map<String, String>,
        queryParams: Map<String, String>,
        lineage: RunLineage,
    ): Map<String, String> =
        buildMap {
            // Lowest precedence: only the operator-allowlisted host env keys.
            if (runner.includeParentEnv) {
                parentEnvAllowlist.forEach { key ->
                    hostEnv[key]?.let { put(key, it) }
                }
            }
            putAll(globalEnv)
            putAll(runner.env)
            putAll(agentEnv)
            putAll(queryParams)
            put(PROCESS_ID, lineage.processId.toString())
            put(INVOCATION_CHAIN, lineage.invocationChain.joinToString(","))
            // Cleared at the root, not just skipped: an agent `env:` entry or an
            // allowlisted host variable under this name must not pose as a parent.
            if (lineage.parentProcessId != null) put(PARENT_PROCESS_ID, lineage.parentProcessId.toString()) else remove(PARENT_PROCESS_ID)
            // Same removal rule as the parent id: absent — not empty — at the root.
            if (lineage.rootProcessId != null) put(ROOT_PROCESS_ID, lineage.rootProcessId.toString()) else remove(ROOT_PROCESS_ID)
        }

    /**
     * The per-run directory [requestedRoot] names (from the agent's [workspacePath]
     * template), refused unless it is a real, symlink-free subdirectory of [serverRoot].
     */
    private fun resolveProjectRoot(
        serverRoot: Path,
        requestedRoot: Path,
        workspacePath: String,
    ): Path {
        val projectRoot: Path =
            try {
                PathSafety.assertContained(serverRoot, requestedRoot)
            } catch (e: SecurityException) {
                throw WorkspaceException(
                    "workspace path '$workspacePath' resolves outside the workspace root",
                    e,
                )
            }
        // Strict descent: a template normalizing to the server root would let a purge wipe every run (ADR-0053).
        // serverRoot is never canonicalized, so behind a symlinked root the canonical comparison alone misses.
        val normalizedServerRoot = serverRoot.toAbsolutePath().normalize()
        if (projectRoot == normalizedServerRoot || requestedRoot.toAbsolutePath().normalize() == normalizedServerRoot) {
            throw WorkspaceException(
                "workspace path '$workspacePath' must resolve to a subdirectory of the workspace root, not the root itself",
            )
        }
        // A per-run path through a symlink component would alias two runs onto one directory (ADR-0053); the lexical
        // requestedRoot is passed so the walk lstat's each real component below serverRoot.
        try {
            PathSafety.assertNoSymlinkComponentsBelow(serverRoot, requestedRoot)
        } catch (e: SecurityException) {
            throw WorkspaceException(
                "workspace path '$workspacePath' resolves through a symlink; " +
                    "per-run workspace paths must not traverse symlinks",
                e,
            )
        }
        return projectRoot
    }

    /**
     * Allowlist keys still holding the host value they were layered with. A cross-runner step strips exactly these
     * for a remote target; a key a higher layer re-set is the operator's own and survives (ADR-0065).
     */
    private fun parentEnvLayerNames(
        hostEnv: Map<String, String>,
        env: Map<String, String>,
    ): Set<String> = parentEnvAllowlist.filterTo(mutableSetOf()) { key -> hostEnv[key] != null && env[key] == hostEnv[key] }
}

/**
 * Renders a templated key over [env], refusing one whose `{{NAME}}` placeholders the env cannot resolve (ADR-0098).
 * Only the template's placeholder names are checked, never the rendered text: a param value holding `{{X}}` is data.
 */
internal fun renderTemplatedKey(
    template: String,
    env: Map<String, String>,
    compiler: DefaultTextCompiler,
): String {
    val unresolved = placeholderNames(template).filterNot { it in env }
    if (unresolved.isNotEmpty()) throw UnresolvedLockKeyPlaceholderException(unresolved)
    return compiler.replaceArguments(template, env)
}

/** A run's own id and its place in the flow, as its workspace env and lock pass-through see them (ADR-0058, ADR-0029). */
data class RunLineage(
    val processId: Int,
    val invocationChain: List<String> = emptyList(),
    // Lock keys held by ancestors in this run's invocation chain.
    val ancestorLockKeys: List<String> = emptyList(),
    // Null at the root: HMR_PARENT_PROCESS_ID and HMR_ROOT_PROCESS_ID are then removed, not set empty.
    val parentProcessId: Int? = null,
    val rootProcessId: Int? = null,
)

/** What a run's runner contributes to its workspace env (ADR-0065). */
data class RunnerEnvLayer(
    // Layered between globalEnv and the agent's env; a remote runner carries its host's values.
    val env: Map<String, String> = emptyMap(),
    // False for a remote runner: allowlisted host env keys describe Homer's host, not its own.
    val includeParentEnv: Boolean = true,
    // Selects the runner's `@SYSENV:`-backed names, which the factory holds by alias: they resolve before it is built.
    val alias: String = "",
)

data class WorkspaceConfig(
    val serverRoot: Path,
    val projectRoot: Path,
    val artifacts: Path,
    val workdir: Path,
    val env: Map<String, String>,
    val clearAfterFinish: Boolean,
    val lockKey: String,
    // Lock keys held by ancestors in this run's invocation chain; used for
    // acceptParentLock pass-through and forwarded to descendants by RunAgentExecutor.
    val ancestorLockKeys: List<String> = emptyList(),
    val maxOutputBytes: Long = Long.MAX_VALUE,
    // Env var names whose values should be redacted from telemetry (see
    // LlmHarnessExecutor's SecretRedactor use); populated from `Param.secret` inputs.
    val secretEnvNames: Set<String> = emptySet(),
    // Allowlisted host-env keys still carrying the host value they were layered with; RunnerCmdExecutor strips
    // exactly these for a remote runnerCmd target (ADR-0065).
    val parentEnvLayerNames: Set<String> = emptySet(),
)
