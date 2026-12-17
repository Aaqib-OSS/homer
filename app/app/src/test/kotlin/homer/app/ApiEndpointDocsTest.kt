package homer.app

import homer.app.fixtures.repoRoot
import homer.app.routes.CredentialDomain
import homer.app.routes.ROUTE_AUTHZ
import homer.app.routes.RouteAuthz
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals

/**
 * Doc-sync backstop for the HTTP API reference: the `METHOD path` rows and the Authentication cells
 * in `app/README.md`'s endpoint table must match the route inventory [ROUTE_AUTHZ] (ADR-0112).
 */
class ApiEndpointDocsTest {
    private val readme = File(repoRoot, "app/README.md").readText()

    @Test
    fun `every route in the authorization matrix has a README row`() {
        val documented = endpointRows(readme)
        val undocumented =
            matrixRoutes()
                .filterNot { it in DOCS_DEFERRED }
                .filterNot { route -> documented.any(route::matches) }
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
    fun `every README Authentication cell matches the credential domain of the route it documents`() {
        val matrix = matrixRoutesWithDomain()
        val offenders =
            authRows(readme).flatMap { (row, authentication) ->
                matrix
                    .filter { (matrixRow, _) -> matrixRow.matches(row) }
                    .filter { (_, authz) -> !cellMatches(authz, authentication) }
                    .map { "${row.label()}: \"$authentication\"" }
            }
        assertEquals(
            emptyList<String>(),
            offenders,
            "README.md Authentication cells contradicting the credential domain ROUTE_AUTHZ gives the route — fix the cell or the matrix:",
        )
    }

    @Test
    fun `the Authentication cell reader takes the last column of the row`() {
        val markdown =
            """
            | Method | Endpoint | Description | Authentication |
            |--------|----------|-------------|----------------|
            | GET | `/api/v1/x` | does the thing | Callback token (`HMR_CALLBACK_TOKEN`) |

            | GET | `/outside-the-table` | x | y |
            """.trimIndent()
        assertEquals(listOf("Callback token (`HMR_CALLBACK_TOKEN`)"), authRows(markdown).map { it.second })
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

    private fun matrixRoutesWithDomain(): List<Pair<DocRow, RouteAuthz>> =
        ROUTE_AUTHZ.map { authz ->
            val (method, path) = authz.route.split(" ", limit = 2)
            DocRow(method.uppercase(), normalizePath(path)) to authz
        }

    /** The `METHOD path` rows of the `Method | Endpoint` table paired with their Authentication cell (the last column). */
    private fun authRows(markdown: String): List<Pair<DocRow, String>> {
        val lines = markdown.lines()
        val header = lines.indexOfFirst { cells(it)?.let { cell -> cell.first == "Method" && cell.second == "Endpoint" } == true }
        if (header < 0) return emptyList()
        return lines
            .drop(header + 1)
            .takeWhile { it.trimStart().startsWith("|") }
            .flatMap(::authRow)
    }

    private fun authRow(line: String): List<Pair<DocRow, String>> {
        val columns = line.split('|')
        val authentication = columns.getOrNull(columns.size - 2)?.trim().orEmpty()
        return cells(line)?.let(::documentedRows).orEmpty().map { row -> row to authentication }
    }

    /** True when [authentication] can describe [authz]: the always-`405` rules pin the exact cell, the domain a necessary condition. */
    private fun cellMatches(
        authz: RouteAuthz,
        authentication: String,
    ): Boolean =
        when {
            authz.rule == ALWAYS_405_ANY -> authentication == OPERATOR_405_CELL
            authz.rule.startsWith(ALWAYS_405_NONE) -> authentication == PUBLIC_405_CELL
            else -> authz.domain.allowsCell(authentication)
        }

    /** A necessary condition only: the column is prose, but it must not name a credential the route never reads. */
    private fun CredentialDomain.allowsCell(authentication: String): Boolean =
        when (this) {
            CredentialDomain.PUBLIC -> CREDENTIAL_WORDS.none(authentication::contains)
            CredentialDomain.OPERATOR -> listOf(CALLBACK_CELL, RUNNER_CELL).none(authentication::contains)
            CredentialDomain.CALLBACK -> authentication.contains(CALLBACK_CELL)
            CredentialDomain.RUNNER -> authentication.contains(RUNNER_CELL)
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
        // Not configurable until step 9 documents the OIDC flow in README (ADR-0120).
        val DOCS_DEFERRED =
            setOf(
                DocRow("GET", "/api/v1/auth/oidc/login"),
                DocRow("GET", "/api/v1/auth/oidc/callback"),
            )
        val TABLE_ROW = Regex("""^\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|""")
        val PLACEHOLDER = Regex("""\{[^}]*}""")
        val HTTP_METHOD = Regex("[A-Z]+")

        // Necessary conditions, not exact wordings — the column is prose — but a cell naming a
        // credential the route never reads contradicts the matrix the way the `/mcp` cells did.
        private const val CALLBACK_CELL = "Callback token"
        private const val RUNNER_CELL = "Runner domain token"
        private val CREDENTIAL_WORDS = listOf("token", "authenticat")
        private const val ALWAYS_405_ANY = "any authenticated; always 405"
        private const val ALWAYS_405_NONE = "none: always 405"
        private const val OPERATOR_405_CELL = "Any authenticated caller (open under `unsecured`)"
        private const val PUBLIC_405_CELL = "None — always `405`, the endpoint is POST-only"
    }
}
