package homer.app.infra

import homer.app.EnvConstants
import homer.app.exceptions.UnresolvedLockKeyPlaceholderException
import homer.app.exceptions.WorkspaceException
import homer.app.models.Agent
import homer.app.models.LockStrategy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import homer.app.models.Workspace as WorkspaceAgentConfig

class WorkspaceConfigFactoryTest {
    private val textCompiler = DefaultTextCompiler()
    private val globalEnv = mapOf("HMR_SERVER_ID" to "server-1", "GLOBAL_VAR" to "global-val")
    private val factory =
        WorkspaceConfigFactory(
            config =
                WorkspaceEnvConfig(
                    workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                    globalEnv = globalEnv,
                ),
            textCompiler = textCompiler,
        )

    private fun workspaceAgent(
        env: Map<String, String> = emptyMap(),
        lockKey: String = "lock",
        workspace: WorkspaceAgentConfig = WorkspaceAgentConfig(),
    ) = Agent(name = "workspace-test", commands = emptyList(), env = env, lockStrategy = LockStrategy(key = lockKey), workspace = workspace)

    @Test
    fun `queryParams override agentEnv which overrides globalEnv`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 42),
                agent = workspaceAgent(env = mapOf("KEY" to "agent-val")),
                queryParams = mapOf("KEY" to "query-val"),
            )
        assertEquals("query-val", config.env["KEY"])
    }

    @Test
    fun `HMR_PROCESS_ID injected from processId`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 99),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertEquals("99", config.env[EnvConstants.PROCESS_ID])
    }

    @Test
    fun `HMR_PARENT_PROCESS_ID injected only when the run has a parent`() {
        val root =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertFalse(EnvConstants.PARENT_PROCESS_ID in root.env)

        val child =
            factory.createWorkspaceConfig(
                lineage =
                    RunLineage(
                        processId = 2,
                        parentProcessId = 1,
                    ),
                agent = workspaceAgent(),
                // A caller-supplied value never wins: HMR_* is injected above query params.
                queryParams = mapOf(EnvConstants.PARENT_PROCESS_ID to "999"),
            )
        assertEquals("1", child.env[EnvConstants.PARENT_PROCESS_ID])
    }

    @Test
    fun `HMR_PARENT_PROCESS_ID inherited from agent env or host env is cleared at the root`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = globalEnv,
                        parentEnvAllowlist = listOf(EnvConstants.PARENT_PROCESS_ID),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { mapOf(EnvConstants.PARENT_PROCESS_ID to "555") },
            )
        val fromHost =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertFalse(EnvConstants.PARENT_PROCESS_ID in fromHost.env, "host env must not pose as a parent at the root")

        val fromAgentEnv =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 2),
                agent = workspaceAgent(env = mapOf(EnvConstants.PARENT_PROCESS_ID to "777")),
                queryParams = emptyMap(),
            )
        assertFalse(EnvConstants.PARENT_PROCESS_ID in fromAgentEnv.env, "agent env must not pose as a parent at the root")
    }

    @Test
    fun `HMR_ROOT_PROCESS_ID injected only when the run is a descendant, and never spoofable at the root`() {
        val root =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(env = mapOf(EnvConstants.ROOT_PROCESS_ID to "777")),
                // A caller-supplied value never wins: HMR_* is injected above query params.
                queryParams = mapOf(EnvConstants.ROOT_PROCESS_ID to "888"),
            )
        assertFalse(EnvConstants.ROOT_PROCESS_ID in root.env, "absent — not empty — at the root")

        val descendant =
            factory.createWorkspaceConfig(
                lineage =
                    RunLineage(
                        processId = 2,
                        parentProcessId = 1,
                        rootProcessId = 1,
                    ),
                agent = workspaceAgent(env = mapOf(EnvConstants.ROOT_PROCESS_ID to "777")),
                queryParams = mapOf(EnvConstants.ROOT_PROCESS_ID to "888"),
            )
        assertEquals("1", descendant.env[EnvConstants.ROOT_PROCESS_ID])

        // A run whose row predates the column still gets nothing rather than a guess.
        val unknownRoot =
            factory.createWorkspaceConfig(
                lineage =
                    RunLineage(
                        processId = 3,
                        parentProcessId = 2,
                    ),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertFalse(EnvConstants.ROOT_PROCESS_ID in unknownRoot.env)
    }

    @Test
    fun `HMR_ROOT_PROCESS_ID inherited from the host env is cleared at the root`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = globalEnv,
                        parentEnvAllowlist = listOf(EnvConstants.ROOT_PROCESS_ID),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { mapOf(EnvConstants.ROOT_PROCESS_ID to "555") },
            )
        val fromHost =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertFalse(EnvConstants.ROOT_PROCESS_ID in fromHost.env, "host env must not pose as a flow root")
    }

    @Test
    fun `serverRoot expands globalEnv variables`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(workspace = WorkspaceAgentConfig(path = "ws")),
                queryParams = emptyMap(),
            )
        assertTrue(config.serverRoot.toString().endsWith("server-1"), "serverRoot=${config.serverRoot}")
    }

    @Test
    fun `artifacts and workdir derived from projectRoot`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(workspace = WorkspaceAgentConfig(path = "ws")),
                queryParams = emptyMap(),
            )
        assertEquals(config.projectRoot.resolve("artifacts"), config.artifacts)
        assertEquals(config.projectRoot.resolve("workdir"), config.workdir)
    }

    @Test
    fun `path template escaping the server root is rejected`() {
        // ".." in workspace.path is rejected at agent load, so the escape is injected via a query param to reach the
        // resolve-time containment check (assertContained), with a template distinct from the param-only one below.
        assertFailsWith<WorkspaceException> {
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(workspace = WorkspaceAgentConfig(path = "{{dir}}/work")),
                queryParams = mapOf("dir" to "../../../../var/tmp/escape"),
            )
        }
    }

    @Test
    fun `escape injected via query param is rejected`() {
        assertFailsWith<WorkspaceException> {
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(workspace = WorkspaceAgentConfig(path = "{{dir}}")),
                queryParams = mapOf("dir" to "../../etc"),
            )
        }
    }

    @Test
    fun `a workspace path that collapses to the server root is rejected`() {
        // "{{dir}}" has no literal ".." so it passes the load-time check, but its value expands back to serverRoot.
        val ex =
            assertFailsWith<WorkspaceException> {
                factory.createWorkspaceConfig(
                    lineage = RunLineage(processId = 1),
                    agent =
                        workspaceAgent(
                            lockKey = "k",
                            workspace = WorkspaceAgentConfig(path = "{{dir}}"),
                        ),
                    queryParams = mapOf("dir" to "sub/.."),
                )
            }
        assertTrue(ex.message!!.contains("workspace"))
    }

    @Test
    fun `a root-collapsing path is rejected even once the workspace root already exists on disk`(
        @TempDir root: Path,
    ) {
        // An empty path resolves to serverRoot's unnormalized form, which exists on disk, so assertContained
        // returns the canonical root; the raw serverRoot misses it behind a symlink (/var -> /private/var).
        val rootFactory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = root.toString(),
                        globalEnv = emptyMap(),
                    ),
                textCompiler = textCompiler,
            )
        val ex =
            assertFailsWith<WorkspaceException> {
                rootFactory.createWorkspaceConfig(
                    lineage = RunLineage(processId = 1),
                    agent =
                        workspaceAgent(
                            lockKey = "k",
                            workspace = WorkspaceAgentConfig(path = ""),
                        ),
                    queryParams = emptyMap(),
                )
            }
        assertTrue(ex.message!!.contains("workspace"))
    }

    @Test
    fun `an empty workspace path is rejected as collapsing to the root`() {
        assertFailsWith<WorkspaceException> {
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent =
                    workspaceAgent(
                        lockKey = "k",
                        workspace = WorkspaceAgentConfig(path = ""),
                    ),
                queryParams = emptyMap(),
            )
        }
    }

    @Test
    fun `legitimate nested path stays under the server root`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(workspace = WorkspaceAgentConfig(path = "sub/dir")),
                queryParams = emptyMap(),
            )
        assertTrue(
            config.projectRoot.startsWith(config.serverRoot),
            "projectRoot=${config.projectRoot} serverRoot=${config.serverRoot}",
        )
    }

    @Test
    fun `lock key template expanded with merged env`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 7),
                agent = workspaceAgent(lockKey = "lock-{{HMR_PROCESS_ID}}"),
                queryParams = emptyMap(),
            )
        assertEquals("lock-7", config.lockKey)
    }

    // ---- Lock keys: an unresolved placeholder is denied, not rendered literal ----

    @Test
    fun `a lock key placeholder the run cannot resolve is denied, naming the placeholder`() {
        // Without the denial every run of this agent computes the literal "ticket-{{TICKET_ID}}"
        // and unrelated subjects collide on one lock (ADR-0047).
        val ex =
            assertFailsWith<UnresolvedLockKeyPlaceholderException> {
                factory.createWorkspaceConfig(
                    lineage = RunLineage(processId = 7),
                    agent = workspaceAgent(lockKey = "ticket-{{TICKET_ID}}"),
                    queryParams = emptyMap(),
                )
            }

        assertEquals(listOf("TICKET_ID"), ex.placeholders)
        assertTrue(ex.message!!.contains("{{TICKET_ID}}"), "message=${ex.message}")
    }

    @Test
    fun `a lock key whose placeholders all resolve renders as before`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 7),
                agent =
                    workspaceAgent(
                        env = mapOf("ENVIRONMENT" to "prod"),
                        lockKey = "deploy-{{ENVIRONMENT}}-{{HMR_PROCESS_ID}}",
                    ),
                queryParams = emptyMap(),
            )
        assertEquals("deploy-prod-7", config.lockKey)
    }

    @Test
    fun `an input value holding placeholder syntax is data, not a placeholder`() {
        // The check reads the template's names, never the rendered text: the caller's value is
        // neither expanded nor treated as an unresolved name (it is the resolved one).
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 7),
                agent = workspaceAgent(lockKey = "ticket-{{SUBJECT}}"),
                queryParams = mapOf("SUBJECT" to "{{TICKET_ID}}"),
            )
        assertEquals("ticket-{{TICKET_ID}}", config.lockKey)
    }

    @Test
    fun `an unresolved placeholder never puts a resolved value in the denial`() {
        // The key mixes a secret input with a name that has no value: the denial must name the
        // placeholder only, never the partially rendered key (ADR-0098, ADR-0047 rule 7).
        val ex =
            assertFailsWith<UnresolvedLockKeyPlaceholderException> {
                factory.createWorkspaceConfig(
                    lineage = RunLineage(processId = 7),
                    agent = workspaceAgent(lockKey = "{{SECRET_TOKEN}}-{{TICKET_ID}}"),
                    queryParams = mapOf("SECRET_TOKEN" to "s3cr3t-value"),
                )
            }

        assertTrue(!ex.message!!.contains("s3cr3t-value"), "message=${ex.message}")
        assertEquals(listOf("TICKET_ID"), ex.placeholders)
    }

    @Test
    fun `every unresolved placeholder is named once, in a stable order`() {
        val ex =
            assertFailsWith<UnresolvedLockKeyPlaceholderException> {
                renderTemplatedKey("{{B}}-{{A}}-{{B}}-{{C}}", emptyMap(), textCompiler)
            }
        assertEquals(listOf("A", "B", "C"), ex.placeholders)
    }

    @Test
    fun `a denial names at most five placeholders`() {
        // A pathological template must not grow the stored sentence: the denial is bounded, the
        // run is denied either way.
        val ex =
            assertFailsWith<UnresolvedLockKeyPlaceholderException> {
                renderTemplatedKey((1..9).joinToString("-") { "{{P$it}}" }, emptyMap(), textCompiler)
            }
        assertEquals(listOf("P1", "P2", "P3", "P4", "P5"), ex.placeholders)
    }

    @Test
    fun `a key templated on HMR_AGENT_NAME is denied, not left literal`() {
        // HMR_AGENT_NAME is appended at run-start, after the key renders, so AGENT.md calls it unusable in a key
        // template; the denial is what that means in practice.
        val ex =
            assertFailsWith<UnresolvedLockKeyPlaceholderException> {
                factory.createWorkspaceConfig(
                    lineage = RunLineage(processId = 7),
                    agent = workspaceAgent(lockKey = "{{HMR_AGENT_NAME}}-lock"),
                    queryParams = emptyMap(),
                )
            }

        assertEquals(listOf("HMR_AGENT_NAME"), ex.placeholders)
    }

    @Test
    fun `renderTemplatedKey renders a fully resolvable key`() {
        assertEquals("k-1", renderTemplatedKey("k-{{HMR_PROCESS_ID}}", mapOf("HMR_PROCESS_ID" to "1"), textCompiler))
    }

    @Test
    fun `HMR_ARTIFACTS_DIR and HMR_WORK_DIR injected into result env`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertEquals(config.artifacts.toString(), config.env[EnvConstants.ARTIFACTS_DIR])
        assertEquals(config.workdir.toString(), config.env[EnvConstants.WORK_DIR])
    }

    @Test
    fun `allowlisted host env keys are layered into the child env`() {
        val hostEnv =
            mapOf(
                "PATH" to "/usr/bin",
                "HOME" to "/Users/op",
                "SECRET_LEAK" to "must-not-flow",
                "LANG" to "C.UTF-8",
            )
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = globalEnv,
                        parentEnvAllowlist = listOf("PATH", "HOME", "LANG", "TZ"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { hostEnv },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertEquals("/usr/bin", config.env["PATH"])
        assertEquals("/Users/op", config.env["HOME"])
        assertEquals("C.UTF-8", config.env["LANG"])
        assertTrue("SECRET_LEAK" !in config.env, "Non-allowlisted host env must not leak")
    }

    @Test
    fun `globalEnv overrides allowlisted host env on collision`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = mapOf("PATH" to "/custom/bin"),
                        parentEnvAllowlist = listOf("PATH"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { mapOf("PATH" to "/usr/bin") },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertEquals("/custom/bin", config.env["PATH"])
    }

    @Test
    fun `allowlist entries missing from host env are skipped silently`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = emptyMap(),
                        parentEnvAllowlist = listOf("PATH", "NOT_SET_ANYWHERE"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { mapOf("PATH" to "/usr/bin") },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertEquals("/usr/bin", config.env["PATH"])
        assertTrue("NOT_SET_ANYWHERE" !in config.env)
    }

    // ---- Remote runners: no parent-env layering, per-runner env layer ----

    @Test
    fun `includeParentEnv false drops every allowlisted host key`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = emptyMap(),
                        parentEnvAllowlist = listOf("PATH", "HOME", "LANG", "TZ"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = {
                    mapOf(
                        "PATH" to "/usr/bin",
                        "HOME" to "/home/homer",
                        "LANG" to "C.UTF-8",
                        "TZ" to "Asia/Tokyo",
                    )
                },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
                runner = RunnerEnvLayer(includeParentEnv = false),
            )
        assertTrue("PATH" !in config.env)
        assertTrue("HOME" !in config.env)
        assertTrue("LANG" !in config.env)
        assertTrue("TZ" !in config.env)
    }

    @Test
    fun `includeParentEnv false still honours globalEnv runnerEnv agentEnv and query params`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = mapOf("HOME" to "/from-global"),
                        parentEnvAllowlist = listOf("PATH", "HOME"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { mapOf("PATH" to "/usr/bin", "HOME" to "/home/homer") },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(env = mapOf("LANG" to "from-agent")),
                queryParams = mapOf("TZ" to "from-query"),
                runner =
                    RunnerEnvLayer(
                        env = mapOf("CI" to "true"),
                        includeParentEnv = false,
                    ),
            )
        assertEquals("/from-global", config.env["HOME"], "explicitly-set globalEnv must survive")
        assertEquals("true", config.env["CI"], "runner env must survive")
        assertEquals("from-agent", config.env["LANG"], "agent env must survive")
        assertEquals("from-query", config.env["TZ"], "query params must survive")
        assertTrue("PATH" !in config.env, "host PATH must not reach a remote runner")
    }

    @Test
    fun `parentEnvLayerNames tracks only allowlisted keys still holding their host value`() {
        val hostEnv = mapOf("PATH" to "/usr/bin", "HOME" to "/home/homer", "LANG" to "C.UTF-8")
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = mapOf("PATH" to "/custom/bin"),
                        parentEnvAllowlist = listOf("PATH", "HOME", "LANG", "TZ"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { hostEnv },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent =
                    workspaceAgent(
                        // HOME re-set by the agent: it must drop out of the host layer set.
                        env = mapOf("HOME" to "/home/agent"),
                    ),
                queryParams = emptyMap(),
            )
        assertTrue("PATH" !in config.parentEnvLayerNames, "a globalEnv-overridden key is the operator's value, not the host's")
        assertTrue("HOME" !in config.parentEnvLayerNames, "an agent-overridden key must not count as host-layer")
        assertEquals("C.UTF-8", config.env["LANG"])
        assertTrue("LANG" in config.parentEnvLayerNames, "a key still holding its host value is host-layer")
        assertTrue("TZ" !in config.parentEnvLayerNames, "a key absent from the host env is not host-layer")
    }

    @Test
    fun `includeParentEnv false leaves parentEnvLayerNames empty`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = emptyMap(),
                        parentEnvAllowlist = listOf("HOME"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { mapOf("HOME" to "/home/homer") },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
                runner = RunnerEnvLayer(includeParentEnv = false),
            )
        assertTrue(config.parentEnvLayerNames.isEmpty(), "a remote run's env carries no host layer to track")
    }

    @Test
    fun `runnerEnv overrides globalEnv and is overridden by agentEnv`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(env = mapOf("RUNNER_KEY" to "from-agent")),
                queryParams = emptyMap(),
                runner = RunnerEnvLayer(env = mapOf("RUNNER_KEY" to "from-runner", "GLOBAL_VAR" to "from-runner")),
            )
        assertEquals("from-agent", config.env["RUNNER_KEY"])
        assertEquals("from-runner", config.env["GLOBAL_VAR"], "runnerEnv overrides globalEnv")
    }

    @Test
    fun `includeParentEnv default keeps the allowlisted host keys for the local runner`() {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer/{{HMR_SERVER_ID}}",
                        globalEnv = emptyMap(),
                        parentEnvAllowlist = listOf("PATH", "HOME"),
                    ),
                textCompiler = textCompiler,
                hostEnvSupplier = { mapOf("PATH" to "/usr/bin", "HOME" to "/home/homer") },
            )
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )
        assertEquals("/usr/bin", config.env["PATH"])
        assertEquals("/home/homer", config.env["HOME"])
    }

    @Test
    fun `@SYSENV-backed runnerEnv names are marked secret for the matching alias only`() {
        val redactingFactory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer",
                        globalEnv = emptyMap(),
                        sysEnvBackedRunnerEnvNames = mapOf("macos" to setOf("REPO_TOKEN")),
                    ),
                textCompiler = textCompiler,
            )

        val macosRun =
            redactingFactory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
                runner =
                    RunnerEnvLayer(
                        env = mapOf("REPO_TOKEN" to "tok-secret"),
                        alias = "macos",
                    ),
            )
        assertTrue("REPO_TOKEN" in macosRun.secretEnvNames)

        val otherRun =
            redactingFactory.createWorkspaceConfig(
                lineage = RunLineage(processId = 2),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
                runner =
                    RunnerEnvLayer(
                        env = mapOf("REPO_TOKEN" to "tok-secret"),
                        alias = "other-runner",
                    ),
            )
        assertFalse("REPO_TOKEN" in otherRun.secretEnvNames)
    }

    @Test
    fun `a blank runner alias is refused when runner env names are @SYSENV-backed`() {
        val redactingFactory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer",
                        globalEnv = emptyMap(),
                        sysEnvBackedRunnerEnvNames = mapOf("macos" to setOf("REPO_TOKEN")),
                    ),
                textCompiler = textCompiler,
            )

        assertFailsWith<IllegalArgumentException> {
            redactingFactory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
                runner = RunnerEnvLayer(),
            )
        }
    }

    // ---- Telemetry redaction seeding ----

    @Test
    fun `@SYSENV-backed globalEnv names are marked secret so telemetry redacts them`() {
        val redactingFactory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer",
                        globalEnv = mapOf("REPO_TOKEN" to "tok-secret", "API_URL" to "https://example.test"),
                        sysEnvBackedGlobalEnvNames = setOf("REPO_TOKEN"),
                    ),
                textCompiler = textCompiler,
            )

        val config =
            redactingFactory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )

        assertTrue("REPO_TOKEN" in config.secretEnvNames)
        // A literal (non-@SYSENV) global stays unredacted: Homer cannot tell a
        // token from a URL, and masking every global would gut telemetry.
        assertFalse("API_URL" in config.secretEnvNames)
        assertEquals("***", SecretRedactor.from(config.env, config.secretEnvNames).redact("tok-secret"))
    }

    @Test
    fun `declared secret inputs are kept alongside the @SYSENV-backed globals`() {
        val redactingFactory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = "/tmp/homer",
                        globalEnv = mapOf("REPO_TOKEN" to "tok-secret"),
                        sysEnvBackedGlobalEnvNames = setOf("REPO_TOKEN"),
                    ),
                textCompiler = textCompiler,
            )

        val config =
            redactingFactory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
                secretEnvNames = setOf("DECLARED_SECRET"),
            )

        assertTrue("DECLARED_SECRET" in config.secretEnvNames)
        assertTrue("REPO_TOKEN" in config.secretEnvNames)
    }

    @Test
    fun `callback token is always marked secret even though it is appended after config creation`() {
        val config =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 1),
                agent = workspaceAgent(),
                queryParams = emptyMap(),
            )

        assertTrue(EnvConstants.CALLBACK_TOKEN in config.secretEnvNames)
        // The redactor resolves names to values at redact time, so a token appended
        // to the env after this call (Process.execute) is still covered.
        val withToken = config.env + (EnvConstants.CALLBACK_TOKEN to "tok-abc123")
        assertEquals(
            "callback ***",
            SecretRedactor.from(withToken, config.secretEnvNames).redact("callback tok-abc123"),
        )
    }

    @Test
    fun `a per-run path that resolves through a planted symlink is rejected`(
        @TempDir root: Path,
    ) {
        // An earlier same-UID run plants root/<future-id> as a symlink into its own dir.
        val shared = Files.createDirectories(root.resolve("attacker/shared"))
        Files.createSymbolicLink(root.resolve("7"), shared) // predictable next process id = 7
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = root.toString(),
                        globalEnv = emptyMap(),
                    ),
                textCompiler = DefaultTextCompiler(),
            )
        val ex =
            assertFailsWith<WorkspaceException> {
                factory.createWorkspaceConfig(
                    lineage = RunLineage(processId = 7),
                    agent = workspaceAgent(workspace = WorkspaceAgentConfig(path = "{{HMR_PROCESS_ID}}")),
                    queryParams = emptyMap(),
                )
            }
        assertTrue(ex.message!!.contains("symlink"), "message=${ex.message}")
    }

    @Test
    fun `a normal per-run path on a real root still succeeds`(
        @TempDir root: Path,
    ) {
        val factory =
            WorkspaceConfigFactory(
                config =
                    WorkspaceEnvConfig(
                        workspaceRoot = root.toString(),
                        globalEnv = emptyMap(),
                    ),
                textCompiler = DefaultTextCompiler(),
            )
        val cfg =
            factory.createWorkspaceConfig(
                lineage = RunLineage(processId = 7),
                agent = workspaceAgent(workspace = WorkspaceAgentConfig(path = "{{HMR_PROCESS_ID}}")),
                queryParams = emptyMap(),
            )
        assertTrue(cfg.projectRoot.endsWith("7"), "projectRoot=${cfg.projectRoot}")
    }

    @Test
    fun `the env config's toString names the global env keys without their values`() {
        val rendered = WorkspaceEnvConfig(workspaceRoot = "/tmp/homer", globalEnv = mapOf("REPO_TOKEN" to "tok-secret")).toString()

        assertTrue("REPO_TOKEN" in rendered, "the key is named: $rendered")
        assertFalse("tok-secret" in rendered, "the value never is: $rendered")
    }
}
