package homer.app.services

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.fixtures.repoRoot
import homer.app.infra.AgentDirs
import homer.app.infra.SysEnvResolver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps the bundled `example/agents/` on the current format: loading them through the real
 * [AgentsService] path, under the example config's `agentSysEnvAllowlist`, must log no deprecation WARN
 * (`queryParams`, STRING/NUMBER/ANY, `traceTags`).
 */
class ExampleAgentsDeprecationTest {
    private val logger = LoggerFactory.getLogger("ExampleAgentsDeprecationTest") as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun attach() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun deprecationWarnings() =
        appender.list
            .filter { it.level == Level.WARN && it.formattedMessage.contains("deprecated", ignoreCase = true) }
            .map { it.formattedMessage }

    @Test
    fun `bundled example agents log no deprecation warning`() {
        val dir = File(repoRoot, "example/agents")
        val expected =
            dir
                .listFiles { f -> f.isDirectory && AgentDirs.DEFINITION_FILE_NAMES.any { File(f, it).isFile } }!!
                .map { it.name }
                .toSet()

        val allowlist = exampleConfigSysEnvAllowlist()
        // Compose passes an unset optional variable as empty, so the agents load with an empty value.
        val service =
            AgentsService(dir.path, logger, SysEnvResolver { name -> "".takeIf { name in allowlist } }, agentSysEnvNames = allowlist)

        val loaded =
            service.agents.keys
                .mapNotNull { service.getAgentDir(it)?.fileName?.toString() }
                .toSet()
        assertEquals(expected, loaded, "every example agent must load; missing dirs: ${expected - loaded}")
        val warnings = deprecationWarnings()
        assertTrue(warnings.isEmpty(), "example agents use deprecated syntax:\n${warnings.joinToString("\n")}")
    }

    @Test
    fun `every example config lets the bundled agents read their host variables`() {
        val needed = exampleConfigSysEnvAllowlist()
        for (config in listOf("config.json", "config-local.json", "config-custom.json")) {
            assertEquals(needed, exampleConfigSysEnvAllowlist(config), "example/config/$config agentSysEnvAllowlist")
        }
    }

    private fun exampleConfigSysEnvAllowlist(config: String = "config.json"): Set<String> =
        Json
            .parseToJsonElement(File(repoRoot, "example/config/$config").readText())
            .jsonObject["agentSysEnvAllowlist"]
            ?.jsonArray
            ?.map { it.jsonPrimitive.content }
            ?.toSet()
            .orEmpty()

    private fun warningsFor(agentYaml: String): List<String> {
        val root = Files.createTempDirectory("deprecated-agents")
        try {
            val agentDir = Files.createDirectories(root.resolve("legacy"))
            Files.writeString(agentDir.resolve("agent.yaml"), agentYaml.trimIndent())
            AgentsService(root.toString(), logger)
            return deprecationWarnings()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a deprecated queryParams alias does log its warning`() {
        val warnings =
            warningsFor(
                """
                name: legacy
                commands:
                  - !<cmd>
                    cmd: "echo hi"
                queryParams:
                  - paramName: n
                    type: string
                    required: false
                """,
            )

        assertTrue(warnings.any { it.contains("deprecated 'queryParams' alias") }, "saw $warnings")
    }

    @Test
    fun `a deprecated param type does log its warning`() {
        val warnings =
            warningsFor(
                """
                name: legacy
                commands:
                  - !<cmd>
                    cmd: "echo hi"
                inputs:
                  - paramName: n
                    type: STRING
                    required: false
                """,
            )

        assertTrue(warnings.any { it.contains("deprecated param types") }, "saw $warnings")
    }
}
