package homer.agentdebug

import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** The root command: its help, and its `--config` / `--env` loading through the `list` subcommand. */
class MainTest {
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

    private fun configFile(tempDir: Path): Path {
        tempDir.resolve("agents/hello").createDirectories().resolve("agent.yaml").writeText(
            """
            name: hello
            description: fixture
            commands:
              - !<cmd>
                cmd: "echo hi"
            """.trimIndent(),
        )
        return tempDir.resolve("app.yaml").also {
            it.writeText(
                """
                agentsSearchPath: "${tempDir.resolve("agents")}"
                workspaceRootPath: "${tempDir.resolve("ws")}"
                databasePath: "${tempDir.resolve("db.sqlite")}"
                globalEnv:
                  TOKEN: "@SYSENV:AGENTDEBUG_MAIN_TEST_TOKEN"
                """.trimIndent(),
            )
        }
    }

    private fun cli() = AgentdebugCli().subcommands(ListSubcommand())

    @Test
    fun `list loads the config with the --env file resolving its @SYSENV references`(
        @TempDir tempDir: Path,
    ) {
        val config = configFile(tempDir)
        val env = tempDir.resolve("vars.env").also { it.writeText("AGENTDEBUG_MAIN_TEST_TOKEN=s3cr3t\n") }

        val output = capture { cli().parse(listOf("--config", config.toString(), "--env", env.toString(), "list")) }

        assertContains(output, "hello")
    }

    @Test
    fun `list without --env resolves @SYSENV from the host environment`(
        @TempDir tempDir: Path,
    ) {
        val config = configFile(tempDir)
        config.writeText(config.toFile().readText().replace("AGENTDEBUG_MAIN_TEST_TOKEN", "PATH"))

        val output = capture { cli().parse(listOf("--config", config.toString(), "list")) }

        assertContains(output, "hello")
    }

    @Test
    fun `list with a config holding an unknown key fails naming the key`(
        @TempDir tempDir: Path,
    ) {
        val config = configFile(tempDir)
        config.toFile().appendText("\nunknownKey: 1\n")

        val error = assertFailsWith<Exception> { cli().parse(listOf("--config", config.toString(), "list")) }

        assertContains(error.message.orEmpty(), "unknownKey")
    }

    @Test
    fun `run passes the root's config, env file and flags to the debug runner`(
        @TempDir tempDir: Path,
    ) {
        val config = configFile(tempDir)
        val env = tempDir.resolve("vars.env").also { it.writeText("AGENTDEBUG_MAIN_TEST_TOKEN=s3cr3t\n") }
        val envWithExtra =
            tempDir.resolve("extra.env").also { it.writeText("AGENTDEBUG_MAIN_TEST_TOKEN=s3cr3t\nEXTRA=one\n") }
        val input = tempDir.resolve("inputs.env").also { it.writeText("first=a\nsecond=b\n") }

        val output = dryRun(config.toString(), env.toString(), input.toString())

        assertContains(output, "[INFO] Agent: hello (1 command)")
        assertContains(output, "+ 2 input = ")
        assertContains(output, "[DRY ] cmd: echo hi")
        assertFalse("[INFO] Done:" in output, output)
        // The env file's entries are layered into the workspace env, so a second entry raises the printed total.
        assertEquals(envVarCount(output) + 1, envVarCount(dryRun(config.toString(), envWithExtra.toString(), input.toString())))
    }

    /** Runs `run hello --dry-run` through the root CLI with [config] as `--config`, [env] as `--env`, [input] as `--input`. */
    private fun dryRun(
        config: String,
        env: String,
        input: String,
    ): String =
        capture {
            AgentdebugCli()
                .subcommands(RunSubcommand())
                .parse(listOf("--config", config, "--env", env, "run", "hello", "--input", input, "--dry-run"))
        }

    /** The total var count the run's `[INFO] Env:` line reports. */
    private fun envVarCount(output: String): Int = Regex("""= (\d+) vars""").find(output)!!.groupValues[1].toInt()

    @Test
    fun `the help has one usage line per registered subcommand and no other`() {
        val cli = agentdebugCli()

        val usages = usagesOf(cli.test("--help").stdout)

        assertEquals(
            cli.registeredSubcommands().map { it.commandName }.sorted(),
            usages.map(::subcommandOf).sorted(),
            usages.joinToString("\n"),
        )
    }

    @Test
    fun `each usage in the help starts a line of its own`() {
        val cli = agentdebugCli()
        val lineStarts = usageBlockLines(cli.test("--help").stdout).filter { it.startsWith("agentdebug ") }

        assertEquals(
            cli
                .registeredSubcommands()
                .map {
                    it.commandName
                }.sorted(),
            lineStarts.map(::subcommandOf).sorted(),
            lineStarts.joinToString("\n"),
        )
    }

    @Test
    fun `the help's hash-password usage says it needs no --config`() {
        val usage = usagesOf(agentdebugCli().test("--help").stdout).single { subcommandOf(it) == "hash-password" }

        assertContains(usage, "needs no --config")
    }

    /** The hand-written usage block's entries, each rejoined across the help formatter's wrapping. */
    private fun usagesOf(help: String): List<String> =
        usageBlockLines(help)
            .joinToString(" ")
            .split(Regex("(?=agentdebug )"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /** The hand-written usage block's rendered lines, trimmed. */
    private fun usageBlockLines(help: String): List<String> =
        help
            .lines()
            .map { it.trim() }
            .dropWhile { it != "Usage:" }
            .drop(1)
            .takeWhile { it.isNotEmpty() }

    private fun subcommandOf(usage: String): String = usage.split(" ").drop(1).first { it.matches(Regex("[a-z][a-z-]*")) }

    @Test
    fun `a subcommand without --config fails`() {
        val e = assertFailsWith<IllegalStateException> { cli().parse(listOf("list")) }

        assertEquals("--config is required for this subcommand", e.message)
    }
}
