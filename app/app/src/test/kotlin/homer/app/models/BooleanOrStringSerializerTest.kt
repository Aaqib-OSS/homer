package homer.app.models

import com.charleskorn.kaml.Yaml
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The boolean-or-string decode behind `cron.enabled`, in both syntaxes (ADR-0037). */
class BooleanOrStringSerializerTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `a boolean and a string both decode to their text form`() {
        assertEquals("true", enabledFromJson("true"))
        assertEquals("false", enabledFromJson("false"))
        assertEquals("true", enabledFromJson("\"true\""))
        assertEquals("@SYSENV:CRON_ENABLED", enabledFromJson("\"@SYSENV:CRON_ENABLED\""))
        assertEquals("false", enabledFromYaml("false"))
        assertEquals("@SYSENV:CRON_ENABLED", enabledFromYaml("\"@SYSENV:CRON_ENABLED\""))
    }

    @Test
    fun `an absent or null value stays unset in both syntaxes`() {
        assertNull(enabledFromJson("null"))
        assertNull(enabledFromYaml("null"))
    }

    @Test
    fun `a structured value is refused in both syntaxes`() {
        listOf("{}", "[]").forEach { raw ->
            assertFailsWith<SerializationException>("JSON $raw") { enabledFromJson(raw) }
        }
        assertFailsWith<SerializationException>("YAML map") { enabledFromYaml("{a: b}") }
    }

    private fun enabledFromJson(raw: String): String? =
        json.decodeFromString<CronConfig>("""{"expression": "* * * * *", "enabled": $raw}""").enabled

    private fun enabledFromYaml(raw: String): String? =
        Yaml.default.decodeFromString(CronConfig.serializer(), "expression: \"* * * * *\"\nenabled: $raw\n").enabled
}
