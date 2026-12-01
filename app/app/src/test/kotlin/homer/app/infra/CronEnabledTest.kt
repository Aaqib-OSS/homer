package homer.app.infra

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `cron.enabled` forms the loader accepts, and how each resolves (ADR-0037). */
class CronEnabledTest {
    private val message = "cron.enabled must be true, false or an @SYSENV:VAR reference"

    @Test
    fun `checkRaw accepts an absent value, either literal in any case, and one whole reference`() {
        // A reference is spelled as the resolver spells one: SYSENV_NAME admits lower case.
        listOf(null, "true", "false", "TRUE", "False", "@SYSENV:CRON_ENABLED", "@SYSENV:cron_enabled").forEach {
            assertNull(CronEnabled.checkRaw(it), "expected '$it' to be accepted")
        }
    }

    @Test
    fun `checkRaw rejects every other form with one message that never echoes the value`() {
        listOf("yes", "1", "on", "", "@SYSENV:", "x@SYSENV:A", "@SYSENV:A@SYSENV:B", "true ").forEach {
            assertEquals(message, CronEnabled.checkRaw(it), "raw '$it'")
        }
    }

    @Test
    fun `referencedName names the variable of exactly one whole reference and nothing else`() {
        assertEquals("CRON_ENABLED", CronEnabled.referencedName("@SYSENV:CRON_ENABLED"))
        listOf(null, "true", "false", "@SYSENV:", "@SYSENV:A@SYSENV:B", "x@SYSENV:A").forEach {
            assertNull(CronEnabled.referencedName(it), "raw '$it'")
        }
    }

    @Test
    fun `resolve normalises a literal and a resolved reference to true or false`() {
        val host = SysEnvResolver { name -> mapOf("CRON_ENABLED" to "True")[name] }

        assertEquals("true", CronEnabled.resolve("TRUE", host))
        assertEquals("false", CronEnabled.resolve("False", host))
        assertEquals("true", CronEnabled.resolve("@SYSENV:CRON_ENABLED", host))
        assertNull(CronEnabled.resolve(null, host))
    }

    @Test
    fun `resolve refuses an unset variable or a non-boolean value, naming the variable and never the value`() {
        val host = SysEnvResolver { name -> mapOf("CRON_ENABLED" to SECRET)[name] }

        val unset = assertFailsWith<IllegalStateException> { CronEnabled.resolve("@SYSENV:NEVER_SET", host) }
        assertTrue("NEVER_SET" in unset.message.orEmpty(), unset.message.orEmpty())

        val nonBoolean = assertFailsWith<IllegalStateException> { CronEnabled.resolve("@SYSENV:CRON_ENABLED", host) }
        assertTrue("CRON_ENABLED" in nonBoolean.message.orEmpty(), nonBoolean.message.orEmpty())
        assertFalse(SECRET in nonBoolean.message.orEmpty(), nonBoolean.message.orEmpty())
    }

    private companion object {
        const val SECRET = "s3cr3t-token-value"
    }
}
