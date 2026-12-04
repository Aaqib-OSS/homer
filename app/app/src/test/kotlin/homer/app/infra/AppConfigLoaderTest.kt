package homer.app.infra

import homer.app.exceptions.ConfigurationException
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The loader both the server and `agentdebug` call: the cap, the extension check, strict decoding, resolution. */
class AppConfigLoaderTest {
    @TempDir
    lateinit var dir: File

    private val hostEnv = SysEnvResolver { mapOf("HOST_TOKEN" to "host-secret")[it] }

    private fun file(
        name: String,
        content: String,
    ): String = File(dir, name).apply { writeText(content) }.absolutePath

    /** Every message along the cause chain: a substituted override value can leak through a cause's text too. */
    private fun Throwable.messagesInChain(): Sequence<String> = generateSequence(this) { it.cause }.mapNotNull { it.message }

    /** A JSON config padded to [size] bytes with a `globalEnv` value; returns its path and the pad length. */
    private fun paddedConfig(
        name: String,
        size: Int,
    ): Pair<String, Int> {
        val head = "{\"agentsSearchPath\":\"a\",\"workspaceRootPath\":\"w\",\"databasePath\":\"d\",\"globalEnv\":{\"PAD\":\""
        val tail = "\"}}"
        val pad = "x".repeat(size - head.length - tail.length)
        val content = head + pad + tail
        assertEquals(size, content.toByteArray().size)
        return file(name, content) to pad.length
    }

    @Test
    fun `a config of exactly the 1 MiB cap loads`() {
        val (path, padLength) = paddedConfig("at-cap.json", 1024 * 1024)

        val config = loadAppConfigFile(path)

        assertEquals(padLength, config.globalEnv.getValue("PAD").length)
    }

    @Test
    fun `a config one byte over the 1 MiB cap is refused, naming the file and the cap but not the content`() {
        val (path, _) = paddedConfig("over-cap.json", 1024 * 1024 + 1)

        val error = assertFailsWith<ConfigurationException> { loadAppConfigFile(path) }
        val message = assertNotNull(error.message)

        assertTrue(path in message, message)
        assertTrue("cap is ${1024 * 1024}" in message, message)
        assertTrue("xxx" !in message, message)
    }

    @Test
    fun `a missing config file is refused naming the path`() {
        val missing = File(dir, "absent.json").absolutePath

        val error = assertFailsWith<ConfigurationException> { loadAppConfigFile(missing) }

        assertEquals("Configuration error: Configuration file not found: $missing", error.message)
    }

    @Test
    fun `only yaml and json extensions load, every other extension is refused`() {
        val json = "{\"agentsSearchPath\":\"a\",\"workspaceRootPath\":\"w\",\"databasePath\":\"d\"}"
        val yaml = "agentsSearchPath: a\nworkspaceRootPath: w\ndatabasePath: d\n"
        assertEquals("a", loadAppConfigFile(file("config.json", json)).agentsSearchPath)
        assertEquals("a", loadAppConfigFile(file("config.yaml", yaml)).agentsSearchPath)

        listOf("config.yml", "config.txt", "config").forEach { name ->
            val error = assertFailsWith<ConfigurationException> { loadAppConfigFile(file(name, json)) }
            val message = assertNotNull(error.message)
            assertTrue("extension '${File(name).extension}'" in message, message)
            assertTrue(".yaml" in message && ".json" in message, message)
        }
    }

    @Test
    fun `an unknown key is refused in both json and yaml`() {
        val json = "{\"agentsSearchPath\":\"a\",\"workspaceRootPath\":\"w\",\"databasePath\":\"d\",\"unknownKey\":1}"

        val fromJson = assertFailsWith<SerializationException> { loadAppConfigFile(file("unknown.json", json)) }
        val fromYaml =
            assertFailsWith<SerializationException> {
                loadAppConfigFile(file("unknown.yaml", "agentsSearchPath: a\nworkspaceRootPath: w\ndatabasePath: d\nunknownKey: 1\n"))
            }

        assertTrue("unknownKey" in assertNotNull(fromJson.message), fromJson.message.orEmpty())
        assertTrue("unknownKey" in assertNotNull(fromYaml.message), fromYaml.message.orEmpty())
    }

    @Test
    fun `a malformed config throws instead of loading with empty secret name sets`() {
        val path = file("malformed.yaml", "globalEnv: [unclosed")

        assertFailsWith<SerializationException> { loadAppConfigFile(path) }
    }

    @Test
    fun `the secret names come from the raw globalEnv, before resolution`() {
        val path =
            file(
                "config.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"globalEnv":{"HOST":"Bearer @SYSENV:HOST_TOKEN","PLAIN":"literal"}}""",
            )

        val config = loadAppConfigFile(path, sysEnvResolver = hostEnv)

        assertEquals("Bearer host-secret", config.globalEnv["HOST"])
        assertEquals(setOf("HOST", "HOST_TOKEN"), config.sysEnvBackedGlobalEnvNames)
        assertEquals(setOf("HOST_TOKEN"), config.globalEnvSysEnvNames)
    }

    @Test
    fun `an --env override resolves the placeholder and still records the raw names`() {
        val path =
            file(
                "overridden.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"globalEnv":{"TOKEN":"@SYSENV:REPO_TOKEN"}}""",
            )

        val config = loadAppConfigFile(path, sysEnvOverrides = mapOf("REPO_TOKEN" to "s3cr3t-value"))

        assertEquals("s3cr3t-value", config.globalEnv["TOKEN"])
        assertEquals(setOf("TOKEN", "REPO_TOKEN"), config.sysEnvBackedGlobalEnvNames)
        assertEquals(setOf("REPO_TOKEN"), config.globalEnvSysEnvNames)
    }

    @Test
    fun `an override that breaks the decode fails without echoing its value`() {
        val path =
            file(
                "broken.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"globalEnv":{"TOKEN":"@SYSENV:REPO_TOKEN"}}""",
            )
        val value = "leaked\"s3cr3t"

        val error = assertFailsWith<ConfigurationException> { loadAppConfigFile(path, sysEnvOverrides = mapOf("REPO_TOKEN" to value)) }

        assertTrue("REPO_TOKEN" in assertNotNull(error.message), error.message)
        assertTrue(error.messagesInChain().none { value in it }, "the override value must not appear in any message")
    }

    @Test
    fun `llmPrice sessionSpend headers resolve their @SYSENV placeholders through the loader`() {
        val path =
            file(
                "llm-price.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"llmPrice":{"sessionSpend":{"url":"https://h/{sessionId}",""" +
                    """"headers":{"Authorization":"Bearer @SYSENV:HOST_TOKEN"},"costPath":"$.spend"}}}""",
            )

        val config = loadAppConfigFile(path, sysEnvResolver = hostEnv)
        val headers = config.llmPrice?.sessionSpend?.headers

        assertEquals("Bearer host-secret", headers?.getValue("Authorization"))
    }

    @Test
    fun `a placeholder no --env override supplies survives the rewrite and resolves from the host env`() {
        val path =
            file(
                "partial.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"globalEnv":{"TOKEN":"@SYSENV:HOST_TOKEN"}}""",
            )

        val config = loadAppConfigFile(path, sysEnvOverrides = mapOf("OTHER_NAME" to "other-value"), sysEnvResolver = hostEnv)

        assertEquals("host-secret", config.globalEnv["TOKEN"])
        assertEquals(setOf("TOKEN", "HOST_TOKEN"), config.sysEnvBackedGlobalEnvNames)
    }

    @Test
    fun `an --env override for a name the config never references leaves the load unchanged`() {
        val path =
            file(
                "unrelated.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"globalEnv":{"TOKEN":"@SYSENV:HOST_TOKEN"}}""",
            )

        val config = loadAppConfigFile(path, sysEnvOverrides = mapOf("UNRELATED" to "unrelated-value"), sysEnvResolver = hostEnv)

        assertEquals("host-secret", config.globalEnv["TOKEN"])
        assertEquals(setOf("TOKEN", "HOST_TOKEN"), config.sysEnvBackedGlobalEnvNames)
        assertEquals(setOf("HOST_TOKEN"), config.globalEnvSysEnvNames)
    }

    @Test
    fun `a placeholder kept by the rewrite and unset in the host env fails the load`() {
        val path =
            file(
                "unset.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"globalEnv":{"TOKEN":"@SYSENV:MISSING"}}""",
            )
        val unsetHost = SysEnvResolver { null }

        val error =
            assertFailsWith<IllegalStateException> {
                loadAppConfigFile(path, sysEnvOverrides = mapOf("OTHER_NAME" to "v"), sysEnvResolver = unsetHost)
            }

        assertTrue("MISSING" in assertNotNull(error.message), error.message)
    }

    @Test
    fun `beforeResolve runs once on the decoded config, before any host variable is read`() {
        val events = mutableListOf<String>()
        val path =
            file(
                "hook.json",
                """{"agentsSearchPath":"a","workspaceRootPath":"w","databasePath":"d",""" +
                    """"globalEnv":{"X":"@SYSENV:HOST_TOKEN"}}""",
            )

        val config =
            loadAppConfigFile(
                path,
                sysEnvResolver =
                    SysEnvResolver { name ->
                        events.add("read $name")
                        "host-secret"
                    },
                beforeResolve = { decoded ->
                    events.add("hook")
                    decoded.copy(agentsSearchPath = "stamped")
                },
            )

        assertEquals("stamped", config.agentsSearchPath)
        assertEquals(listOf("hook", "read HOST_TOKEN"), events)
    }
}
