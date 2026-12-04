package homer.app.infra

import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.PathNotFoundException
import homer.app.fixtures.TestFixtures
import homer.app.models.Agent
import homer.app.models.Command
import homer.app.models.ResultEnvParam
import homer.app.models.ResultTransformer
import homer.app.models.SrcType
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ResultToEnvMapper.mapToEnv]'s env-naming contract over generated parameters and captures (ADR-0047 rules 2
 * and 8): the mapper only writes the env names it was handed, never one the host or Homer owns. Generated
 * names are the ones `AgentInputChecks.checkCommandBindings` admits; the last test pins that through it.
 */
class ResultToEnvMapperPropertyTest {
    @TempDir
    lateinit var tmp: Path

    private lateinit var stdOutFile: Path
    private lateinit var stdErrFile: Path

    @BeforeEach
    fun setup() {
        stdOutFile = tmp.resolve("stdout.txt")
        stdErrFile = tmp.resolve("stderr.txt")
    }

    private val logger = TestFixtures.mockLogger()
    private val inputChecks = AgentInputChecks(logger, ParamValidator())

    /** Validated names, plus spellings one character away from a reserved one (which stay legal). */
    private val envNames: Arb<String> =
        Arb.bind(
            Arb.element("R", "HMRX_", "PATHX", "LDX", "JAVAX", "LCX", "path"),
            Arb.list(Arb.element('a', 'Z', '0', '_'), 0..6),
        ) { prefix, tail -> prefix + tail.joinToString("") }

    /** Well-formed JsonPath expressions: jayway throws on a malformed one, and load-time validation rejects it. */
    private val jsonPaths: Arb<String> =
        Arb.bind(
            Arb.list(Arb.element("a", "b", "c"), 1..3),
            Arb.element("", "[0]", "[1]"),
        ) { segments, index -> "$." + segments.joinToString(".") + index }

    /** Linear patterns only (no nested quantifier): a shed match would just slow the property down. */
    private val regexes: Arb<ResultTransformer.Regex> =
        Arb.bind(Arb.list(Arb.element("a", "b", "1", "ok", "x y", "\\d+"), 1..3), Arb.boolean()) { parts, grouped ->
            val body = parts.joinToString("|")
            if (grouped) {
                ResultTransformer.Regex(regex = "($body)", group = 1)
            } else {
                ResultTransformer.Regex(regex = body)
            }
        }

    private val transformers: Arb<ResultTransformer> =
        Arb.bind(Arb.element("pass", "jsonPath", "regex"), jsonPaths, regexes) { kind, path, regex ->
            when (kind) {
                "jsonPath" -> ResultTransformer.JsonPath(path)
                "regex" -> regex
                else -> ResultTransformer.Pass
            }
        }

    private val params: Arb<List<ResultEnvParam>> =
        Arb.list(
            Arb.bind(envNames, Arb.element(SrcType.STD_OUT, SrcType.STD_ERR, SrcType.RESULT_CODE), transformers) {
                name,
                src,
                transformer,
                ->
                ResultEnvParam(src = src, envName = name, transformer = transformer)
            },
            0..5,
        )

    /** A capture: a JSON document with an optional tail, so parsing succeeds and fails across the run. */
    private val captures: Arb<String> =
        Arb.bind(
            Arb.bind(Arb.list(Arb.element("a", "b", "c"), 0..3), Arb.list(Arb.element("1", "x", "true"), 0..3)) { keys, values ->
                buildJsonObject { keys.zip(values).forEach { (key, value) -> put(key, value) } }.toString()
            },
            Arb.element("", "not json", "a b c", "42\n"),
        ) { document, tail -> document + tail }

    /** A document of a fixed shape — a name, and items carrying a string and a number — for the path properties. */
    private val document: Arb<JsonObject> =
        Arb.bind(
            Arb.element("doc-a", "doc-b"),
            Arb.list(
                Arb.bind(Arb.element("alpha", "beta", "ab", "aa"), Arb.int(1, 3)) { s, n ->
                    buildJsonObject {
                        put("s", s)
                        put("n", n)
                    }
                },
                0..3,
            ),
        ) { name, items ->
            buildJsonObject {
                put("name", name)
                put("items", JsonArray(items))
            }
        }

    private data class Capture(
        val exitCode: Int,
        val stdOut: String,
        val stdErr: String,
    )

    private val captures3: Arb<Capture> = Arb.bind(Arb.int(0, 255), captures, captures) { exit, out, err -> Capture(exit, out, err) }

    private fun mapper(capture: Capture): ResultToEnvMapper {
        Files.writeString(stdOutFile, capture.stdOut)
        Files.writeString(stdErrFile, capture.stdErr)
        val result = TestFixtures.mockCommandResult(exitCode = capture.exitCode, stdOut = stdOutFile, stdErr = stdErrFile)
        return ResultToEnvMapper(result, LocalFileOperations())
    }

    /** An agent whose one command captures its result into [envName], the shape production validates at load. */
    private fun agentWithCapture(envName: String) =
        Agent(
            name = "capture_probe",
            commands =
                listOf(
                    Command.Cmd(
                        cmd = listOf("echo", "hi"),
                        timeout = 60,
                        resultEnvParam =
                            listOf(
                                ResultEnvParam(src = SrcType.STD_OUT, envName = envName, transformer = ResultTransformer.Pass),
                            ),
                    ),
                ),
        )

    @Test
    fun `the generated parameter names are the ones the agent validator admits`() {
        runTest {
            checkAll(200, envNames) { name ->
                val errors = mutableListOf<String>()
                assertTrue(
                    inputChecks.checkCommandBindings(agentWithCapture(name), errors),
                    "'$name' must be admissible: $errors",
                )
                assertFalse(ReservedEnvNames.isReserved(name), "'$name' must not be a reserved name")
            }
        }
    }

    @Test
    fun `every emitted key is a name the mapper was given and none is reserved`() {
        runTest {
            checkAll(300, params, captures3) { paramList, capture ->
                val env = mapper(capture).mapToEnv(paramList)
                val given = paramList.map { it.envName }.toSet()

                assertTrue(env.keys.all { it in given }, "mapToEnv emitted a key it was not given: ${env.keys - given}")
                val reserved = env.keys.filter { ReservedEnvNames.isReserved(it) }
                assertTrue(reserved.isEmpty(), "mapToEnv emitted a reserved env name: $reserved")
            }
        }
    }

    @Test
    fun `a Pass param returns its captured source verbatim`() {
        runTest {
            checkAll(200, params, captures3) { paramList, capture ->
                val env = mapper(capture).mapToEnv(paramList)
                // A name used by more than one param is overwritten by the later one; skip those.
                val unique = paramList.groupBy { it.envName }.filterValues { it.size == 1 }.keys

                paramList.filter { it.transformer is ResultTransformer.Pass && it.envName in unique }.forEach { param ->
                    val expected =
                        when (param.src) {
                            SrcType.STD_OUT -> capture.stdOut
                            SrcType.STD_ERR -> capture.stdErr
                            SrcType.RESULT_CODE -> capture.exitCode.toString()
                        }
                    assertEquals(expected, env[param.envName], "a Pass param must return its source verbatim")
                }
            }
        }
    }

    /** An ordinary path over a document of this shape: field access, index, wildcard, `==` and `=~` filters. */
    private val objectPaths: Arb<String> =
        Arb.element(
            "$.name",
            "$.items[0].s",
            "$.items[*].n",
            "$.items[?(@.n == 2)].s",
            "$.items[?(@.s =~ /a.*/)].s",
            "$..s",
            "$.missing",
            "$.items[9].s",
        )

    /** Array-root paths, for the array a NDJSON stream is re-assembled into. */
    private val arrayPaths: Arb<String> =
        Arb.element(
            "$[0].name",
            "$[1].items[0].n",
            "$[*].name",
            "$[?(@.name == 'doc-a')].name",
            "$[?(@.name =~ /doc-.*/)].name",
            "$[4].name",
        )

    // The bound must not change what an evaluation finds: a value the bounded mapper maps is the value the same
    // path returns unbounded, and a path that finds nothing is absent either way (ADR-0047 rule 4).
    @Test
    fun `an ordinary path over a generated JSON document maps as an unbounded evaluation does`() {
        runTest {
            checkAll(200, document, objectPaths) { doc, path ->
                val capture = Capture(exitCode = 0, stdOut = doc.toString(), stdErr = "")
                assertEquals(
                    unboundedValue(doc.toString(), path),
                    mapper(capture).mapToEnv(listOf(jsonPathParam(path)))["MAPPED"],
                    "the bounded evaluation of '$path' must match the unbounded one",
                )
            }
        }
    }

    // A NDJSON capture is re-assembled into an event array, so the same property holds over array-root paths.
    @Test
    fun `an ordinary path over a generated NDJSON document maps as an unbounded evaluation does`() {
        runTest {
            checkAll(200, document, document, arrayPaths) { first, second, path ->
                val events = JsonArray(listOf(first, second))
                val capture = Capture(exitCode = 0, stdOut = "$first\n$second", stdErr = "")
                assertEquals(
                    unboundedValue(events.toString(), path),
                    mapper(capture).mapToEnv(listOf(jsonPathParam(path)))["MAPPED"],
                    "the bounded evaluation of '$path' must match the unbounded one",
                )
            }
        }
    }

    /** The value an unbounded evaluation of [path] yields, or `null` when the path finds nothing. */
    private fun unboundedValue(
        document: String,
        path: String,
    ): String? =
        try {
            jsonPathText(JsonPath.parse(document).read<Any>(path))
        } catch (_: PathNotFoundException) {
            null
        }

    private fun jsonPathParam(path: String) =
        ResultEnvParam(src = SrcType.STD_OUT, envName = "MAPPED", transformer = ResultTransformer.JsonPath(path))
}
