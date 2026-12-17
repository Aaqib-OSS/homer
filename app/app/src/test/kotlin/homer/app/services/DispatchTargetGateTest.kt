package homer.app.services

import homer.app.exceptions.AgentNotDispatchableException
import homer.app.exceptions.DispatchAgentNotFoundException
import homer.app.exceptions.ValidationException
import homer.app.fixtures.AgentFixtures
import homer.app.infra.AgentInputResolver
import homer.app.models.AgentDispatchConfig
import homer.app.models.DispatchRegistration
import homer.app.models.Param
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.services.QuestionsService.Question
import homer.app.services.QuestionsService.QuestionStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DispatchTargetGateTest {
    private val agents = mockk<AgentsService>()
    private val inputResolver = mockk<AgentInputResolver>(relaxed = true)
    private val processManager = mockk<ProcessManager>(relaxed = true)
    private val authorizer =
        mockk<Authorizer>().also {
            every { it.canDispatchHop(any(), any(), any()) } returns true
        }

    private val dispatchable =
        AgentFixtures.simpleAgent(name = "h").copy(dispatch = AgentDispatchConfig(enabled = true))

    /** The gate over [resolver]; the satisfiability case below passes a real one. */
    private fun gate(resolver: AgentInputResolver = inputResolver) =
        DispatchTargetGate(authorizer, agents, resolver, processManager, LoggerFactory.getLogger("t"))

    private suspend fun check(
        ttlSec: Int = 60,
        params: Map<String, String> = emptyMap(),
        answerParam: String = "answer",
    ): String? =
        gate()
            .check(DispatchRegistration(7, "h", answerParam, params, ttlSec), "asker", ttlSec, "Dispatch")
            .owner

    @Test
    fun `check refuses an unauthorized hop as an unknown agent`() =
        runTest {
            every { agents.agents } returns mapOf("h" to dispatchable)
            every { authorizer.canDispatchHop(any(), any(), any()) } returns false

            // The unknown-agent exception, not a distinct denial: agent code cannot probe which
            // agents exist. See ADR-0047 rule 3, ADR-0039.
            assertFailsWith<DispatchAgentNotFoundException> { check() }
        }

    @Test
    fun `check refuses a target that is not opted in`() =
        runTest {
            every { agents.agents } returns mapOf("h" to dispatchable.copy(dispatch = null))

            assertFailsWith<AgentNotDispatchableException> { check() }
        }

    @Test
    fun `check refuses a required input the params and the answer cannot satisfy`() =
        runTest {
            val target =
                dispatchable.copy(
                    inputs = listOf(Param(paramName = "ticket", envName = "TICKET_ID", required = true)),
                )
            every { agents.agents } returns mapOf("h" to target)

            val refused =
                assertFailsWith<ValidationException> {
                    DispatchTargetGate(authorizer, agents, AgentInputResolver(), processManager, LoggerFactory.getLogger("t"))
                        .check(DispatchRegistration(7, "h", "answer", emptyMap(), 60), "asker", 60, "Dispatch")
                }

            assertEquals("params", refused.field)
        }

    // ADR-0021: the ttl is refused on the non-positive side of the boundary only.
    @Test
    fun `check refuses a non-positive ttl and accepts the boundary`() =
        runTest {
            every { agents.agents } returns mapOf("h" to dispatchable)
            coEvery { processManager.getProcessInfo(7) } returns null

            assertEquals("ttlSec", assertFailsWith<ValidationException> { check(ttlSec = 0) }.field)
            assertNull(check(ttlSec = 1))
        }

    @Test
    fun `check returns the origin run's owner for the row to record`() =
        runTest {
            every { agents.agents } returns mapOf("h" to dispatchable)
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker", owner = "alice")

            assertEquals("alice", check())
        }

    // ADR-0052: the answer is served under the registration snapshot's flags, and a row or target
    // that can no longer be read fails closed rather than serving the value.
    @Test
    fun `maskedAnswer masks a snapshotted secret answer and leaves a plain question alone`() {
        val masked =
            Dispatch(
                id = 5,
                questionId = "q1",
                status = DispatchStatus.PENDING,
                agentName = "h",
                answerParam = "answer",
                params = emptyMap(),
                originProcessId = 7,
                originAgentName = "asker",
                expiresAt = null,
                createdAt = 1,
                secretParamNames = setOf("answer"),
            )
        val bound = question(dispatchBound = true, answer = "s3cret")

        every { agents.agents } returns mapOf("h" to dispatchable)
        assertEquals("***", gate().maskedAnswer(bound, masked))
        assertEquals("***", gate().maskedAnswer(bound, null))
        assertEquals("plain", gate().maskedAnswer(question(dispatchBound = false, answer = "plain"), masked))
    }

    private fun question(
        dispatchBound: Boolean,
        answer: String?,
    ): Question =
        Question(
            id = "q1",
            processId = 7,
            agentName = "asker",
            text = "q",
            status = QuestionStatus.ANSWERED,
            answer = answer,
            createdAt = 1,
            dispatchBound = dispatchBound,
        )

    /** The target's own flags mask the answer even when the registration snapshot missed it. */
    @Test
    fun `maskedAnswer masks an answer the target's current definition declares secret`() {
        val target =
            dispatchable.copy(
                inputs = listOf(Param(paramName = "answer", envName = "ANSWER", secret = true)),
            )
        every { agents.agents } returns mapOf("h" to target)
        val row =
            Dispatch(
                id = 5,
                questionId = "q1",
                status = DispatchStatus.PENDING,
                agentName = "h",
                answerParam = "answer",
                params = emptyMap(),
                originProcessId = 7,
                originAgentName = "asker",
                expiresAt = null,
                createdAt = 1,
            )

        assertEquals("***", gate().maskedAnswer(question(dispatchBound = true, answer = "s3cret"), row))
    }
}
