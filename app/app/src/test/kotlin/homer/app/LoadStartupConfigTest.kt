package homer.app

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.infra.SysEnvResolver
import homer.app.models.RunnerConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** The startup half of `main`: read, size-cap, parse and `@SYSENV`-resolve the config file. */
class LoadStartupConfigTest {
    @TempDir
    lateinit var dir: File

    private val path: String = System.getenv("PATH")

    private fun file(
        name: String,
        content: String,
    ): String = File(dir, name).apply { writeText(content) }.absolutePath

    /**
     * Runs [block] with stdout and the `homer.app.Application` log captured, restoring both afterwards.
     * Returns the result, everything printed and the error lines logged.
     */
    private fun <T> capturingOutput(block: () -> T): Triple<T, String, List<String>> {
        val logger = LoggerFactory.getLogger("homer.app.Application") as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val originalOut = System.out
        val buffer = ByteArrayOutputStream()
        logger.addAppender(appender)
        System.setOut(PrintStream(buffer, true))
        try {
            return Triple(block(), buffer.toString(), appender.list.filter { it.level == Level.ERROR }.map { it.formattedMessage })
        } finally {
            System.setOut(originalOut)
            logger.detachAppender(appender)
        }
    }

    /** Asserts [name] is refused like a malformed config: no throw, no hardening, one error naming the extension. */
    private fun assertUnsupportedExtensionRefused(
        name: String,
        extension: String,
    ) {
        val (result, stdout, errors) =
            capturingOutput {
                loadStartupConfig(arrayOf(file(name, "agentsSearchPath: a")), hardenJvm = { fail("hardened an unsupported config") })
            }

        assertNull(result)
        assertEquals(1, errors.size, errors.toString())
        listOf(stdout, errors.single()).forEach { message ->
            assertTrue("extension '$extension'" in message, message)
            assertTrue(".yaml" in message && ".json" in message, message)
        }
        assertTrue("agentsSearchPath" !in stdout, stdout)
    }

    @Test
    fun `no config path argument refuses to start`() {
        assertNull(loadStartupConfig(emptyArray(), hardenJvm = {}))
    }

    @Test
    fun `a config that does not load never hardens the JVM`() {
        assertNull(loadStartupConfig(emptyArray(), hardenJvm = { fail("hardened without a config") }))
        assertNull(loadStartupConfig(arrayOf(file("config.json", "{ not json")), hardenJvm = { fail("hardened a broken config") }))
    }

    @Test
    fun `a loaded config hardens the JVM once, before any @SYSENV reference is read`() {
        val events = mutableListOf<String>()
        val config =
            file(
                "config.json",
                """{"agentsSearchPath": "a", "workspaceRootPath": "w", "databasePath": "@SYSENV:DB_PATH"}""",
            )

        val resolved =
            loadStartupConfig(
                arrayOf(config),
                SysEnvResolver { name -> events.add("read $name").let { "homer.db" } },
                hardenJvm = { events.add("harden") },
            )

        assertEquals("homer.db", assertNotNull(resolved).databasePath)
        assertEquals(listOf("harden", "read DB_PATH"), events)
    }

    @Test
    fun `main without a config path returns before hardening the JVM or serving`() {
        main(emptyArray())
    }

    @Test
    fun `a missing config file refuses to start`() {
        assertNull(loadStartupConfig(arrayOf(File(dir, "absent.json").absolutePath), hardenJvm = {}))
    }

    private fun logConfig(): String = file("config.json", """{"agentsSearchPath": "a", "workspaceRootPath": "w", "databasePath": "d"}""")

    private fun loggerLevel(name: String): Level? = (LoggerFactory.getLogger(name) as Logger).level

    /** Restores the named loggers' levels afterwards, so one case never leaks into another. */
    private fun <T> withLoggerLevels(
        vararg names: String,
        block: () -> T,
    ): T {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val pinned = names.map { it to context.getLogger(it).level }
        try {
            return block()
        } finally {
            pinned.forEach { (name, level) -> context.getLogger(name).level = level }
        }
    }

    @Test
    fun `startup applies the HOMER_LOG_LEVELS override to the logback logger`() =
        withLoggerLevels("homer.app.services") {
            assertNotNull(
                loadStartupConfig(
                    arrayOf(logConfig()),
                    env = mapOf("HOMER_LOG_LEVELS" to "homer.app.services=debug"),
                    hardenJvm = {},
                ),
            )

            assertEquals(Level.DEBUG, loggerLevel("homer.app.services"))
        }

    @Test
    fun `startup applies every HOMER_LOG_LEVELS pair to its own logger`() =
        withLoggerLevels("homer.app.services", "io.ktor") {
            assertNotNull(
                loadStartupConfig(
                    arrayOf(logConfig()),
                    env = mapOf("HOMER_LOG_LEVELS" to "homer.app.services=debug,io.ktor=warn"),
                    hardenJvm = {},
                ),
            )

            assertEquals(Level.DEBUG, loggerLevel("homer.app.services"))
            assertEquals(Level.WARN, loggerLevel("io.ktor"))
        }

    @Test
    fun `startup replaces a logger level the logging config set`() =
        withLoggerLevels("homer.app.services") {
            val context = LoggerFactory.getILoggerFactory() as LoggerContext
            context.getLogger("homer.app.services").level = Level.INFO

            assertNotNull(
                loadStartupConfig(
                    arrayOf(logConfig()),
                    env = mapOf("HOMER_LOG_LEVELS" to "homer.app.services=debug"),
                    hardenJvm = {},
                ),
            )

            assertEquals(Level.DEBUG, loggerLevel("homer.app.services"))
        }

    @Test
    fun `startup applies the HOMER_LOG_LEVELS override even when the config is refused`() =
        withLoggerLevels("homer.app.services") {
            assertNull(
                loadStartupConfig(
                    arrayOf(file("config.json", "{ not json")),
                    env = mapOf("HOMER_LOG_LEVELS" to "homer.app.services=debug"),
                    hardenJvm = {},
                ),
            )

            assertEquals(Level.DEBUG, loggerLevel("homer.app.services"))
        }

    @Test
    fun `a config file over the 1 MiB bootstrap cap refuses to start without parsing it`() {
        val pad = "x".repeat(1024 * 1024)
        // Valid apart from its size, so only the cap can refuse it.
        val big = file("big.json", """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d","globalEnv":{"PAD":"$pad"}}""")
        assertNull(loadStartupConfig(arrayOf(big), hardenJvm = {}))
    }

    @Test
    fun `a yml config file is refused cleanly, naming the extension and the accepted ones`() {
        assertUnsupportedExtensionRefused("config.yml", "yml")
    }

    @Test
    fun `a config file with no extension is refused cleanly`() {
        assertUnsupportedExtensionRefused("config", "")
    }

    @Test
    fun `the usage block names both accepted config file types`() {
        val (result, stdout, _) = capturingOutput { loadStartupConfig(emptyArray(), hardenJvm = {}) }

        assertNull(result)
        assertTrue("config.yaml" in stdout && "config.json" in stdout, stdout)
    }

    @Test
    fun `a config file that does not parse refuses to start`() {
        assertNull(loadStartupConfig(arrayOf(file("config.json", "{ not json")), hardenJvm = {}))
    }

    @Test
    fun `a config with an unknown key refuses to start, naming the key`() {
        val config =
            file(
                "config.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d","unknownKey":1}""",
            )

        val (result, stdout, errors) =
            capturingOutput { loadStartupConfig(arrayOf(config), hardenJvm = { fail("hardened a refused config") }) }

        assertNull(result)
        assertEquals(1, errors.size, errors.toString())
        assertTrue("unknownKey" in errors.single(), errors.single())
        assertTrue("unknownKey" in stdout, stdout)
    }

    @Test
    fun `a json config is parsed, stamped with the server id and its SYSENV references resolved`() {
        val config =
            file(
                "config.json",
                """
                {
                  "agentsSearchPath": "agents",
                  "workspaceRootPath": "ws",
                  "databasePath": "@SYSENV:PATH",
                  "globalEnv": {"HOST_PATH": "@SYSENV:PATH", "PLAIN": "literal"},
                  "runners": {
                    "k8s": {"type": "kubernetes", "image": "ubuntu:24.04", "env": {"K8S_SECRET": "@SYSENV:PATH"}},
                    "mac": {
                      "type": "ssh", "host": "mac.example.com", "user": "runner", "auth": {"type": "agent"},
                      "remoteWorkspaceRoot": "/tmp/homer", "env": {"SSH_SECRET": "@SYSENV:PATH"}
                    },
                    "ext": {"type": "external", "token": "external-domain-token-0123456789", "env": {"EXT_SECRET": "@SYSENV:PATH"}}
                  }
                }
                """.trimIndent(),
            )

        val resolved = assertNotNull(loadStartupConfig(arrayOf(config), hardenJvm = {}))

        assertEquals(serverId, resolved.globalEnv[EnvConstants.SERVER_ID])
        assertEquals(path, resolved.globalEnv["HOST_PATH"])
        assertEquals("literal", resolved.globalEnv["PLAIN"])
        assertEquals(path, resolved.databasePath)
        assertTrue("HOST_PATH" in resolved.sysEnvBackedGlobalEnvNames)
        assertTrue("PLAIN" !in resolved.sysEnvBackedGlobalEnvNames)
        assertEquals(path, (resolved.runners["k8s"] as RunnerConfig.Kubernetes).env["K8S_SECRET"])
        assertEquals(path, (resolved.runners["mac"] as RunnerConfig.Ssh).env["SSH_SECRET"])
        assertEquals(path, (resolved.runners["ext"] as RunnerConfig.External).env["EXT_SECRET"])
        assertTrue("K8S_SECRET" in resolved.sysEnvBackedRunnerEnvNames.getValue("k8s"))
        assertTrue("SSH_SECRET" in resolved.sysEnvBackedRunnerEnvNames.getValue("mac"))
        assertTrue("EXT_SECRET" in resolved.sysEnvBackedRunnerEnvNames.getValue("ext"))
    }

    @Test
    fun `agent @SYSENV names are the configured allowlist plus the host variables globalEnv references, not its keys`() {
        val config =
            file(
                "config.json",
                """
                {
                  "agentsSearchPath": "agents", "workspaceRootPath": "ws", "databasePath": "homer.db",
                  "agentSysEnvAllowlist": ["EXTRA_NAME"],
                  "globalEnv": {"HOST_PATH": "Bearer @SYSENV:PATH", "PLAIN": "literal"}
                }
                """.trimIndent(),
            )

        val resolved = assertNotNull(loadStartupConfig(arrayOf(config), hardenJvm = {}))

        assertEquals(setOf("PATH"), resolved.globalEnvSysEnvNames)
        assertEquals(setOf("EXTRA_NAME", "PATH"), resolved.agentSysEnvNames)
    }

    @Test
    fun `an agentSysEnvAllowlist entry that is not a variable name refuses to start`() {
        val config =
            file(
                "config.json",
                """
                {"agentsSearchPath": "agents", "workspaceRootPath": "ws", "databasePath": "homer.db",
                 "agentSysEnvAllowlist": ["@SYSENV:TOKEN"]}
                """.trimIndent(),
            )

        assertNull(loadStartupConfig(arrayOf(config), hardenJvm = {}))
    }

    @Test
    fun `a yaml config is parsed too`() {
        val config =
            file(
                "config.yaml",
                """
                agentsSearchPath: agents
                workspaceRootPath: ws
                databasePath: homer.db
                """.trimIndent(),
            )

        val resolved = assertNotNull(loadStartupConfig(arrayOf(config), hardenJvm = {}))

        assertEquals("agents", resolved.agentsSearchPath)
        assertEquals("homer.db", resolved.databasePath)
        assertEquals(serverId, resolved.globalEnv[EnvConstants.SERVER_ID])
    }

    @Test
    fun `an unresolvable SYSENV reference refuses to start`() {
        val config =
            file(
                "config.json",
                """
                {"agentsSearchPath": "a", "workspaceRootPath": "w", "databasePath": "d",
                 "globalEnv": {"X": "@SYSENV:HOMER_TEST_VARIABLE_THAT_IS_NEVER_SET"}}
                """.trimIndent(),
            )

        assertNull(loadStartupConfig(arrayOf(config), hardenJvm = {}))
    }

    private fun corsConfig(vararg origins: String): String =
        file(
            "config.json",
            """{"agentsSearchPath": "a", "workspaceRootPath": "w", "databasePath": "d",
               "server": {"corsAllowedOrigins": [${origins.joinToString { "\"$it\"" }}]}}""",
        )

    private val frontendPortEnv = SysEnvResolver { mapOf("FRONTEND_PORT" to "13000", "NOT_A_PORT" to "13000@evil.example")[it] }

    @Test
    fun `a SYSENV placeholder inside a CORS origin is resolved at startup`() {
        val config = corsConfig("http://localhost:@SYSENV:FRONTEND_PORT", "https://console.example.com")

        val resolved = assertNotNull(loadStartupConfig(arrayOf(config), frontendPortEnv, hardenJvm = {}))

        assertEquals(listOf("http://localhost:13000", "https://console.example.com"), resolved.server.corsAllowedOrigins)
        assertTrue(resolved.sysEnvBackedGlobalEnvNames.none { it == "FRONTEND_PORT" }, "a CORS origin is not a secret")
    }

    @Test
    fun `a CORS origin referencing an unset variable refuses to start`() {
        val config = corsConfig("http://localhost:@SYSENV:HOMER_TEST_VARIABLE_THAT_IS_NEVER_SET")

        assertNull(loadStartupConfig(arrayOf(config), frontendPortEnv, hardenJvm = {}))
    }

    @Test
    fun `a CORS origin that resolves to something other than an origin refuses to start`() {
        // The variable would turn localhost into userinfo and evil.example into the allowed host.
        val config = corsConfig("http://localhost:@SYSENV:NOT_A_PORT")

        assertNull(loadStartupConfig(arrayOf(config), frontendPortEnv, hardenJvm = {}))
    }
}
