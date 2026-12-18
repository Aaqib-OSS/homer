package homer.app

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.exceptions.ConfigurationException
import homer.app.infra.SysEnvResolver
import homer.app.models.Action
import homer.app.models.AppConfig
import homer.app.models.AuthConfig
import homer.app.models.ExtraUploadSpec
import homer.app.models.Grant
import homer.app.models.HmacKeyConfig
import homer.app.models.LangfuseConfig
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import homer.app.models.OpenTelemetryExport
import homer.app.models.PasswordUserConfig
import homer.app.models.RunnerConfig
import homer.app.models.Server
import homer.app.models.TokenConfig
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * Every config a `validate*` refuses must still be refused through the real startup path (`configureServer`),
 * so deleting a call from `validateStartupConfig` fails a test (ADR-0047 rule 8). Inline fixture secrets are
 * never echoed into an assertion message (ADR-0047 rule 7).
 */
@ExtendWith(ResetDrainingExtension::class)
class StartupValidationWiringTest {
    @TempDir
    lateinit var agentsDir: File

    @TempDir
    lateinit var workspaceDir: File

    private fun config(
        apiAuth: AuthConfig? = AuthConfig.Unsecured,
        corsAllowedOrigins: List<String> = emptyList(),
        runners: Map<String, RunnerConfig> = emptyMap(),
        langfuse: LangfuseConfig = LangfuseConfig(serverUrl = "http://localhost:9", publicKey = "pk-test", secretKey = "sk-test"),
        openTelemetryExport: OpenTelemetryExport = OpenTelemetryExport.LOG,
    ) = AppConfig(
        server = Server(apiAuth = apiAuth, corsAllowedOrigins = corsAllowedOrigins),
        agentsSearchPath = agentsDir.absolutePath,
        workspaceRootPath = workspaceDir.absolutePath,
        databasePath = File(workspaceDir, "homer.db").absolutePath,
        langfuse = langfuse,
        openTelemetryExport = openTelemetryExport,
        runners = runners,
    )

    /** A combined bearer + HMAC config whose keys are timestamp-bound, so only the strength check can warn. */
    private fun operatorSecretsConfig(
        bearerToken: String,
        hmacSecret: String,
    ) = config(
        apiAuth =
            AuthConfig.Combined(
                schemes =
                    listOf(
                        AuthConfig.Bearer(tokens = mapOf("ops" to TokenConfig(token = bearerToken, role = "admin"))),
                        AuthConfig.Hmac(
                            keys =
                                mapOf(
                                    "hook" to
                                        HmacKeyConfig(
                                            secret = hmacSecret,
                                            role = "admin",
                                            payloadTemplate = "{{timestamp}}.{{method}}.{{path}}.{{body}}",
                                            timestampHeader = "X-Homer-Timestamp",
                                        ),
                                ),
                        ),
                    ),
            ),
    )

    /** Boots [cfg] through the real startup path and returns the refusal the boot threw. */
    private inline fun <reified T : Throwable> assertBootRefused(cfg: AppConfig): T =
        assertThrows<T> {
            testApplication {
                application { configureServer(cfg) }
                startApplication()
            }
        }

    @Test
    fun `a legacy endpoints principal is refused at startup`() {
        val cfg =
            config(
                apiAuth =
                    AuthConfig.Bearer(
                        tokens = mapOf("old" to TokenConfig(token = "legacy-fixture-token", endpoints = listOf("*"))),
                    ),
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("grants"), "got: ${ex.message}")
    }

    @Test
    fun `an omitted apiAuth is refused at startup`() {
        val ex = assertBootRefused<ConfigurationException>(config(apiAuth = null))
        assertTrue(ex.message!!.contains("!<unsecured>"), "got: ${ex.message}")
    }

    @Test
    fun `a runner domain token equal to an apiAuth credential is refused at startup`() {
        val shared = "shared-credential-fixture-0123456789"
        val cfg =
            config(
                apiAuth = AuthConfig.Bearer(tokens = mapOf("ops" to TokenConfig(token = shared, role = "admin"))),
                runners = mapOf("workers" to RunnerConfig.External(token = shared)),
            )
        val ex = assertBootRefused<IllegalStateException>(cfg)
        assertTrue(ex.message!!.contains("runner 'workers'"), "got: ${ex.message}")
        assertEquals(false, ex.message!!.contains(shared), "the credential value must not be echoed")
    }

    @Test
    fun `a too-short runner domain token is refused at startup (CWE-331)`() {
        val cfg =
            config(
                apiAuth = AuthConfig.Bearer(tokens = mapOf("ops" to TokenConfig(token = "ops-fixture-token", role = "admin"))),
                runners = mapOf("workers" to RunnerConfig.External(token = "short-runner-token")),
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("runner 'workers'"), "got: ${ex.message}")
    }

    @Test
    fun `cookie auth without pinned CORS origins is refused at startup`() {
        val cfg =
            config(
                apiAuth =
                    AuthConfig.Password(
                        users = mapOf("alice" to PasswordUserConfig(passwordHash = "bcrypt-hash-fixture", role = "admin")),
                        sessionSecret = "session-secret-fixture-0123456789abcdef",
                    ),
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("corsAllowedOrigins"), "got: ${ex.message}")
    }

    @Test
    fun `an HMAC key whose signature is replayable across agents is refused at startup`() {
        val cfg =
            config(
                apiAuth =
                    AuthConfig.Hmac(
                        keys = mapOf("hook" to HmacKeyConfig(secret = "hmac-secret-fixture", role = "admin")),
                    ),
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("{{path}}"), "got: ${ex.message}")
    }

    @Test
    fun `a too-short session signing secret is refused at startup`() {
        val cfg =
            config(
                apiAuth =
                    AuthConfig.Password(
                        users = mapOf("alice" to PasswordUserConfig(passwordHash = "bcrypt-hash-fixture", role = "admin")),
                        sessionSecret = "short-secret",
                    ),
                corsAllowedOrigins = listOf("http://console.example.com"),
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("at least 32 characters"), "got: ${ex.message}")
    }

    @Test
    fun `a plaintext non-loopback Langfuse URL is refused at startup`() {
        val cfg =
            config(
                langfuse = LangfuseConfig(serverUrl = "http://langfuse.example.com", publicKey = "pk-test", secretKey = "sk-test"),
                openTelemetryExport = OpenTelemetryExport.LANGFUSE,
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("https://"), "got: ${ex.message}")
    }

    @Test
    fun `a runner extraUploads entry with an unreadable local path is refused at startup`() {
        val cfg =
            config(
                runners =
                    mapOf(
                        "workers" to
                            RunnerConfig.External(
                                token = "workers-fixture-token-0123456789",
                                // The local path is checked only at the wiring point: the shape
                                // rules run in the model's init, the filesystem check does not.
                                extraUploads = listOf(ExtraUploadSpec(local = "/nonexistent/homer/extra", remote = "inputs")),
                            ),
                    ),
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("extraUploads"), "got: ${ex.message}")
        assertTrue(ex.message!!.contains("runner 'workers'"), "got: ${ex.message}")
    }

    @Test
    fun `an HMAC key with no replay window warns at startup but still boots`() {
        val appLogger = LoggerFactory.getLogger("homer.app.Application") as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        appLogger.addAppender(appender)
        try {
            val cfg =
                config(
                    apiAuth =
                        AuthConfig.Hmac(
                            keys =
                                mapOf(
                                    "hook" to
                                        HmacKeyConfig(
                                            secret = "hmac-secret-fixture",
                                            payloadTemplate = "{{method}}.{{path}}.{{body}}",
                                            grants = listOf(Grant(agents = listOf("webhook"), actions = listOf(Action.RUN))),
                                        ),
                                ),
                        ),
                )
            testApplication {
                application { configureServer(cfg) }
                startApplication()
            }

            val warnings =
                appender.list
                    .filter { it.level == Level.WARN }
                    .map { it.formattedMessage }
            assertTrue(
                warnings.any { it.contains("has no timestampHeader") },
                "the non-fatal replay-window warning must still be emitted; got $warnings",
            )
        } finally {
            appLogger.detachAppender(appender)
        }
    }

    @Test
    fun `a short bearer token and HMAC secret warn at startup but still boot`() {
        val bearerValue = "short-bearer"
        val hmacValue = "short-hmac"
        val appLogger = LoggerFactory.getLogger("homer.app.Application") as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        appLogger.addAppender(appender)
        try {
            testApplication {
                application { configureServer(operatorSecretsConfig(bearerValue, hmacValue)) }
                startApplication()
            }

            val warnings =
                appender.list
                    .filter { it.level == Level.WARN }
                    .map { it.formattedMessage }
            assertTrue(warnings.any { it.contains("ops") && it.contains("32") }, "got $warnings")
            assertTrue(warnings.any { it.contains("hook") && it.contains("32") }, "got $warnings")
            assertTrue(
                warnings.none { it.contains(bearerValue) || it.contains(hmacValue) },
                "a secret value must never be logged; got $warnings",
            )
        } finally {
            appLogger.detachAppender(appender)
        }
    }

    @Test
    fun `32-character bearer token and HMAC secret boot without a strength warning`() {
        val appLogger = LoggerFactory.getLogger("homer.app.Application") as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        appLogger.addAppender(appender)
        try {
            testApplication {
                application { configureServer(operatorSecretsConfig("a".repeat(32), "b".repeat(32))) }
                startApplication()
            }

            val warnings =
                appender.list
                    .filter { it.level == Level.WARN }
                    .map { it.formattedMessage }
            assertTrue(warnings.none { it.contains("ops") || it.contains("hook") }, "got $warnings")
        } finally {
            appLogger.detachAppender(appender)
        }
    }

    @TempDir
    lateinit var configDir: File

    /**
     * Boots a config file whose bearer token and HMAC secret are `@SYSENV`-backed through the real startup
     * path (`loadStartupConfig`'s resolution, then `configureServer`), returning the captured WARN messages.
     * The placeholder is itself under the threshold, so a check on the raw config would warn on every env-backed secret.
     */
    private fun sysEnvSecretWarnings(
        bearerEnvValue: String,
        hmacEnvValue: String,
    ): List<String> {
        val configFile = File(configDir, "config.json")
        configFile.writeText(
            """
            {
              "agentsSearchPath": "${agentsDir.absolutePath}",
              "workspaceRootPath": "${workspaceDir.absolutePath}",
              "databasePath": "${File(workspaceDir, "homer.db").absolutePath}",
              "server": {
                "apiAuth": {
                  "type": "combined",
                  "schemes": [
                    {"type": "bearer", "tokens": {"ops": {"token": "@SYSENV:HOMER_TEST_OPS_TOKEN", "role": "admin"}}},
                    {"type": "hmac", "keys": {"hook": {"secret": "@SYSENV:HOMER_TEST_HMAC_SECRET", "role": "admin",
                      "payloadTemplate": "{{timestamp}}.{{method}}.{{path}}.{{body}}", "timestampHeader": "X-Homer-Timestamp"}}}
                  ]
                }
              }
            }
            """.trimIndent(),
        )
        val configPath = configFile.absolutePath
        val resolver =
            SysEnvResolver { name ->
                when (name) {
                    "HOMER_TEST_OPS_TOKEN" -> bearerEnvValue
                    "HOMER_TEST_HMAC_SECRET" -> hmacEnvValue
                    else -> null
                }
            }
        val resolved = assertNotNull(loadStartupConfig(arrayOf(configPath), resolver, hardenJvm = {}))
        val appLogger = LoggerFactory.getLogger("homer.app.Application") as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        appLogger.addAppender(appender)
        try {
            testApplication {
                application { configureServer(resolved) }
                startApplication()
            }
            return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        } finally {
            appLogger.detachAppender(appender)
        }
    }

    @Test
    fun `a short SYSENV-resolved operator secret warns through the real startup path`() {
        val bearerValue = "short-bearer"
        val hmacValue = "short-hmac"

        val warnings = sysEnvSecretWarnings(bearerValue, hmacValue)

        assertTrue(warnings.any { it.contains("ops") && it.contains("32") }, "got $warnings")
        assertTrue(warnings.any { it.contains("hook") && it.contains("32") }, "got $warnings")
        assertTrue(
            warnings.none { it.contains(bearerValue) || it.contains(hmacValue) },
            "a secret value must never be logged; got $warnings",
        )
    }

    @Test
    fun `a 32-character SYSENV-resolved operator secret does not warn`() {
        val warnings = sysEnvSecretWarnings("c".repeat(32), "d".repeat(32))

        assertTrue(warnings.none { it.contains("ops") || it.contains("hook") }, "got $warnings")
    }

    @Test
    fun `a valid config still boots and serves`() =
        testApplication {
            application { configureServer(config()) }

            assertEquals(HttpStatusCode.OK, client.get("/api/v1/agents").status)
        }

    private fun oidc(
        cookieName: String,
        sessionSecret: String = "oidc-session-secret-fixture-0123456789",
    ) = AuthConfig.Oidc(
        issuer = "http://localhost:1",
        clientId = "homer-client",
        clientSecret = "oidc-client-secret-fixture",
        redirectUri = "http://localhost/api/v1/auth/oidc/callback",
        access = OidcAccessRule("groups", listOf("member")),
        mappings = listOf(OidcMapping("groups", "member", role = "admin")),
        sessionSecret = sessionSecret,
        cookieName = cookieName,
        cookieSecure = false,
    )

    private fun password(cookieName: String) =
        AuthConfig.Password(
            users = mapOf("alice" to PasswordUserConfig(passwordHash = "bcrypt-hash-fixture", role = "admin")),
            sessionSecret = "session-secret-fixture-0123456789abcdef",
            cookieName = cookieName,
            cookieSecure = false,
        )

    @Test
    fun `oidc and password sharing a session cookie name are refused at startup`() {
        val cfg =
            config(
                apiAuth = AuthConfig.Combined(schemes = listOf(password("shared_session"), oidc("shared_session"))),
                corsAllowedOrigins = listOf("http://console.example.com"),
            )
        val ex = assertBootRefused<ConfigurationException>(cfg)
        assertTrue(ex.message!!.contains("AuthConfig.Oidc.cookieName"), "got: ${ex.message}")
        assertTrue(ex.message!!.contains("AuthConfig.Password.cookieName"), "got: ${ex.message}")
    }

    @Test
    fun `oidc and password with different cookie names pass startup validation`() {
        validateOidcCookieName(
            config(
                apiAuth = AuthConfig.Combined(schemes = listOf(password("homer_session"), oidc("homer_oidc_session"))),
            ),
        )
    }

    @Test
    fun `oidc without a password scheme passes startup validation`() {
        validateOidcCookieName(config(apiAuth = oidc("homer_oidc_session")))
    }
}
