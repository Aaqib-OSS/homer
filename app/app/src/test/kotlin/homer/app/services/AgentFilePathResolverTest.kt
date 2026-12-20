package homer.app.services

import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.infra.AgentDirs
import homer.app.services.AgentFilesService.FileOpResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AgentFilePathResolverTest {
    private lateinit var root: Path
    private lateinit var resolver: AgentFilePathResolver
    private lateinit var name: String

    @BeforeEach
    fun setup() {
        root = Files.createTempDirectory("agent-file-paths-test")
        val agentDir = Files.createDirectories(root.resolve("my_agent"))
        Files.write(agentDir.resolve("agent.json"), AgentFixtures.validAgentJson().toByteArray())
        val agentsService = AgentsService(root.toString(), TestFixtures.mockLogger())
        name = agentsService.agents.keys.first()
        resolver = AgentFilePathResolver(agentsService)
    }

    @AfterEach
    fun teardown() {
        root.toFile().deleteRecursively()
    }

    private fun error(relPath: String) = assertIs<ResolveError>(resolver.resolveSafe(name, relPath)).result

    @Test
    fun `a contained path resolves to where it lands`() {
        val ok = assertIs<ResolveOk>(resolver.resolveSafe(name, "./docs/../notes.txt"))
        assertEquals("notes.txt", ok.landingRel)
        assertEquals(root.toRealPath().resolve("my_agent"), ok.agentDir)
    }

    @Test
    fun `blank, absolute and escaping paths are bad requests`() {
        assertEquals(FileOpResult.BadRequest("Empty path"), error(" "))
        assertEquals(FileOpResult.BadRequest("Path must be relative"), error("/etc/passwd"))
        assertEquals(FileOpResult.BadRequest("Path escapes the agent directory: ../x"), error("../x"))
    }

    @Test
    fun `an unknown agent is not found`() {
        assertEquals(FileOpResult.NotFound("Agent 'nope' not found"), (resolver.resolveSafe("nope", "a.txt") as ResolveError).result)
    }

    @Test
    fun `a path inside a nested agent is denied as not found (ADR-0047)`() {
        val nested = Files.createDirectories(root.resolve("my_agent/nodes/child"))
        Files.write(nested.resolve("agent.yaml"), "name: child\n".toByteArray())
        assertEquals(FileOpResult.NotFound("File not found: nodes/child/notes.txt"), error("nodes/child/notes.txt"))
    }

    @Test
    fun `a symlink alias into a nested agent is denied as not found (CWE-59)`() {
        val nested = Files.createDirectories(root.resolve("my_agent/nodes/child"))
        Files.write(nested.resolve("agent.yaml"), "name: child\n".toByteArray())
        Files.createSymbolicLink(root.resolve("my_agent/alias.txt"), nested.resolve("agent.yaml"))
        assertIs<FileOpResult.NotFound>(error("alias.txt"))
    }

    @Test
    fun `over-deep paths and unreachable definitions are bad requests`() {
        val deep = (1..AgentDirs.MAX_PATH_SEGMENTS + 1).joinToString("/") { "d$it" }
        assertIs<FileOpResult.BadRequest>(error(deep))
        assertIs<FileOpResult.BadRequest>(error(".hidden/agent.yaml"))
    }

    @Test
    fun `CWE-178 a case-variant definition name is refused before any disk touch`() {
        for (rel in listOf("Agent.yaml", "AGENT.JSON", "sub/Agent.yaml")) {
            val bad = assertIs<FileOpResult.BadRequest>(error(rel))
            assertEquals("Definition file name must be exactly agent.yaml or agent.json: $rel", bad.msg)
        }
        assertFalse(Files.exists(root.resolve("my_agent/sub")), "a refused definition must create nothing")
    }

    @Test
    fun `CWE-41 a definition name with a trailing dot or space is refused`() {
        for (rel in listOf("agent.yaml.", "agent.yaml ", "agent.json..")) {
            val bad = assertIs<FileOpResult.BadRequest>(error(rel))
            assertEquals("Definition file name must be exactly agent.yaml or agent.json: $rel", bad.msg)
        }
    }

    @Test
    fun `canonical definition names still resolve`() {
        for (rel in listOf("agent.yaml", "agent.json", "./agent.yaml", "sub/agent.yaml")) {
            assertIs<ResolveOk>(resolver.resolveSafe(name, rel), "'$rel' must resolve")
        }
    }

    @Test
    fun `definition-name predicates match after normalization`() {
        assertTrue(isAgentDef("./agent.yaml"))
        assertTrue(isAgentDef("x/../agent.json"))
        assertFalse(isAgentDef("nodes/agent.yaml"))
        assertTrue(isDefFileName("nodes/agent.yaml"))
        assertFalse(isDefFileName("nodes/agent.yml"))
    }

    @Test
    fun `a path that does not exist is gated against the real agent root, not the lexical one (ADR-0047)`() {
        // The search path is a symlink, so lexical and real paths differ: for a missing path the nested-agent gate must
        // run on the LEXICAL candidate, or realpath relativization reads a legitimate new file as a nested agent.
        val linkParent = Files.createTempDirectory("agent-file-paths-link")
        try {
            val linkedRoot = Files.createSymbolicLink(linkParent.resolve("link"), root)
            val linkedService = AgentsService(linkedRoot.toString(), TestFixtures.mockLogger())
            val linkedResolver = AgentFilePathResolver(linkedService)

            val name = linkedService.agents.keys.first()
            assertIs<ResolveOk>(linkedResolver.resolveSafe(name, "notes.txt"))
        } finally {
            linkParent.toFile().deleteRecursively()
        }
    }
}
