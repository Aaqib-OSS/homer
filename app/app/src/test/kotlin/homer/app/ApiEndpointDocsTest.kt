package homer.app

import homer.app.fixtures.repoRoot
import homer.app.routes.ROUTE_AUTHZ
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals

/**
 * Doc-sync backstop for the HTTP API reference: the `METHOD path` rows in `app/README.md`'s endpoint
 * table and the route inventory [ROUTE_AUTHZ] must name the same set of routes (ADR-0112).
 */
class ApiEndpointDocsTest {
    private val readme = File(repoRoot, "app/README.md").readText()

    @Test
    fun `every route in the authorization matrix has a README row`() {
        val documented = endpointRows(readme)
        val undocumented = matrixRoutes().filterNot { route -> documented.any(route::matches) }
        assertEquals(
            emptyList<String>(),
            undocumented.map(DocRow::label),
            "Routes with no `METHOD path` row in app/README.md — add each to its API Endpoints table:",
        )
    }

    @Test
    fun `every README endpoint row names a route in the authorization matrix`() {
        val routes = matrixRoutes()
        val stray = endpointRows(readme).filterNot { row -> routes.any(row::matches) }
        assertEquals(
            emptyList<String>(),
            stray.map(DocRow::label),
            "README.md endpoint rows naming no route in ROUTE_AUTHZ (ADR-0112) — fix the row or the matrix:",
        )
    }

    @Test
    fun `the endpoint table parser splits method cells and ignores rows outside the table`() {
        val markdown =
            """
            | Method | Endpoint | Description | Authentication |
            |--------|----------|-------------|----------------|
            | GET/POST | `/api/v1/agent/{agentName}` | x | y |
            | DELETE | `/api/v1/kill/{processId}` | x | y |

            | GET | `/outside-the-table` | x | y |
            """.trimIndent()
        assertEquals(
            listOf(
                DocRow("GET", "/api/v1/agent/{}"),
                DocRow("POST", "/api/v1/agent/{}"),
                DocRow("DELETE", "/api/v1/kill/{}"),
            ),
            endpointRows(markdown),
        )
        assertEquals(emptyList(), endpointRows("# a page without an endpoint table"))
    }

    @Test
    fun `paths compare by placeholder shape with the query string stripped`() {
        assertEquals("/api/v1/agents/{}/files/{...}", normalizePath("`/api/v1/agents/{name}/files/{path...}`"))
        assertEquals("/api/v1/status/{}", normalizePath("`/api/v1/status/{processId}?limit=1`"))
        assertEquals("/api/v1/artifacts", normalizePath("`/api/v1/artifacts`"))
    }

    /** One `METHOD path` pair, [path] normalized and [method] `*` for the matrix's any-method row. */
    private data class DocRow(
        val method: String,
        val path: String,
    ) {
        fun label() = "$method $path"

        fun matches(other: DocRow) = path == other.path && (method == "*" || other.method == "*" || method == other.method)
    }

    private fun matrixRoutes(): List<DocRow> =
        ROUTE_AUTHZ.map { authz ->
            val (method, path) = authz.route.split(" ", limit = 2)
            DocRow(method.uppercase(), normalizePath(path))
        }

    /** The `METHOD path` rows of the `Method | Endpoint` table, or none when the page holds no such table. */
    private fun endpointRows(markdown: String): List<DocRow> {
        val lines = markdown.lines()
        val header = lines.indexOfFirst { cells(it)?.let { cell -> cell.first == "Method" && cell.second == "Endpoint" } == true }
        if (header < 0) return emptyList()
        return lines
            .drop(header + 1)
            .takeWhile { it.trimStart().startsWith("|") }
            .flatMap { cells(it)?.let(::documentedRows).orEmpty() }
    }

    /** The documented rows for one table row, one per `/`-joined method; a non-method row (the separator) yields none. */
    private fun documentedRows(cell: Pair<String, String>): List<DocRow> {
        val methods =
            cell.first
                .removeSurrounding("`")
                .split('/')
                .map { it.trim().uppercase() }
        if (methods.any { !HTTP_METHOD.matches(it) }) return emptyList()
        return methods.map { DocRow(it, normalizePath(cell.second)) }
    }

    /** The first two cells of a Markdown table row, or null for a line that is not one. */
    private fun cells(line: String): Pair<String, String>? =
        TABLE_ROW.find(line)?.let { it.groupValues[1].trim() to it.groupValues[2].trim() }

    /**
     * README and [ROUTE_AUTHZ] spell the same route's parameters differently (`{name}` vs `{agentName}`,
     * `{path...}` vs `{...}`), so placeholders compare by shape (ADR-0112).
     */
    private fun normalizePath(cell: String): String =
        PLACEHOLDER.replace(cell.trim().removeSurrounding("`").substringBefore('?')) { match ->
            if (match.value.endsWith("...}")) "{...}" else "{}"
        }

    private companion object {
        val TABLE_ROW = Regex("""^\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|""")
        val PLACEHOLDER = Regex("""\{[^}]*}""")
        val HTTP_METHOD = Regex("[A-Z]+")
    }
}
