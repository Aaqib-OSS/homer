package homer.app.services

import homer.app.infra.FileOperations
import homer.app.infra.LocalFileOperations
import homer.app.models.ExecutionInfo
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.ResultEnvParam
import homer.app.models.ResultRef
import homer.app.models.ResultTransformer
import homer.app.models.SrcType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContinuationResultReaderTest {
    private val processManager = mockk<ProcessManager>(relaxed = true)
    private val resultTokenService = mockk<ResultTokenService>(relaxed = true)

    private val answerTransformer = ResultEnvParam(SrcType.STD_OUT, "RESULT", ResultTransformer.JsonPath("$.answer"))

    private fun reader(fileOperations: FileOperations = LocalFileOperations()) =
        ContinuationResultReader(processManager, resultTokenService, LoggerFactory.getLogger("t"), fileOperations)

    /** The watched run's last execution and the artifacts dir its relative paths resolve against. */
    private fun watched(
        id: Int = 42,
        dir: Path?,
        stdOut: Path? = Path.of("cmd_0.out"),
    ) {
        coEvery { processManager.getProcessExecutions(id) } returns
            listOf(ExecutionInfo("cmd", 0, 1, 0, stdOut, Path.of("cmd_0.err"), null))
        coEvery { processManager.getProcessInfo(id) } returns
            ProcessInfo(id = id, status = ProcessStatus.FINISHED, agentName = "h", artifactsDir = dir)
    }

    @Test
    fun `extractResult is empty without a transformer or a recorded execution`() =
        runTest {
            assertNull(reader().extractResult(42, null, "h").result)

            coEvery { processManager.getProcessExecutions(42) } returns emptyList()
            assertNull(reader().extractResult(42, answerTransformer, "h").result)
        }

    @Test
    fun `extractResult maps the transformer over the last execution's stdout`(
        @TempDir dir: Path,
    ) = runTest {
        dir.resolve("cmd_0.out").writeText("""{"answer":"yes"}""")
        watched(dir = dir)

        val extracted = reader().extractResult(42, answerTransformer, "h")

        assertEquals("yes", extracted.result)
        assertNull(extracted.ref)
        assertTrue(!extracted.tooLarge)
    }

    // The persisted stdOut is attacker-written: only a link-free regular child of an unlinked
    // artifacts dir is read. See ADR-0070 (CWE-22, CWE-59).
    @Test
    fun `extractResult reads nothing through a linked or escaping stdout path`(
        @TempDir tmp: Path,
    ) = runTest {
        val real = Files.createDirectory(tmp.resolve("real"))
        real.resolve("cmd_0.out").writeText("""{"answer":"yes"}""")
        val linkedDir = Files.createSymbolicLink(tmp.resolve("linked"), real)
        watched(dir = linkedDir)
        assertNull(reader().extractResult(42, answerTransformer, "h").result)

        val dir = Files.createDirectory(tmp.resolve("artifacts"))
        Files.createDirectory(tmp.resolve("other")).resolve("cmd_0.out").writeText("""{"answer":"yes"}""")
        watched(dir = dir, stdOut = Path.of("../other/cmd_0.out"))
        assertNull(reader().extractResult(42, answerTransformer, "h").result)

        val outside = tmp.resolve("outside.json").also { it.writeText("""{"answer":"yes"}""") }
        Files.createSymbolicLink(dir.resolve("cmd_0.out"), outside)
        watched(dir = dir)
        assertNull(reader().extractResult(42, answerTransformer, "h").result)
    }

    @Test
    fun `extractResult is empty when the stdout file is missing`(
        @TempDir dir: Path,
    ) = runTest {
        watched(dir = dir)

        assertNull(reader().extractResult(42, answerTransformer, "h").result)
    }

    @Test
    fun `extractResult stops the read at the inline byte cap`(
        @TempDir dir: Path,
    ) = runTest {
        dir.resolve("cmd_0.out").writeText("""{"answer":"yes"}""")
        watched(dir = dir)
        val files = mockk<FileOperations>()
        every { files.fileSize(any()) } returns 10L
        every { files.readTextBounded(any(), any()) } returns """{"answer":"yes"}"""

        reader(files).extractResult(42, answerTransformer, "h")

        verify { files.readTextBounded(dir.resolve("cmd_0.out"), ContinuationResultReader.MAX_RESULT_BYTES) }
    }

    @Test
    fun `extractResult maps a result of exactly the inline cap`(
        @TempDir dir: Path,
    ) = runTest {
        val json = """{"answer":"yes"}"""
        val pad = " ".repeat((ContinuationResultReader.MAX_RESULT_BYTES - json.length).toInt())
        dir.resolve("cmd_0.out").writeText(json + pad)
        watched(dir = dir)

        val extracted = reader().extractResult(42, answerTransformer, "h")

        assertEquals("yes", extracted.result)
        assertNull(extracted.ref)
        assertTrue(!extracted.tooLarge)
    }

    @Test
    fun `extractResult resumes an over-cap result by reference with a minted token`(
        @TempDir dir: Path,
    ) = runTest {
        val size = ContinuationResultReader.MAX_RESULT_BYTES + 1
        dir.resolve("cmd_0.out").writeText("x".repeat(size.toInt()))
        watched(dir = dir)
        coEvery { resultTokenService.mint(42, "cmd_0.out", answerTransformer, size, "h") } returns "tok-xyz"

        val extracted = reader().extractResult(42, answerTransformer, "h")

        assertNull(extracted.result)
        assertEquals(ResultRef(42, "cmd_0.out", "tok-xyz", size), extracted.ref)
        assertTrue(!extracted.tooLarge)
    }

    // Past the transform cap a ref could never be redeemed — the fetch endpoint answers 413 — so no
    // token is minted and the payload is marked instead. See ADR-0025.
    @Test
    fun `extractResult past the transform cap mints no token and marks the result too large`(
        @TempDir dir: Path,
    ) = runTest {
        dir.resolve("cmd_0.out").toFile().writeBytes(ByteArray((RESULT_TRANSFORM_MAX_BYTES + 1).toInt()))
        watched(dir = dir)

        val extracted = reader().extractResult(42, answerTransformer, "h")

        assertNull(extracted.result)
        assertNull(extracted.ref)
        assertTrue(extracted.tooLarge)
        coVerify(exactly = 0) { resultTokenService.mint(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `buildResumePayload carries the status, the result and the reference forms`() =
        runTest {
            val inline =
                Json
                    .parseToJsonElement(
                        reader().buildResumePayload(ProcessStatus.FINISHED, 42, ContinuationResultReader.ExtractedResult("yes", null)),
                    ).jsonObject
            assertEquals("FINISHED", inline.getValue("status").jsonPrimitive.content)
            assertEquals("42", inline.getValue("processId").jsonPrimitive.content)
            assertEquals("yes", inline.getValue("result").jsonPrimitive.content)
            assertNull(inline["resultRef"])

            val byRef =
                Json
                    .parseToJsonElement(
                        reader().buildResumePayload(
                            ProcessStatus.KILLED,
                            42,
                            ContinuationResultReader.ExtractedResult(null, ResultRef(42, "cmd_0.out", "tok", 9)),
                        ),
                    ).jsonObject
            assertTrue(byRef.getValue("result") is JsonNull)
            assertEquals(
                "tok",
                byRef
                    .getValue("resultRef")
                    .jsonObject
                    .getValue("token")
                    .jsonPrimitive.content,
            )

            val tooLarge =
                Json
                    .parseToJsonElement(
                        reader().buildResumePayload(
                            ProcessStatus.FAILED,
                            42,
                            ContinuationResultReader.ExtractedResult(null, null, tooLarge = true),
                        ),
                    ).jsonObject
            assertEquals("true", tooLarge.getValue("resultTooLarge").jsonPrimitive.content)
            assertNotNull(tooLarge["result"])
        }
}
