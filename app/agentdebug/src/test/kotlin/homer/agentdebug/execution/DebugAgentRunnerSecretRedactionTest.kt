package homer.agentdebug.execution

import homer.agentdebug.ConfigLoader
import homer.app.models.Agent
import homer.app.models.ClaudeCmdOptions
import homer.app.models.Command
import homer.app.models.LlmEscalation
import homer.app.models.LlmPrompt
import homer.app.models.Param
import homer.app.models.ParamSource
import homer.app.models.ResultEnvParam
import homer.app.models.SrcType
import homer.app.models.When
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertFalse

/**
 * CWE-532 parity with the server: a `@SYSENV:`-sourced `globalEnv` value must be masked in the debug-run stdout
 * sinks this suite captures (`[DRY ]` argv, `[WHEN]`/`[ESCALATE]` lines, a real run's `[ENV ]` captures). Its span
 * side is pinned by `WorkspaceConfigFactoryTest`.
 */
class DebugAgentRunnerSecretRedactionTest {
    private val secret = "tok-s3cr3t-token-value"

    private fun capture(block: () -> Unit): String {
        val buffer = ByteArrayOutputStream()
        val original = System.out
        System.setOut(PrintStream(buffer))
        try {
            block()
        } finally {
            System.setOut(original)
        }
        return buffer.toString()
    }

    /**
     * A one-command Claude agent whose argv and `when` predicate carry the global.
     * The `when` predicate is printed verbatim by [DryRunPrinter], so the resolved
     * credential is placed in it directly to exercise that sink's redaction too.
     */
    private fun dryRunOutput(
        tempDir: Path,
        globalEnvYaml: String,
        optionValue: String,
    ): String {
        val configPath = tempDir.resolve("app.yaml")
        configPath.writeText(
            """
            agentsSearchPath: "${tempDir.resolve("agents")}"
            workspaceRootPath: "${tempDir.resolve("ws")}"
            databasePath: "${tempDir.resolve("db.sqlite")}"
            globalEnv:
            $globalEnvYaml
            """.trimIndent(),
        )
        val appConfig = ConfigLoader.loadAppConfig(configPath.toString(), mapOf("REPO_TOKEN" to secret))
        val agent =
            Agent(
                name = "redaction-agent",
                commands =
                    listOf(
                        Command.Claude(
                            prompt = LlmPrompt.Prompt("hi"),
                            options = ClaudeCmdOptions(options = listOf("--token", optionValue)),
                            whenClause =
                                When(
                                    When.Operator.ALL,
                                    listOf("curl -sf -H \"Authorization: Bearer $secret\" https://example.test/health"),
                                ),
                            escalate =
                                listOf(
                                    LlmEscalation(
                                        model = "claude-opus-5-5[1m]",
                                        options = listOf("--token", optionValue),
                                        whenClause = When(When.Operator.ANY, listOf("true")),
                                    ),
                                ),
                        ),
                    ),
            )
        return capture {
            runBlocking {
                DebugAgentRunner(
                    appConfig = appConfig,
                    agent = agent,
                    options =
                        DebugRunOptions(
                            envOverrides = mapOf("REPO_TOKEN" to secret),
                            inputMap = emptyMap(),
                            dryRun = true,
                            keepWorkspace = false,
                            cmdIndex = null,
                        ),
                    logger = LoggerFactory.getLogger("agentdebug-test"),
                ).run()
            }
        }
    }

    /**
     * A real (non-dry) run of [commands] against a config whose `globalEnv` is [globalEnvYaml];
     * returns `run()`'s error flag and everything printed. [inputs] declares the agent's inputs and
     * [inputMap] supplies their values (keyed by `paramName`, passed straight to the workspace env).
     */
    private fun realRun(
        tempDir: Path,
        commands: List<Command>,
        globalEnvYaml: String = "  TOKEN: \"@SYSENV:REPO_TOKEN\"",
        inputs: List<Param>? = null,
        inputMap: Map<String, String> = emptyMap(),
    ): Pair<Boolean, String> {
        val configPath = tempDir.resolve("app.yaml")
        configPath.writeText(
            """
            agentsSearchPath: "${tempDir.resolve("agents")}"
            workspaceRootPath: "${tempDir.resolve("ws")}"
            databasePath: "${tempDir.resolve("db.sqlite")}"
            globalEnv:
            $globalEnvYaml
            """.trimIndent(),
        )
        val appConfig = ConfigLoader.loadAppConfig(configPath.toString(), mapOf("REPO_TOKEN" to secret))
        val runner =
            DebugAgentRunner(
                appConfig = appConfig,
                agent = Agent(name = "redaction-agent", inputs = inputs, commands = commands),
                options =
                    DebugRunOptions(
                        envOverrides = mapOf("REPO_TOKEN" to secret),
                        inputMap = inputMap,
                        dryRun = false,
                        keepWorkspace = false,
                        cmdIndex = null,
                    ),
                logger = LoggerFactory.getLogger("agentdebug-test"),
            )
        val buffer = ByteArrayOutputStream()
        val original = System.out
        System.setOut(PrintStream(buffer))
        val hadError =
            try {
                runBlocking { runner.run() }
            } finally {
                System.setOut(original)
            }
        return hadError to buffer.toString()
    }

    @Test
    fun `dry-run masks a whole-value @SYSENV globalEnv in argv, when and escalate lines`(
        @TempDir tempDir: Path,
    ) {
        val out = dryRunOutput(tempDir, "  TOKEN: \"@SYSENV:REPO_TOKEN\"", "{{TOKEN}}")

        assertFalse(secret in out, out)
        assertContains(out.lines().first { it.startsWith("[DRY ] cmd:") }, "--token ***")
        assertContains(out.lines().first { it.startsWith("[WHEN ") }, "***")
        assertContains(out.lines().first { it.startsWith("[ESCALATE 1]") }, "--token ***")
    }

    @Test
    fun `dry-run masks an embedded @SYSENV globalEnv in argv, when and escalate lines`(
        @TempDir tempDir: Path,
    ) {
        val out = dryRunOutput(tempDir, "  HEADER: \"Bearer @SYSENV:REPO_TOKEN\"", "{{HEADER}}")

        assertFalse(secret in out, out)
        assertContains(out.lines().first { it.startsWith("[DRY ] cmd:") }, "--token ***")
        assertContains(out.lines().first { it.startsWith("[WHEN ") }, "***")
        assertContains(out.lines().first { it.startsWith("[ESCALATE 1]") }, "--token ***")
    }

    @Test
    fun `a real run masks a secret captured through resultEnvParam in its ENV line`(
        @TempDir tempDir: Path,
    ) {
        val (_, out) =
            realRun(
                tempDir,
                listOf(
                    Command.Cmd(
                        cmd = listOf("sh", "-c", "printf %s \"\$TOKEN\""),
                        label = "capture",
                        resultEnvParam = listOf(ResultEnvParam(SrcType.STD_OUT, "CAPTURED")),
                    ),
                ),
            )

        val envLines = out.lines().filter { it.startsWith("[ENV ]") }
        assertContains(envLines.single(), "CAPTURED=***")
        assertFalse(envLines.any { secret in it }, out)
    }

    @Test
    fun `a real run masks a declared secret input supplied via inputMap and captured through resultEnvParam`(
        @TempDir tempDir: Path,
    ) {
        // Its own name and value: the needle must come from the declared secret input alone, not from the
        // default `TOKEN` global that `@SYSENV:REPO_TOKEN` folds into the redactor independently (ADR-0052).
        val inputSecret = "in-put-s3cr3t-value"
        val (_, out) =
            realRun(
                tempDir,
                listOf(
                    Command.Cmd(
                        cmd = listOf("sh", "-c", "printf %s \"\$INPUT_TOKEN\""),
                        label = "capture",
                        resultEnvParam = listOf(ResultEnvParam(SrcType.STD_OUT, "CAPTURED")),
                    ),
                ),
                inputs = listOf(Param(paramName = "INPUT_TOKEN", src = ParamSource.QUERY, secret = true)),
                inputMap = mapOf("INPUT_TOKEN" to inputSecret),
            )

        val envLines = out.lines().filter { it.startsWith("[ENV ]") }
        assertContains(envLines.single(), "CAPTURED=***")
        assertFalse(envLines.any { inputSecret in it }, out)
    }

    @Test
    fun `a real run masks an embedded secret captured through resultEnvParam in its ENV line`(
        @TempDir tempDir: Path,
    ) {
        val (_, out) =
            realRun(
                tempDir,
                listOf(
                    Command.Cmd(
                        cmd = listOf("sh", "-c", "printf %s \"\$HEADER\""),
                        label = "capture",
                        resultEnvParam = listOf(ResultEnvParam(SrcType.STD_OUT, "CAPTURED")),
                    ),
                ),
                globalEnvYaml = "  HEADER: \"Bearer @SYSENV:REPO_TOKEN\"",
            )

        val envLines = out.lines().filter { it.startsWith("[ENV ]") }
        // Either needle can win the fold: the whole "Bearer …" value or the bare token inside it.
        assertContains(envLines.single(), "***")
        assertFalse(envLines.any { secret in it }, out)
    }

    @Test
    fun `a step exiting with its finishExitCode ends the run before the next step`(
        @TempDir tempDir: Path,
    ) {
        val (hadError, out) =
            realRun(
                tempDir,
                listOf(
                    Command.Cmd(cmd = listOf("sh", "-c", "exit 3"), label = "finisher", finishExitCode = 3),
                    Command.Cmd(cmd = listOf("sh", "-c", "echo never-runs"), label = "next"),
                ),
            )

        assertFalse(hadError, out)
        assertContains(out, "[INFO] finishExitCode=3 reached. Finishing run.")
        assertContains(out, "[INFO] Done: 1 executed, 0 skipped")
        assertFalse("never-runs" in out, out)
    }

    @Test
    fun `the debug run options' toString names the input and env keys without their values`() {
        val rendered =
            DebugRunOptions(
                envOverrides = mapOf("REPO_TOKEN" to secret),
                inputMap = mapOf("TICKET" to secret),
            ).toString()

        assertContains(rendered, "REPO_TOKEN")
        assertContains(rendered, "TICKET")
        assertFalse(secret in rendered, rendered)
    }
}
