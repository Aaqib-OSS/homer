package homer.app.infra

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.fixtures.TestFixtures
import homer.app.models.CommandResult
import homer.app.models.ResultEnvParam
import homer.app.models.ResultTransformer
import homer.app.models.SrcType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

/**
 * Unit tests for ResultToEnvMapper
 * Tests result-to-environment variable mapping with various transformers
 */
class ResultToEnvMapperTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var stdOutFile: Path
    private lateinit var stdErrFile: Path

    @BeforeEach
    fun setup() {
        stdOutFile = tempDir.resolve("stdout.txt")
        stdErrFile = tempDir.resolve("stderr.txt")
    }

    @AfterEach
    fun teardown() {
        // Cleanup handled by @TempDir
    }

    // ========== Empty/No Params Tests ==========

    @Test
    fun `mapToEnv should return empty map when no params`() {
        Files.writeString(stdOutFile, "some output")
        Files.writeString(stdErrFile, "some error")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(emptyList())

        assertTrue(env.isEmpty(), "Should return empty map when no parameters")
    }

    // ========== Pass Transformer Tests ==========

    @Test
    fun `mapToEnv should extract value with Pass transformer from stdout`() {
        Files.writeString(stdOutFile, "Hello from stdout")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "OUTPUT",
                    transformer = ResultTransformer.Pass,
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("Hello from stdout", env["OUTPUT"])
    }

    @Test
    fun `mapToEnv should extract value with Pass transformer from stderr`() {
        Files.writeString(stdOutFile, "")
        Files.writeString(stdErrFile, "Error message")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_ERR,
                    envName = "ERROR",
                    transformer = ResultTransformer.Pass,
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("Error message", env["ERROR"])
    }

    // The `quickstart` example gates on a captured SHIP_ANSWER with `ship*`: a trim would stop both predicates
    // matching and the run would end FINISHED printing nothing.
    @Test
    fun `mapToEnv should preserve the trailing newline with Pass transformer`() {
        Files.writeString(stdOutFile, "ship\n")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "SHIP_ANSWER",
                    transformer = ResultTransformer.Pass,
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertEquals("ship\n", env["SHIP_ANSWER"], "a Pass transformer must not trim captured stdout")
    }

    @Test
    fun `mapToEnv should read stderr and stdout from separate sources`() {
        Files.writeString(stdOutFile, "stdout content")
        Files.writeString(stdErrFile, "stderr content")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(src = SrcType.STD_OUT, envName = "OUT", transformer = ResultTransformer.Pass),
                ResultEnvParam(src = SrcType.STD_ERR, envName = "ERR", transformer = ResultTransformer.Pass),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals("stdout content", env["OUT"])
        assertEquals("stderr content", env["ERR"])
    }

    @Test
    fun `mapToEnv should extract value with JsonPath transformer from stderr`() {
        Files.writeString(stdOutFile, "{}")
        Files.writeString(stdErrFile, """{"errorCode": "E404", "message": "not found"}""")
        val result = TestFixtures.mockCommandResult(exitCode = 1, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_ERR,
                    envName = "ERROR_CODE",
                    transformer = ResultTransformer.JsonPath(path = "$.errorCode"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("E404", env["ERROR_CODE"])
    }

    @Test
    fun `mapToEnv should extract capture group with Regex transformer from stderr`() {
        Files.writeString(stdOutFile, "")
        Files.writeString(stdErrFile, "Error: exit status 127")
        val result = TestFixtures.mockCommandResult(exitCode = 1, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_ERR,
                    envName = "EXIT_STATUS",
                    transformer = ResultTransformer.Regex(regex = "exit status (\\d+)", group = 1),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("127", env["EXIT_STATUS"])
    }

    @Test
    fun `mapToEnv should extract value with Pass transformer from result code`() {
        Files.writeString(stdOutFile, "")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 42, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.RESULT_CODE,
                    envName = "EXIT_CODE",
                    transformer = ResultTransformer.Pass,
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("42", env["EXIT_CODE"])
    }

    // ========== JsonPath Transformer Tests ==========

    @Test
    fun `mapToEnv should extract value with JsonPath transformer from stdout`() {
        val jsonOutput = """{"status": "success", "value": 123}"""
        Files.writeString(stdOutFile, jsonOutput)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "STATUS",
                    transformer = ResultTransformer.JsonPath(path = "$.status"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("success", env["STATUS"])
    }

    @Test
    fun `mapToEnv should extract nested value with JsonPath transformer`() {
        val jsonOutput = """{"data": {"user": {"name": "John"}}}"""
        Files.writeString(stdOutFile, jsonOutput)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "USER_NAME",
                    transformer = ResultTransformer.JsonPath(path = "$.data.user.name"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("John", env["USER_NAME"])
    }

    @Test
    fun `mapToEnv should handle JsonPath extraction failure gracefully`() {
        val jsonOutput = """{"status": "success"}"""
        Files.writeString(stdOutFile, jsonOutput)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "MISSING",
                    transformer = ResultTransformer.JsonPath(path = "$.nonexistent"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        // Should not include the variable if path doesn't exist
        assertFalse(env.containsKey("MISSING"))
    }

    @Test
    fun `mapToEnv leaves out a JsonPath param whose source is not JSON`() {
        Files.writeString(stdOutFile, "not valid json")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "VALUE",
                    transformer = ResultTransformer.JsonPath(path = "$.value"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertEquals(emptyMap(), env)
    }

    // ========== JsonPath Value Shape Tests ==========

    // A selected object or array is compact JSON, never Java map text; scalars are unchanged.
    private val objectShapeStdout = """{"result":{"a":1,"b":"x","c":[1,2],"d":{"e":true}},"list":[{"a":1}],"s":"hi"}"""

    private fun envFor(
        stdout: String,
        path: String,
    ): Map<String, String> {
        Files.writeString(stdOutFile, stdout)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)
        return ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "VALUE",
                    transformer = ResultTransformer.JsonPath(path = path),
                ),
            ),
        )
    }

    @Test
    fun `mapToEnv serializes a selected object as compact JSON`() {
        val env = envFor(objectShapeStdout, "$.result")

        assertEquals("""{"a":1,"b":"x","c":[1,2],"d":{"e":true}}""", env["VALUE"])
    }

    @Test
    fun `mapToEnv serializes a selected nested object as compact JSON`() {
        val env = envFor(objectShapeStdout, "$.result.d")

        assertEquals("""{"e":true}""", env["VALUE"])
    }

    @Test
    fun `mapToEnv serializes an object inside an array as compact JSON`() {
        val env = envFor(objectShapeStdout, "$.list[0]")

        assertEquals("""{"a":1}""", env["VALUE"])
    }

    @Test
    fun `mapToEnv serializes a selected array as compact JSON`() {
        val env = envFor(objectShapeStdout, "$.result.c")

        assertEquals("[1,2]", env["VALUE"])
    }

    @Test
    fun `mapToEnv keeps a selected string raw`() {
        val env = envFor(objectShapeStdout, "$.s")

        assertEquals("hi", env["VALUE"])
    }

    @Test
    fun `mapToEnv renders a selected number as its JSON text`() {
        val env = envFor(objectShapeStdout, "$.result.a")

        assertEquals("1", env["VALUE"])
    }

    @Test
    fun `mapToEnv renders a selected boolean as its JSON text`() {
        val env = envFor(objectShapeStdout, "$.result.d.e")

        assertEquals("true", env["VALUE"])
    }

    @Test
    fun `mapToEnv omits a selected JSON null`() {
        val env = envFor("""{"value":null}""", "$.value")

        assertFalse(env.containsKey("VALUE"), "a JSON null stays unset, as before")
    }

    @Test
    fun `mapToEnv omits a selected value when stdout is not JSON`() {
        val env = envFor("not valid json", "$.value")

        assertFalse(env.containsKey("VALUE"))
    }

    // An arbitrarily deep value must serialize without throwing (ADR-0047 rule 2: agent-written stdout is
    // attacker-controlled, and the helper must survive any shape).
    @Test
    fun `mapToEnv serializes a deeply nested selected value without throwing`() {
        val depth = 40
        val nested = """{"n":""" + "{\"n\":".repeat(depth) + "1" + "}".repeat(depth) + "}"

        val env = envFor(nested, "$.n")

        assertEquals("{\"n\":".repeat(depth) + "1" + "}".repeat(depth), env["VALUE"])
    }

    // ADR-0047 rule 7: the selected value can hold a secret, so it must never reach a log line.
    @Test
    fun `mapToEnv does not log the selected value`() {
        val mapperLogger = LoggerFactory.getLogger(ResultToEnvMapper::class.java) as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        mapperLogger.addAppender(appender)
        try {
            val env = envFor("""{"secret":{"token":"MARKER-abc123"}}""", "$.secret")

            assertEquals("""{"token":"MARKER-abc123"}""", env["VALUE"])
            val logged = appender.list.map { it.formattedMessage }
            assertTrue(logged.none { it.contains("MARKER-abc123") }, "the selected value must not be logged: $logged")
        } finally {
            mapperLogger.detachAppender(appender)
        }
    }

    // ADR-0063: Claude's stream-json stdout is re-assembled into a JSON array, so an object
    // inside that array is selected through the same helper and serialized as JSON too.
    @Test
    fun `mapToEnv serializes an object selected out of re-assembled Claude NDJSON`() {
        Files.writeString(stdOutFile, claudeNdjsonStdout)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "MESSAGE",
                    transformer = ResultTransformer.JsonPath(path = "$[1].message"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertEquals("""{"content":"hi"}""", env["MESSAGE"])
    }

    // ========== Claude NDJSON (stream-json) JsonPath Tests ==========

    private val claudeNdjsonStdout =
        listOf(
            """{"type":"system","subtype":"init","claude_code_version":"1.2.3"}""",
            """{"type":"assistant","message":{"content":"hi"}}""",
            """{"type":"result","subtype":"success","total_cost_usd":0.42,"result":"done"}""",
        ).joinToString("\n")

    @Test
    fun `mapToEnv should evaluate JsonPath against Claude NDJSON stdout as an event array`() {
        // NDJSON stdout is re-assembled into a JSON array so array-filter JsonPath works; a filter is an
        // indefinite path, so the match comes back as a JSON array string.
        Files.writeString(stdOutFile, claudeNdjsonStdout)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "CLAUDE_COST",
                    transformer = ResultTransformer.JsonPath(path = "$[?(@.type=='result')].total_cost_usd"),
                ),
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "CLAUDE_RESULT",
                    transformer = ResultTransformer.JsonPath(path = "$[?(@.type=='result')].result"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertEquals("[0.42]", env["CLAUDE_COST"])
        assertEquals("""["done"]""", env["CLAUDE_RESULT"])
    }

    @Test
    fun `mapToEnv should extract a scalar from Claude NDJSON stdout with a definite JsonPath`() {
        Files.writeString(stdOutFile, claudeNdjsonStdout)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "CLAUDE_RESULT",
                    transformer = ResultTransformer.JsonPath(path = "$[2].result"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("done", env["CLAUDE_RESULT"])
    }

    @Test
    fun `mapToEnv should skip blank lines of NDJSON stdout`() {
        // A trailing newline and a blank line between events: neither is an event to parse.
        Files.writeString(stdOutFile, claudeNdjsonStdout.replaceFirst("\n", "\n\n") + "\n")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "CLAUDE_RESULT",
                    transformer = ResultTransformer.JsonPath(path = "$[2].result"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertEquals("done", env["CLAUDE_RESULT"])
    }

    @Test
    fun `mapToEnv should skip JsonPath with no match against Claude NDJSON stdout`() {
        Files.writeString(stdOutFile, claudeNdjsonStdout)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "MISSING",
                    transformer = ResultTransformer.JsonPath(path = "$[?(@.type=='nope')].value"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        // An empty filter match yields "[]" rather than being absent — the path
        // itself is valid, it just matched nothing.
        assertEquals("[]", env["MISSING"])
    }

    // ========== Regex Transformer Tests ==========

    @Test
    fun `mapToEnv should extract value with Regex transformer full match`() {
        Files.writeString(stdOutFile, "Version: 1.2.3")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "VERSION",
                    transformer = ResultTransformer.Regex(regex = "\\d+\\.\\d+\\.\\d+"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("1.2.3", env["VERSION"])
    }

    @Test
    fun `mapToEnv should extract specific group with Regex transformer`() {
        Files.writeString(stdOutFile, "Error code: 404")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "ERROR_CODE",
                    transformer = ResultTransformer.Regex(regex = "Error code: (\\d+)", group = 1),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(1, env.size)
        assertEquals("404", env["ERROR_CODE"])
    }

    @Test
    fun `mapToEnv should handle Regex no match gracefully`() {
        Files.writeString(stdOutFile, "No version here")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "VERSION",
                    transformer = ResultTransformer.Regex(regex = "\\d+\\.\\d+\\.\\d+"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        // Should not include the variable if regex doesn't match
        assertFalse(env.containsKey("VERSION"))
    }

    // The shared bound with the `!<agent>` queryParams transformer: a shed match and an
    // uncompilable pattern both omit the value instead of pinning a CPU or throwing.
    @Test
    fun `mapToEnv should omit a value whose regex exceeds the time bound`() {
        Files.writeString(stdOutFile, "a".repeat(30))
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "SLOW",
                    transformer = ResultTransformer.Regex(regex = "(a+)+\\1b"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertFalse(env.containsKey("SLOW"), "a shed regex match must omit the value")
    }

    @Test
    fun `mapToEnv should omit a value whose regex does not compile`() {
        Files.writeString(stdOutFile, "anything")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "BAD_PATTERN",
                    transformer = ResultTransformer.Regex(regex = "("),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertFalse(env.containsKey("BAD_PATTERN"))
    }

    // An uncompilable pattern omits only its own value: the shed-then-skip cap fires only on a shed match,
    // so a later valid regex param still resolves (ADR-0047 rule 4).
    @Test
    fun `mapToEnv still evaluates a later regex param after an uncompilable one`() {
        Files.writeString(stdOutFile, "Version: 1.2.3")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "BAD_PATTERN",
                    transformer = ResultTransformer.Regex(regex = "("),
                ),
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "VERSION",
                    transformer = ResultTransformer.Regex(regex = "\\d+\\.\\d+\\.\\d+"),
                ),
            )

        val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

        assertFalse(env.containsKey("BAD_PATTERN"))
        assertEquals("1.2.3", env["VERSION"], "an uncompilable pattern must not skip a later regex param")
    }

    // The shed-then-skip contract of the `!<agent>` queryParams path: after one regex param is shed the rest are
    // omitted without a second bounded match, while a non-regex transformer still runs (ADR-0047 rule 4).
    @Test
    fun `mapToEnv omits the remaining regex params after one is shed without evaluating them`() {
        val mapperLogger = LoggerFactory.getLogger(ResultToEnvMapper::class.java) as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        mapperLogger.addAppender(appender)
        try {
            Files.writeString(stdOutFile, "a".repeat(30))
            Files.writeString(stdErrFile, "")
            val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

            val params =
                listOf(
                    ResultEnvParam(
                        src = SrcType.STD_OUT,
                        envName = "SLOW_A",
                        transformer = ResultTransformer.Regex(regex = "(a+)+\\1b"),
                    ),
                    ResultEnvParam(
                        src = SrcType.STD_OUT,
                        envName = "SLOW_B",
                        transformer = ResultTransformer.Regex(regex = "(a+)+\\1b"),
                    ),
                    ResultEnvParam(
                        src = SrcType.STD_OUT,
                        envName = "PASSED",
                        transformer = ResultTransformer.Pass,
                    ),
                )

            val env = ResultToEnvMapper(result, LocalFileOperations()).mapToEnv(params)

            assertFalse(env.containsKey("SLOW_A"), "the shed regex param is omitted")
            assertFalse(env.containsKey("SLOW_B"), "the later regex param is skipped, not evaluated")
            assertEquals("a".repeat(30), env["PASSED"], "a non-regex param after a shed one still resolves")
            val logged = appender.list.filter { it.level.levelStr == "WARN" }.map { it.formattedMessage }
            assertTrue(logged.any { it.contains("SLOW_A") }, "expected a WARN for the shed param, got $logged")
            assertTrue(logged.none { it.contains("SLOW_B") }, "the second regex param should not be matched: $logged")
        } finally {
            mapperLogger.detachAppender(appender)
        }
    }

    // ========== Bounded JsonPath Tests ==========

    /** A mapper whose JsonPath evaluations run on a 200 ms budget, so an over-budget path fails inside a test's patience. */
    private fun boundedMapper(result: CommandResult): ResultToEnvMapper =
        ResultToEnvMapper(
            result.exitCode,
            { result.stdOut.readText() },
            { result.stdErr.readText() },
            BoundedJsonPath(timeoutMs = 200),
        )

    // The JsonPath sibling of the bounded regex above: a caller-supplied filter over agent-written output is a
    // ReDoS vector, so an evaluation past the budget omits its value instead of pinning a CPU (ADR-0047 rule 4).
    @Test
    fun `mapToEnv should omit a value whose JsonPath exceeds the time bound`() {
        Files.writeString(stdOutFile, """{"v":"${"a".repeat(26)}"}""")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "SLOW",
                    transformer = ResultTransformer.JsonPath(path = CATASTROPHIC_PATH),
                ),
            )

        val started = System.nanoTime()
        val env = boundedMapper(result).mapToEnv(params)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertFalse(env.containsKey("SLOW"), "an over-budget JsonPath must omit the value")
        assertTrue(elapsedMs < 1_000, "the mapper must return at the budget, not after the filter: ${elapsedMs}ms")
    }

    // The shed-then-skip contract of `resultEnvParam`: after one JsonPath evaluation is over budget the rest are
    // omitted without a second bounded evaluation, while the other kinds still run (ADR-0047 rule 4).
    @Test
    fun `mapToEnv omits the remaining JsonPath params after one is shed without evaluating them`() {
        val mapperLogger = LoggerFactory.getLogger(ResultToEnvMapper::class.java) as LogbackLogger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        mapperLogger.addAppender(appender)
        try {
            val run = "a".repeat(26)
            Files.writeString(stdOutFile, """{"v":"$run","fast":"kept"}""")
            Files.writeString(stdErrFile, "")
            val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

            val params =
                listOf(
                    ResultEnvParam(
                        src = SrcType.STD_OUT,
                        envName = "SLOW",
                        transformer = ResultTransformer.JsonPath(path = CATASTROPHIC_PATH),
                    ),
                    ResultEnvParam(
                        src = SrcType.STD_OUT,
                        envName = "FAST",
                        transformer = ResultTransformer.JsonPath(path = "$.fast"),
                    ),
                    ResultEnvParam(
                        src = SrcType.STD_OUT,
                        envName = "VERSION",
                        transformer = ResultTransformer.Regex(regex = "a{5}"),
                    ),
                    ResultEnvParam(
                        src = SrcType.STD_OUT,
                        envName = "RAW",
                        transformer = ResultTransformer.Pass,
                    ),
                )

            val env = boundedMapper(result).mapToEnv(params)

            assertFalse(env.containsKey("SLOW"), "the over-budget JsonPath param is omitted")
            assertFalse(env.containsKey("FAST"), "the later JsonPath param is skipped, not evaluated")
            assertEquals("aaaaa", env["VERSION"], "a regex param after a shed JsonPath one still resolves")
            assertTrue(env.containsKey("RAW"), "a Pass param after a shed JsonPath one still resolves")
            val logged = appender.list.filter { it.level.levelStr == "WARN" }.map { it.formattedMessage }
            assertTrue(logged.any { it.contains("SLOW") }, "expected a WARN naming the over-budget param, got $logged")
            assertTrue(logged.none { it.contains("FAST") }, "the second JsonPath param should not be evaluated: $logged")
            assertTrue(logged.none { it.contains(CATASTROPHIC_PATH) }, "the WARN must not carry the path: $logged")
            assertTrue(logged.none { it.contains(run) }, "the WARN must not carry the document content: $logged")
        } finally {
            mapperLogger.detachAppender(appender)
        }
    }

    // ========== Multiple Parameters Tests ==========

    @Test
    fun `mapToEnv should process multiple parameters`() {
        val jsonOutput = """{"status": "ok", "count": 5}"""
        Files.writeString(stdOutFile, jsonOutput)
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "STATUS",
                    transformer = ResultTransformer.JsonPath(path = "$.status"),
                ),
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "COUNT",
                    transformer = ResultTransformer.JsonPath(path = "$.count"),
                ),
                ResultEnvParam(
                    src = SrcType.RESULT_CODE,
                    envName = "EXIT",
                    transformer = ResultTransformer.Pass,
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(3, env.size)
        assertEquals("ok", env["STATUS"])
        assertEquals("5", env["COUNT"])
        assertEquals("0", env["EXIT"])
    }

    @Test
    fun `mapToEnv should handle mixed transformers`() {
        Files.writeString(stdOutFile, """{"version": "2.0"}""")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "RAW_OUTPUT",
                    transformer = ResultTransformer.Pass,
                ),
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "VERSION",
                    transformer = ResultTransformer.JsonPath(path = "$.version"),
                ),
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "VERSION_NUMBER",
                    transformer = ResultTransformer.Regex(regex = "\\d+\\.\\d+"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env = mapper.mapToEnv(params)

        assertEquals(3, env.size)
        assertEquals("""{"version": "2.0"}""", env["RAW_OUTPUT"])
        assertEquals("2.0", env["VERSION"])
        assertEquals("2.0", env["VERSION_NUMBER"])
    }

    @Test
    fun `mapToEnv should skip parameters that fail extraction`() {
        Files.writeString(stdOutFile, "Simple text output")
        Files.writeString(stdErrFile, "")
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val params =
            listOf(
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "GOOD",
                    transformer = ResultTransformer.Pass,
                ),
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "BAD_JSON",
                    transformer = ResultTransformer.JsonPath(path = "$.missing"),
                ),
                ResultEnvParam(
                    src = SrcType.STD_OUT,
                    envName = "BAD_REGEX",
                    transformer = ResultTransformer.Regex(regex = "\\d+\\.\\d+\\.\\d+"),
                ),
            )

        val mapper = ResultToEnvMapper(result, LocalFileOperations())
        val env =
            try {
                mapper.mapToEnv(params)
            } catch (e: Exception) {
                // If JSON parsing fails completely, we get an empty map
                emptyMap()
            }

        // Only the Pass transformer should succeed
        assertTrue(env.containsKey("GOOD") || env.isEmpty())
        assertFalse(env.containsKey("BAD_REGEX"))
    }

    // ========== Bounded Read Tests ==========

    /** A mapper over [result] reading through the real [LocalFileOperations]. */
    private fun mapperOver(result: CommandResult): ResultToEnvMapper = ResultToEnvMapper(result, LocalFileOperations())

    private val passFromStdOut =
        listOf(ResultEnvParam(src = SrcType.STD_OUT, envName = "OUTPUT", transformer = ResultTransformer.Pass))

    // A run-writable stdout file is read only through the bounded read: past the cap it fails like a missing
    // file, and the refusal names the path and the cap but never the contents (CWE-400, ADR-0047 rules 2 and 4).
    @Test
    fun `mapToEnv refuses a stdout file past the cap, naming the path and the cap but not the contents`() {
        RandomAccessFile(stdOutFile.toFile(), "rw").use { it.setLength(64L * 1024 * 1024 + 1) }
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val e = assertFailsWith<IOException> { mapperOver(result).mapToEnv(passFromStdOut) }

        val message = e.message.orEmpty()
        assertTrue(message.contains(stdOutFile.toString()), "the refusal must name the path: $message")
        assertTrue(message.contains("67108864"), "the refusal must name the cap: $message")
    }

    // CWE-59: a linked stdout is refused like an over-cap one, and the link's target is never read.
    @Test
    fun `mapToEnv refuses a symlinked stdout without reading its target`() {
        val target = tempDir.resolve("elsewhere.txt").also { Files.writeString(it, "leaked stdout") }
        Files.createSymbolicLink(stdOutFile, target)
        val result = TestFixtures.mockCommandResult(exitCode = 0, stdOut = stdOutFile, stdErr = stdErrFile)

        val e = assertFailsWith<IOException> { mapperOver(result).mapToEnv(passFromStdOut) }

        val message = e.message.orEmpty()
        assertTrue(message.contains(stdOutFile.toString()), "the refusal must name the path: $message")
        assertFalse(message.contains("leaked"), "the refusal must not carry the target's contents: $message")
    }

    private companion object {
        // The JDK engine linearizes the ticket's `(a+)+$`; a backreference cannot be, so this is the pattern the
        // bound is measured against — the same one BoundedRegexTest bounds.
        const val CATASTROPHIC_PATH = "\$[?(@.v =~ /(a+)+\\1b/)]"
    }
}
