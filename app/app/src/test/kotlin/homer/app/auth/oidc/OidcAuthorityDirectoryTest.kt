package homer.app.auth.oidc

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.models.Action
import homer.app.models.Grant
import homer.app.models.OidcAccessRule
import homer.app.models.OidcMapping
import homer.app.models.OidcSettings
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.OidcAuthorityRepository
import homer.app.services.persistence.OidcPrincipalAuthority
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.jdbc.insert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

class OidcAuthorityDirectoryTest {
    private lateinit var db: DatabaseService
    private lateinit var dbPath: String
    private lateinit var repo: OidcAuthorityRepository

    @BeforeEach
    fun setup(
        @TempDir dir: Path,
    ) {
        dbPath = dir.resolve("oidc.db").toString()
        db = DatabaseService(dbPath, LoggerFactory.getLogger("t"), Dispatchers.Unconfined)
        db.migrate()
        repo = OidcAuthorityRepository(db)
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this
    }

    private class LogCapture : AutoCloseable {
        private val appender = ListAppender<ILoggingEvent>().apply { start() }
        private val root = LoggerFactory.getLogger(LogbackLogger.ROOT_LOGGER_NAME) as LogbackLogger

        init {
            root.addAppender(appender)
        }

        val messages: List<String>
            get() =
                synchronized(appender) {
                    appender.list
                        .filter { it.loggerName.startsWith("homer") }
                        .map { "${it.formattedMessage} ${it.throwableProxy?.message.orEmpty()}" }
                }

        override fun close() {
            root.detachAppender(appender)
            appender.stop()
        }
    }

    private fun settings(
        access: OidcAccessRule = OidcAccessRule("groups", listOf("member")),
        mappings: List<OidcMapping> =
            listOf(
                OidcMapping(
                    "groups",
                    "member",
                    grants = listOf(Grant(listOf("alpha"), listOf(Action.READ))),
                ),
            ),
        sessionMaxAgeMin: Int = 60,
    ): OidcSettings =
        OidcSettings(
            issuer = "https://idp.example.com",
            clientId = "homer-client",
            clientSecret = "client-secret-value",
            redirectUri = "https://homer.example.com/api/v1/auth/oidc/callback",
            access = access,
            mappings = mappings,
            sessionSecret = "s".repeat(40),
            sessionMaxAgeMin = sessionMaxAgeMin,
        )

    private fun memberClaims() = mapOf("groups" to setOf("member"))

    private fun directory(
        settings: OidcSettings?,
        clock: Clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
    ): OidcAuthorityDirectory = OidcAuthorityDirectory({ settings }, clock, repo)

    private suspend fun insertRow(
        principal: String,
        claimValues: String,
        confirmedAt: Long,
    ) {
        db.query {
            OidcPrincipalAuthority.insert {
                it[OidcPrincipalAuthority.principal] = principal
                it[OidcPrincipalAuthority.claimValues] = claimValues
                it[OidcPrincipalAuthority.confirmedAt] = confirmedAt
            }
        }
    }

    private fun seedCapacityRows(
        count: Int,
        confirmedAt: Long,
    ) {
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
            c.createStatement().use { st ->
                st.execute(
                    "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < $count) " +
                        "INSERT INTO oidc_principal_authority (principal, claim_values, confirmed_at) " +
                        "SELECT 'user-' || i, '{\"groups\":[\"member\"]}', $confirmedAt FROM n",
                )
            }
        }
    }

    @Test
    fun `confirm grantsFor and remove manage one principal entry`() =
        runTest {
            val directory = directory(settings())
            assertTrue(directory.confirm("alice", memberClaims()))
            val held = assertNotNull(directory.grantsFor("alice"))
            assertFalse(held.admin)
            assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), held.grants)
            directory.remove("alice")
            assertNull(directory.grantsFor("alice"))
        }

    @Test
    fun `remove deletes the row so a restart does not restore the grant`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val directory = directory(settings(), clock)
            assertTrue(directory.confirm("alice", memberClaims()))
            directory.remove("alice")
            assertTrue(repo.loadConfirmedSince(0).isEmpty())
            val restarted = directory(settings(), clock)
            restarted.load()
            assertNull(restarted.grantsFor("alice"))
        }

    @Test
    fun `a mapping uses the current settings on each read`() =
        runTest {
            var current = settings()
            val directory = OidcAuthorityDirectory({ current }, MutableClock(Instant.parse("2026-01-01T00:00:00Z")), repo)
            assertTrue(directory.confirm("alice", memberClaims()))
            assertFalse(assertNotNull(directory.grantsFor("alice")).admin)
            current =
                settings(
                    mappings = listOf(OidcMapping("groups", "member", role = "admin")),
                )
            assertTrue(assertNotNull(directory.grantsFor("alice")).admin)
        }

    @Test
    fun `a lapsed entry counts as absent`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val directory = directory(settings(sessionMaxAgeMin = 10), clock)
            assertTrue(directory.confirm("alice", memberClaims()))
            clock.now = clock.now.plus(Duration.ofMinutes(10))
            assertNull(directory.grantsFor("alice"))
        }

    @Test
    fun `authority survives a restart`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val settings = settings()
            val first = directory(settings, clock)
            assertTrue(first.confirm("alice", memberClaims()))

            val restarted = OidcAuthorityDirectory({ settings }, clock, OidcAuthorityRepository(db))
            restarted.load()
            val held = assertNotNull(restarted.grantsFor("alice"))
            assertEquals(listOf(Grant(listOf("alpha"), listOf(Action.READ))), held.grants)
        }

    @Test
    fun `lapsed row grants nothing after restart`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val settings = settings(sessionMaxAgeMin = 10)
            val first = directory(settings, clock)
            assertTrue(first.confirm("alice", memberClaims()))
            clock.now = clock.now.plus(Duration.ofMinutes(10))

            val restarted = OidcAuthorityDirectory({ settings }, clock, repo)
            restarted.load()
            assertNull(restarted.grantsFor("alice"))
        }

    @Test
    fun `malformed row is skipped`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val now = clock.millis()
            insertRow("bad-json", "{not json secret-claim-canary", now)
            insertRow("wrong-shape", "{\"groups\":\"wrong-shape-canary\"}", now)
            insertRow("good", "{\"groups\":[\"member\"]}", now)

            val directory = directory(settings(), clock)
            LogCapture().use { logs ->
                directory.load()
                assertNull(directory.grantsFor("bad-json"))
                assertNull(directory.grantsFor("wrong-shape"))
                assertNotNull(directory.grantsFor("good"), "the good row still loads")
                val warns = logs.messages.filter { it.contains("malformed") }
                assertTrue(warns.any { it.contains("bad-json") })
                assertTrue(warns.any { it.contains("wrong-shape") })
                assertFalse(warns.any { it.contains("secret-claim-canary") || it.contains("wrong-shape-canary") })
            }
        }

    @Test
    fun `future or non-positive confirmed_at counts as lapsed`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val now = clock.millis()
            insertRow("future", "{\"groups\":[\"member\"]}", now + 60_000)
            insertRow("epoch-zero", "{\"groups\":[\"member\"]}", 0)
            insertRow("negative", "{\"groups\":[\"member\"]}", -1)

            val directory = directory(settings(), clock)
            LogCapture().use { logs ->
                directory.load()
                assertNull(directory.grantsFor("future"))
                assertNull(directory.grantsFor("epoch-zero"))
                assertNull(directory.grantsFor("negative"))
                assertTrue(logs.messages.any { it.contains("future") })
            }
        }

    @Test
    fun `capacity refuses a new principal and a lapsed entry frees a slot`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val directory = directory(settings(sessionMaxAgeMin = 10), clock)
            seedCapacityRows(MAX_OIDC_PRINCIPALS, clock.millis())
            directory.load()

            assertFalse(directory.confirm("one-too-many", memberClaims()))
            assertNull(directory.grantsFor("one-too-many"))
            assertFalse(repo.loadConfirmedSince(0).containsKey("one-too-many"))
            assertEquals(MAX_OIDC_PRINCIPALS, repo.loadConfirmedSince(0).size)

            clock.now = clock.now.plus(Duration.ofMinutes(5))
            assertTrue(directory.confirm("user-1", memberClaims()), "an existing principal still confirms at capacity")
            assertEquals(clock.millis(), repo.loadConfirmedSince(0).getValue("user-1").second)

            clock.now = clock.now.plus(Duration.ofMinutes(11))
            assertTrue(directory.confirm("after-lapse", memberClaims()))
        }

    @Test
    fun `load warns and ignores rows past capacity`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            seedCapacityRows(MAX_OIDC_PRINCIPALS + 1, clock.millis())
            val directory = directory(settings(), clock)
            LogCapture().use { logs ->
                directory.load()
                assertNotNull(directory.grantsFor("user-1"))
                assertNull(directory.grantsFor("user-${MAX_OIDC_PRINCIPALS + 1}"))
                assertTrue(logs.messages.any { it.contains("full") && it.contains("user-${MAX_OIDC_PRINCIPALS + 1}") })
            }
        }

    @Test
    fun `null settings grant nothing and refuse confirmation`() =
        runTest {
            val directory = directory(null)
            assertFalse(directory.confirm("alice", memberClaims()))
            assertNull(directory.grantsFor("alice"))
        }

    @Test
    fun `not-allowed and no-mapping entries grant nothing`() =
        runTest {
            val directory = directory(settings())
            assertTrue(directory.confirm("outsider", mapOf("groups" to setOf("other"))))
            assertNull(directory.grantsFor("outsider"))
            val unmappedDirectory =
                OidcAuthorityDirectory(
                    { settings(mappings = listOf(OidcMapping("groups", "staff", role = "admin"))) },
                    MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
                    repo,
                )
            assertTrue(unmappedDirectory.confirm("unmapped", mapOf("groups" to setOf("member"))))
            assertNull(unmappedDirectory.grantsFor("unmapped"))
        }

    @Test
    fun `a valid session cookie does not create an entry`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val settings = settings()
            val directory = directory(settings, clock)
            val codec = OidcCookieCodec(settings.sessionSecret, null)
            val now = clock.instant().epochSecond
            val cookie =
                codec.seal(
                    OidcSessionPayload(
                        principal = "alice",
                        sub = "sub-1",
                        claimValues = memberClaims(),
                        refreshToken = "refresh-token-value",
                        renewAt = now + 600,
                        sessionExp = now + 3600,
                    ),
                    OidcSessionPayload.serializer(),
                    OidcCookiePurpose.SESSION,
                )
            assertIs<OidcSessionCheck.Valid>(openOidcSession(cookie, codec, clock, settings.refreshGraceSec))
            assertNull(directory.grantsFor("alice"))
            assertTrue(repo.loadConfirmedSince(0).isEmpty())
        }

    @Test
    fun `a throwing repository leaves no grant in memory`() =
        runTest {
            val broken = mockk<OidcAuthorityRepository>()
            coEvery { broken.upsert(any(), any(), any(), any(), any()) } throws IllegalStateException("disk full")
            val directory =
                OidcAuthorityDirectory(
                    { settings() },
                    MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
                    broken,
                )
            assertFalse(directory.confirm("alice", memberClaims()))
            assertNull(directory.grantsFor("alice"))
        }

    @Test
    fun `a failed revoke drops the entry, warns and reports the revocation is not durable`() =
        runTest {
            val broken = mockk<OidcAuthorityRepository>()
            coEvery { broken.upsert(any(), any(), any(), any(), any()) } returns true
            coEvery { broken.delete(any()) } throws IllegalStateException("disk fault")
            coEvery { broken.deleteConfirmedUpTo(any(), any()) } returns 0
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val directory = OidcAuthorityDirectory({ settings() }, clock, broken)
            assertTrue(directory.confirm("alice", memberClaims()))

            LogCapture().use { logs ->
                assertFalse(directory.remove("alice"), "the caller learns the revocation is not durable")
                assertNull(directory.grantsFor("alice"))
                assertTrue(logs.messages.any { it.contains("alice") && it.contains("did not persist") })
            }
        }

    @Test
    fun `a confirm whose write predates a remove is dropped by it`() =
        runTest {
            val repo = mockk<OidcAuthorityRepository>()
            coEvery { repo.upsert(any(), any(), any(), any(), any()) } returns true
            coEvery { repo.deleteConfirmedUpTo(any(), any()) } returns 0
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val directory = OidcAuthorityDirectory({ settings() }, clock, repo)
            // A confirm whose table write lands before the revoke's delete: its memory put races the
            // revoke's, and the revoke's re-check must drop it, since the row it wrote is gone.
            coEvery { repo.delete("alice") } coAnswers {
                assertTrue(directory.confirm("alice", memberClaims()))
            }
            assertTrue(directory.confirm("alice", memberClaims()))

            assertTrue(directory.remove("alice"))
            assertNull(directory.grantsFor("alice"))
        }

    @Test
    fun `a confirm whose put lands after a remove is dropped by its revocation stamp`() =
        runTest {
            val repo = mockk<OidcAuthorityRepository>()
            coEvery { repo.upsert(any(), any(), any(), any(), any()) } returns true
            coEvery { repo.delete(any()) } returns Unit
            coEvery { repo.deleteConfirmedUpTo(any(), any()) } returns 0
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val directory = OidcAuthorityDirectory({ settings() }, clock, repo)
            // The confirm's write lands, the revoke runs to completion, and only then does its memory put
            // execute: the delete took the row it wrote, so the revocation stamp must drop the late put.
            val written = CompletableDeferred<Unit>()
            val revoked = CompletableDeferred<Unit>()
            coEvery { repo.upsert("alice", any(), any(), any(), any()) } coAnswers {
                written.complete(Unit)
                revoked.await()
                true
            }
            val confirmed = async { directory.confirm("alice", memberClaims()) }

            written.await()
            assertTrue(directory.remove("alice"))
            revoked.complete(Unit)

            assertFalse(confirmed.await(), "a confirmation a revocation overtook must not re-grant the principal")
            assertNull(directory.grantsFor("alice"))
        }

    @Test
    fun `a confirm a revoke overtook deletes the row it wrote`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val repo = spyk(OidcAuthorityRepository(db))
            val directory = OidcAuthorityDirectory({ settings() }, clock, repo)
            // The confirm's table write lands after the revoke's delete: the row it wrote outlives the
            // revocation, and only the fenced confirm's own cleanup takes it back.
            val written = CompletableDeferred<Unit>()
            val revoked = CompletableDeferred<Unit>()
            coEvery { repo.upsert("alice", any(), any(), any(), any()) } coAnswers {
                written.complete(Unit)
                revoked.await()
                callOriginal()
            }
            val confirmed = async { directory.confirm("alice", memberClaims()) }

            written.await()
            clock.now = clock.now.plusMillis(1)
            assertTrue(directory.remove("alice"))
            revoked.complete(Unit)

            assertFalse(confirmed.await(), "a confirmation a revocation overtook must not re-grant the principal")
            assertTrue(repo.loadConfirmedSince(0).isEmpty(), "the row the overtook confirm wrote is gone")
            val restarted = OidcAuthorityDirectory({ settings() }, clock, repo)
            restarted.load()
            assertNull(restarted.grantsFor("alice"))
        }

    @Test
    fun `a revoke deletes the row a confirm lands while it runs`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val repo = spyk(OidcAuthorityRepository(db))
            val directory = OidcAuthorityDirectory({ settings() }, clock, repo)
            // A confirm still in flight lands its row once the revoke's delete has committed: only the
            // post-stamp cleanup can take it, or the next restart restores the revoked grant.
            coEvery { repo.delete("alice") } coAnswers {
                insertRow("alice", "{\"groups\":[\"member\"]}", clock.millis())
            }
            assertTrue(directory.remove("alice"))

            assertTrue(repo.loadConfirmedSince(0).isEmpty(), "the row the in-flight confirm landed is gone")
            val restarted = OidcAuthorityDirectory({ settings() }, clock, repo)
            restarted.load()
            assertNull(restarted.grantsFor("alice"))
        }

    @Test
    fun `a failed cleanup of a superseded row warns and still refuses the confirmation`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val repo = spyk(OidcAuthorityRepository(db))
            coEvery { repo.deleteConfirmedUpTo(any(), any()) } throws IllegalStateException("disk fault")
            val directory = OidcAuthorityDirectory({ settings() }, clock, repo)
            // The same race with the cleanup failing: memory still refuses the grant, and the failure is
            // logged because the surviving row restores the grant at the next restart.
            val written = CompletableDeferred<Unit>()
            val revoked = CompletableDeferred<Unit>()
            coEvery { repo.upsert("alice", any(), any(), any(), any()) } coAnswers {
                written.complete(Unit)
                revoked.await()
                callOriginal()
            }
            val confirmed = async { directory.confirm("alice", memberClaims()) }

            written.await()
            clock.now = clock.now.plusMillis(1)
            LogCapture().use { logs ->
                assertTrue(directory.remove("alice"))
                revoked.complete(Unit)
                assertFalse(confirmed.await(), "a confirmation a revocation overtook must not re-grant the principal")
                assertNull(directory.grantsFor("alice"))
                assertTrue(logs.messages.any { it.contains("alice") && it.contains("superseded row") })
            }
        }

    @Test
    fun `a confirm that lands after a remove keeps its newer entry`() =
        runTest {
            val repo = mockk<OidcAuthorityRepository>()
            coEvery { repo.upsert(any(), any(), any(), any(), any()) } returns true
            coEvery { repo.delete(any()) } returns Unit
            coEvery { repo.deleteConfirmedUpTo(any(), any()) } returns 0
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val directory = OidcAuthorityDirectory({ settings() }, clock, repo)
            assertTrue(directory.remove("alice"))
            // A confirm whose write and put both land after the revoke's bookkeeping re-confirms the
            // principal legitimately: the stamp fences only confirmations older than the revocation.
            clock.now = clock.now.plus(Duration.ofMinutes(1))
            assertTrue(directory.confirm("alice", memberClaims()))

            assertNotNull(directory.grantsFor("alice"))
        }

    @Test
    fun `the prune deletes rows lapsed past the session max age`() =
        runTest {
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val settings = settings(sessionMaxAgeMin = 10)
            val directory = directory(settings, clock)
            assertTrue(directory.confirm("alice", memberClaims()))
            assertEquals(0, directory.pruneLapsed())

            clock.now = clock.now.plus(Duration.ofMinutes(11))
            assertEquals(1, directory.pruneLapsed())
            assertTrue(repo.loadConfirmedSince(0).isEmpty())
        }

    @Test
    fun `with OIDC absent the prune deletes nothing`() =
        runTest {
            assertEquals(0, directory(null).pruneLapsed())
            assertTrue(repo.loadConfirmedSince(0).isEmpty())
        }
}
