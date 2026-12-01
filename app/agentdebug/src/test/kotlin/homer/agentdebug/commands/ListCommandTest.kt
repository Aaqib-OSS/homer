package homer.agentdebug.commands

import homer.app.models.AppConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertTrue

/**
 * `agentdebug` builds its own [homer.app.services.AgentsService], so it inherits
 * nested discovery — this is the coverage that says so (ADR-0068).
 */
class ListCommandTest {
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

    private fun appConfig(tempDir: Path) =
        AppConfig(
            agentsSearchPath = tempDir.toString(),
            workspaceRootPath = tempDir.resolve("workspace").toString(),
            databasePath = tempDir.resolve("db.sqlite").toString(),
        )

    private fun writeAgent(
        dir: Path,
        name: String,
    ) {
        dir.createDirectories()
        dir.resolve("agent.yaml").writeText(
            """
            name: $name
            description: fixture
            commands:
              - !<cmd>
                cmd: "echo hi"
            """.trimIndent(),
        )
    }

    @Test
    fun `list prints a nested agent and its parent`(
        @TempDir tempDir: Path,
    ) {
        writeAgent(tempDir.resolve("web-pipeline"), "web_pipeline")
        writeAgent(tempDir.resolve("web-pipeline/nodes/analysis"), "analysis")

        val out = capture { ListCommand(appConfig(tempDir)).run() }

        assertContains(out, "Available agents (2)")
        assertContains(out, "web_pipeline")
        assertContains(out, "analysis")
    }

    @Test
    fun `list marks an agent whose cron schedule is off`(
        @TempDir tempDir: Path,
    ) {
        writeAgent(tempDir.resolve("active"), "active")
        val paused = tempDir.resolve("paused")
        paused.createDirectories()
        paused.resolve("agent.yaml").writeText(
            """
            name: paused
            description: fixture
            commands:
              - !<cmd>
                cmd: "echo hi"
            cron:
              expression: "* * * * *"
              enabled: false
            """.trimIndent(),
        )

        val out = capture { ListCommand(appConfig(tempDir)).run() }

        assertContains(out, "cron: * * * * *, schedule off")
    }

    @Test
    fun `list prints the plain cron form for a schedule that is on`(
        @TempDir tempDir: Path,
    ) {
        val scheduled = tempDir.resolve("scheduled")
        scheduled.createDirectories()
        scheduled.resolve("agent.yaml").writeText(
            """
            name: scheduled
            description: fixture
            commands:
              - !<cmd>
                cmd: "echo hi"
            cron:
              expression: "* * * * *"
            """.trimIndent(),
        )

        val out = capture { ListCommand(appConfig(tempDir)).run() }

        // The closing paren pins the end of the line: no `, schedule off` suffix follows.
        assertContains(out, "(1 command, cron: * * * * *)")
        assertTrue(!out.contains(", schedule off"))
    }

    @Test
    fun `list stays empty when only a hidden directory holds a definition`(
        @TempDir tempDir: Path,
    ) {
        writeAgent(tempDir.resolve(".git/hooks"), "hidden_agent")

        val out = capture { ListCommand(appConfig(tempDir)).run() }

        assertContains(out, "Available agents (0)")
    }
}
