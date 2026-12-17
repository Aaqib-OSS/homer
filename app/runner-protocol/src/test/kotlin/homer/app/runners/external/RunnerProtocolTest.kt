package homer.app.runners.external

import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What `runnerProtocolJson` accepts from the far side of the wire and what it refuses (ADR-0066). */
class RunnerProtocolTest {
    @Test
    fun `an unknown field is ignored so a newer peer is not a 400`() {
        assertEquals(
            "op-3",
            runnerProtocolJson.decodeFromString(OpResult.serializer(), """{"opId":"op-3","future":1}""").opId,
        )
        assertEquals(
            "op-3",
            runnerProtocolJson.decodeFromString(RunnerOp.serializer(), """{"type":"cancel","opId":"op-3","future":1}""").opId,
        )
    }

    @Test
    fun `an unknown op type is refused`() {
        assertFailsWith<SerializationException> {
            runnerProtocolJson.decodeFromString(RunnerOp.serializer(), """{"type":"teleport","opId":"op-3"}""")
        }
    }

    @Test
    fun `a malformed payload is refused`() {
        assertFailsWith<SerializationException> {
            runnerProtocolJson.decodeFromString(RunnerOp.serializer(), """{"opId":""")
        }
        assertFailsWith<SerializationException> {
            runnerProtocolJson.decodeFromString(OpResult.serializer(), """{"opId":"op-3","exitCode":"zero"}""")
        }
    }

    @Test
    fun `an old-format cmd decodes without the interrupt grace`() {
        val older =
            runnerProtocolJson.decodeFromString(
                RunnerOp.serializer(),
                """{"type":"cmd","opId":"op-3","argv":["sh"],"env":{},"stdin":null,"timeoutMs":1000,"cwd":"/r"}""",
            )
        assertEquals(RunnerOp.Cmd("op-3", listOf("sh"), emptyMap(), null, 1_000, "/r"), older)
        assertNull((older as RunnerOp.Cmd).interruptGraceSeconds)
        assertEquals(
            RunnerOp.Interrupt("op-3"),
            runnerProtocolJson.decodeFromString(RunnerOp.serializer(), """{"type":"interrupt","opId":"op-3"}"""),
        )
    }

    @Test
    fun `optional fields keep their defaults`() {
        assertEquals(null, runnerProtocolJson.decodeFromString(NextRequest.serializer(), "{}").completed)
        val reg = runnerProtocolJson.decodeFromString(RegisterInstanceRequest.serializer(), """{"tags":["linux"]}""")
        assertEquals(1, reg.concurrency)
        assertNull(reg.name)
        val result = runnerProtocolJson.decodeFromString(OpResult.serializer(), """{"opId":"op-3","exitCode":0}""")
        assertEquals(OpResult(opId = "op-3", exitCode = 0), result)
        assertTrue(result.ok)
        assertNull(result.stdoutChunks)
        assertNull(result.stderrChunks)
    }

    @Test
    fun `ids are 32 hex characters and unique`() {
        val ids = (1..100).map { RunnerProtocol.newId() }.toSet()
        assertEquals(100, ids.size)
        ids.forEach { assertTrue(Regex("^[0-9a-f]{32}$").matches(it), it) }
    }
}
