package homer.app.services.persistence

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.Table
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OidcAuthorityMigrationTest {
    private val logger = LoggerFactory.getLogger(OidcAuthorityMigrationTest::class.java)

    private fun userVersion(st: Statement): Int = st.executeQuery("PRAGMA user_version").use { if (it.next()) it.getInt(1) else 0 }

    private fun columnNames(
        st: Statement,
        table: String,
    ): List<String> =
        st.executeQuery("PRAGMA table_info($table)").use { rs ->
            generateSequence { if (rs.next()) rs.getString("name") else null }.toList()
        }

    private fun indexNames(
        st: Statement,
        table: String,
    ): Set<String> =
        st.executeQuery("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='$table'").use { rs ->
            generateSequence { if (rs.next()) rs.getString(1) else null }.toSet()
        }

    private fun assertModelColumns(
        st: Statement,
        table: Table,
    ) {
        assertEquals(
            emptySet<String>(),
            table.columns.map { it.name }.toSet() - columnNames(st, table.tableName).toSet(),
            "${table.tableName} must carry every column the model declares",
        )
    }

    @Test
    fun `v36 database gains the oidc_principal_authority table and index`(
        @TempDir dir: Path,
    ) = runTest {
        val dbPath = dir.resolve("v36.db").toString()
        DatabaseService(dbPath, logger).also { it.migrate() }.close()
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
            c.createStatement().use { st ->
                st.execute("DROP TABLE oidc_principal_authority")
                st.execute("PRAGMA user_version = 36")
            }
        }
        val recorded = RecordingWriterConnection()
        DatabaseService(dbPath, logger, wrapWriterConnection = recorded.wrap).also { it.migrate() }.close()
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
            c.createStatement().use { st ->
                assertEquals(DatabaseService.SCHEMA_VERSION, userVersion(st))
                assertEquals(
                    listOf("principal", "claim_values", "confirmed_at"),
                    columnNames(st, "oidc_principal_authority"),
                )
                assertTrue(
                    indexNames(st, "oidc_principal_authority").contains("oidc_principal_authority_confirmed_at"),
                    "indexes: ${indexNames(st, "oidc_principal_authority")}",
                )
            }
        }
        val tableDdl = recorded.matching("CREATE TABLE IF NOT EXISTS oidc_principal_authority").lastOrNull()
        assertNotNull(tableDdl, "the v37 step must create the table, ran: ${recorded.statements}")
        val indexDdl =
            recorded.matching("CREATE INDEX IF NOT EXISTS oidc_principal_authority_confirmed_at").lastOrNull()
        assertNotNull(indexDdl, "the v37 step must create the index, ran: ${recorded.statements}")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { scratch ->
            scratch.createStatement().use { st ->
                st.execute(tableDdl)
                assertModelColumns(st, OidcPrincipalAuthority)
                st.execute(indexDdl)
                assertTrue(indexNames(st, "oidc_principal_authority").contains("oidc_principal_authority_confirmed_at"))
                st.execute("INSERT INTO oidc_principal_authority VALUES ('alice', '{}', 1)")
                assertFailsWith<SQLException> {
                    st.execute("INSERT INTO oidc_principal_authority VALUES ('alice', '{}', 2)")
                }
            }
        }
        // Stamped 37 with the table present, the guard is out of range and SchemaUtils.create skips it: nothing runs.
        val rerun = RecordingWriterConnection()
        DatabaseService(dbPath, logger, wrapWriterConnection = rerun.wrap).also { it.migrate() }.close()
        assertEquals(emptyList(), rerun.matching("oidc_principal_authority"), "ran: ${rerun.statements}")
    }
}
