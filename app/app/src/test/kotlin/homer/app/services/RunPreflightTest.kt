package homer.app.services

import homer.app.exceptions.InvocationCycleDetectedException
import homer.app.exceptions.InvocationDepthExceededException
import homer.app.fixtures.AgentFixtures
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Unit tests for the refusals every start runs before a run exists: the order of the cycle, depth,
 * cost-cap and cooldown checks, and which of them an agent's commands select (ADR-0008, ADR-0007).
 */
class RunPreflightTest {
    private val costMeter = mockk<CostMeter>(relaxed = true)
    private val cooldownGate = mockk<CooldownGate>(relaxed = true)
    private val preflight = RunPreflight(maxInvocationDepth = 3, costMeter = costMeter, cooldownGate = cooldownGate)

    @AfterEach
    fun teardown() = unmockkAll()

    @Test
    fun `check refuses a chain that already names the agent before any later check`() =
        runTest {
            val agent = AgentFixtures.claudeAgent(name = "b")

            val refused = assertFailsWith<InvocationCycleDetectedException> { preflight.check(agent, listOf("a", "b")) }

            assertEquals("b", refused.agentName)
            coVerify(exactly = 0) { costMeter.checkCaps(any()) }
            coVerify(exactly = 0) { cooldownGate.check(any(), null) }
        }

    @Test
    fun `check refuses a chain whose next hop passes the depth cap`() =
        runTest {
            val agent = AgentFixtures.claudeAgent()

            assertFailsWith<InvocationDepthExceededException> { preflight.check(agent, listOf("a", "b", "c")) }
            preflight.check(agent, listOf("a", "b"))
        }

    @Test
    fun `check caps cost only for an agent that can spend`() =
        runTest {
            val llmAgent = AgentFixtures.claudeAgent(name = "llm")
            val plainAgent = AgentFixtures.simpleAgent(name = "plain")

            preflight.check(llmAgent, emptyList())
            preflight.check(plainAgent, emptyList())

            coVerify { costMeter.checkCaps("llm") }
            coVerify(exactly = 0) { costMeter.checkCaps("plain") }
        }

    @Test
    fun `check leaves the cooldown to the keyed check when asked to`() =
        runTest {
            val agent = AgentFixtures.simpleAgent()

            preflight.check(agent, emptyList(), withCooldown = false)
            coVerify(exactly = 0) { cooldownGate.check(any(), any()) }

            preflight.check(agent, emptyList())
            coVerify { cooldownGate.check(agent, null) }
        }

    @Test
    fun `checkKeyedCooldown hands the rendered key to the gate`() =
        runTest {
            val agent = AgentFixtures.simpleAgent()

            preflight.checkKeyedCooldown(agent, "key-1")

            coVerify { cooldownGate.check(agent, "key-1") }
        }
}
