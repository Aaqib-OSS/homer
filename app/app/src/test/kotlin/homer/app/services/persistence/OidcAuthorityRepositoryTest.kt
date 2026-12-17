package homer.app.services.persistence

import homer.app.fixtures.SqlStatementRecorder
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.system.measureTimeMillis
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OidcAuthorityRepositoryTest {
    private lateinit var db: DatabaseService
    private lateinit var repo: OidcAuthorityRepository
    private lateinit var dbPath: String

    @BeforeEach
    fun setup(
        @TempDir dir: Path,
    ) {
        dbPath = dir.resolve("d.db").toString()
        db = DatabaseService(dbPath, LoggerFactory.getLogger("t"))
        db.migrate()
        repo = OidcAuthorityRepository(db)
    }

    @Test
    fun `upsert overwrites an existing principal row`() =
        runTest {
            repo.upsert("alice", mapOf("groups" to setOf("member")), 100)
            repo.upsert("alice", mapOf("groups" to setOf("admin")), 200)
            assertEquals(
                mapOf("alice" to (mapOf("groups" to setOf("admin")) to 200L)),
                repo.loadConfirmedSince(0),
            )
        }

    @Test
    fun `delete removes one principal row`() =
        runTest {
            repo.upsert("alice", mapOf("groups" to setOf("member")), 100)
            repo.upsert("bob", mapOf("groups" to setOf("member")), 100)
            repo.delete("alice")
            repo.delete("absent")
            assertEquals(setOf("bob"), repo.loadConfirmedSince(0).keys)
        }

    @Test
    fun `loadConfirmedSince excludes rows at or before the cutoff`() =
        runTest {
            repo.upsert("before", mapOf("groups" to setOf("member")), 99)
            repo.upsert("at", mapOf("groups" to setOf("member")), 100)
            repo.upsert("after", mapOf("groups" to setOf("member")), 101)
            assertEquals(setOf("after"), repo.loadConfirmedSince(100).keys)
        }

    @Test
    fun `loadConfirmedSince returns at most the directory capacity plus one row`() =
        runTest {
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
                c.createStatement().use { st ->
                    st.execute(
                        "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 10005) " +
                            "INSERT INTO oidc_principal_authority (principal, claim_values, confirmed_at) " +
                            "SELECT 'user-' || i, '{\"groups\":[\"member\"]}', i FROM n",
                    )
                }
            }
            assertEquals(10_001, repo.loadConfirmedSince(0).size)
        }

    @Test
    fun `deleteConfirmedBefore removes only rows due at the cutoff`() =
        runTest {
            repo.upsert("old", mapOf("groups" to setOf("member")), 100)
            repo.upsert("at", mapOf("groups" to setOf("member")), 200)
            repo.upsert("fresh", mapOf("groups" to setOf("member")), 300)
            assertEquals(2, repo.deleteConfirmedBefore(200))
            assertEquals(setOf("fresh"), repo.loadConfirmedSince(0).keys)
            assertEquals(0, repo.deleteConfirmedBefore(200))
        }

    @Test
    fun `deleteConfirmedBefore with nothing due returns promptly while another connection holds the write lock`() =
        runTest {
            repo.upsert("fresh", mapOf("groups" to setOf("member")), 500)
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { writer ->
                writer.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                var removed = -1
                val elapsedMs = measureTimeMillis { removed = repo.deleteConfirmedBefore(200) }
                writer.createStatement().use { it.execute("ROLLBACK") }

                // A sweep that took the write lock would sit out the whole 5 s busy_timeout.
                assertTrue(elapsedMs < 2_000, "idle sweep waited $elapsedMs ms behind the writer")
                assertEquals(0, removed)
            }
        }

    // --- The confirmed_at index (schema v37) ---

    private fun explain(
        st: java.sql.Statement,
        sql: String,
    ): List<String> =
        st.executeQuery("EXPLAIN QUERY PLAN $sql").use { rs ->
            generateSequence { if (rs.next()) rs.getString("detail") else null }.toList()
        }

    /** Sweeps at [cutoff] and plans both statements it sent, the due-row pre-check and the delete, on [st]. */
    private suspend fun assertSweepSeeksTheAuthorityIndex(
        st: java.sql.Statement,
        cutoff: Long,
    ) {
        SqlStatementRecorder.reset()
        assertTrue(repo.deleteConfirmedBefore(cutoff) > 0, "the seed must leave rows due at $cutoff")
        val sent = SqlStatementRecorder.statements()
        assertEquals(2, sent.size, "$sent")
        for (sql in sent) {
            val plan = explain(st, sql)
            assertTrue(plan.none { it.startsWith("SCAN ") }, "scan for '$sql': $plan")
            assertTrue(
                plan.any { "INDEX oidc_principal_authority_confirmed_at" in it },
                "'$sql' not planned on oidc_principal_authority_confirmed_at: $plan",
            )
        }
    }

    @Test
    fun `the sweep seeks the confirmed_at index at 150k rows, with and without statistics`() =
        runTest {
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
                c.createStatement().use { st ->
                    st.execute(
                        "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 150000) " +
                            "INSERT INTO oidc_principal_authority (principal, claim_values, confirmed_at) " +
                            "SELECT 'user-' || i, '{\"groups\":[\"member\"]}', i FROM n",
                    )
                    assertSweepSeeksTheAuthorityIndex(st, cutoff = 149_900)
                }
            }
            db.optimize()
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM sqlite_stat1 WHERE tbl = 'oidc_principal_authority'").use { rs ->
                        assertTrue(rs.next() && rs.getInt(1) > 0, "no planner statistics for oidc_principal_authority")
                    }
                    assertSweepSeeksTheAuthorityIndex(st, cutoff = 149_950)
                }
            }
        }

    @Test
    fun `the load seeks the confirmed_at index`() =
        runTest {
            repo.upsert("alice", mapOf("groups" to setOf("member")), 500)
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
                c.createStatement().use { st ->
                    SqlStatementRecorder.reset()
                    repo.loadConfirmedSince(100)
                    val sent = SqlStatementRecorder.statements()
                    assertEquals(1, sent.size, "$sent")
                    val plan = explain(st, sent.single())
                    assertTrue(plan.none { it.startsWith("SCAN ") }, "scan for '${sent.single()}': $plan")
                    assertTrue(
                        plan.any { "INDEX oidc_principal_authority_confirmed_at" in it },
                        "'${sent.single()}' not planned on oidc_principal_authority_confirmed_at: $plan",
                    )
                }
            }
        }
}
