package homer.app

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.HmacKeyConfig
import homer.app.models.LangfuseConfig
import homer.app.models.OpenTelemetryExport
import homer.app.models.PasswordUserConfig
import homer.app.models.RunnerConfig
import homer.app.models.Server
import homer.app.models.TokenConfig
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * A bearer token or HMAC secret shorter than 32 characters boots but warns once, naming the map key and never the
 * value or its length (ADR-0047 rule 7); a 32-character value stays silent. Stage 1 refuses nothing.
 */
class OperatorSecretStrengthWarningTest {
    private fun configWith(
        apiAuth: AuthConfig,
        runners: Map<String, RunnerConfig> = emptyMap(),
    ) = AppConfig(
        server = Server(apiAuth = apiAuth),
        agentsSearchPath = "/tmp/agents",
        workspaceRootPath = "/tmp/workspace",
        databasePath = "/tmp/homer-test.db",
        langfuse = LangfuseConfig(serverUrl = "http://localhost", publicKey = "pk", secretKey = "sk"),
        openTelemetryExport = OpenTelemetryExport.LOG,
        runners = runners,
    )

    /** The WARN lines [warnOnShortOperatorSecrets] emits for [cfg], as the operator would read them. */
    private fun warningsFor(cfg: AppConfig): List<String> {
        val log = LoggerFactory.getLogger("homer.app.Application") as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        log.addAppender(appender)
        try {
            warnOnShortOperatorSecrets(cfg, log)
        } finally {
            log.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    @Test
    fun `a short bearer token warns once, naming the key, without the value or its length`() {
        val value = "tiny"
        val warnings =
            warningsFor(
                configWith(AuthConfig.Bearer(tokens = mapOf("ops" to TokenConfig(token = value)))),
            )

        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().contains("ops"), warnings.toString())
        assertTrue(warnings.single().contains("32"), warnings.toString())
        assertTrue(warnings.none { it.contains(value) }, warnings.toString())
        assertTrue(warnings.none { Regex("\\b${value.length}\\b").containsMatchIn(it) }, warnings.toString())
    }

    @Test
    fun `a short HMAC secret warns once, naming the key, without the value or its length`() {
        val value = "tiny"
        val warnings =
            warningsFor(
                configWith(AuthConfig.Hmac(keys = mapOf("hook" to HmacKeyConfig(secret = value)))),
            )

        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().contains("hook"), warnings.toString())
        assertTrue(warnings.none { it.contains(value) }, warnings.toString())
        assertTrue(warnings.none { Regex("\\b${value.length}\\b").containsMatchIn(it) }, warnings.toString())
    }

    @Test
    fun `a short entry inside a Combined scheme is warned about`() {
        val warnings =
            warningsFor(
                configWith(
                    AuthConfig.Combined(
                        schemes =
                            listOf(
                                AuthConfig.Bearer(tokens = mapOf("ops" to TokenConfig(token = "tiny"))),
                                AuthConfig.Hmac(keys = mapOf("hook" to HmacKeyConfig(secret = "tiny"))),
                            ),
                    ),
                ),
            )

        assertEquals(2, warnings.size, warnings.toString())
        assertTrue(warnings.any { it.contains("ops") }, warnings.toString())
        assertTrue(warnings.any { it.contains("hook") }, warnings.toString())
    }

    @Test
    fun `only the short entry of a mixed map warns`() {
        val warnings =
            warningsFor(
                configWith(
                    AuthConfig.Bearer(
                        tokens =
                            mapOf(
                                "short" to TokenConfig(token = "tiny"),
                                "long" to TokenConfig(token = "a".repeat(32)),
                            ),
                    ),
                ),
            )

        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().contains("short"), warnings.toString())
    }

    @Test
    fun `32-character values warn nothing`() {
        val warnings =
            warningsFor(
                configWith(
                    AuthConfig.Combined(
                        schemes =
                            listOf(
                                AuthConfig.Bearer(tokens = mapOf("ops" to TokenConfig(token = "a".repeat(32)))),
                                AuthConfig.Hmac(keys = mapOf("hook" to HmacKeyConfig(secret = "b".repeat(32)))),
                            ),
                    ),
                ),
            )

        assertTrue(warnings.isEmpty(), warnings.toString())
    }

    @Test
    fun `session secrets and runner tokens are not re-warned here`() {
        val warnings =
            warningsFor(
                configWith(
                    apiAuth =
                        AuthConfig.Password(
                            users = mapOf("admin" to PasswordUserConfig(passwordHash = "hash")),
                            sessionSecret = "short-session-secret",
                            cookieSecure = false,
                        ),
                    runners = mapOf("workers" to RunnerConfig.External(token = "short-runner-token")),
                ),
            )

        assertTrue(warnings.isEmpty(), warnings.toString())
    }
}
