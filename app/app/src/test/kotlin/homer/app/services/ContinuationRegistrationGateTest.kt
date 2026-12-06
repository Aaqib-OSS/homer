package homer.app.services

import homer.app.config.ContinuationTuning
import homer.app.exceptions.AgentNotDispatchableException
import homer.app.exceptions.DispatchAgentNotFoundException
import homer.app.exceptions.QuestionsClosedForProcessException
import homer.app.exceptions.ValidationException
import homer.app.fixtures.AgentFixtures
import homer.app.infra.AgentInputResolver
import homer.app.models.Agent
import homer.app.models.AgentDispatchConfig
import homer.app.models.DispatchConfig
import homer.app.models.Param
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContinuationRegistrationGateTest {
    private val questions = mockk<QuestionsService>()
    private val agents = mockk<AgentsService>()
    private val authorizer = mockk<Authorizer>()
    private val processManager = mockk<ProcessManager>()

    private val logger = LoggerFactory.getLogger("t")

    private val target =
        AgentFixtures.simpleAgent(name = "h").copy(
            dispatch = AgentDispatchConfig(enabled = true),
            inputs = listOf(Param(paramName = "token", envName = "API_TOKEN", secret = true)),
        )

    private fun gate(
        resolver: AgentInputResolver = mockk(relaxed = true),
        config: DispatchConfig = DispatchConfig(),
    ) = ContinuationRegistrationGate(
        DispatchTargetGate(authorizer, agents, resolver, processManager, logger),
        questions,
        agents,
        authorizer,
        ContinuationTuning(config, { 1000L }),
    )

    /**
     * A live origin registered as `asker`, with [origin] as the row the shared gate reads, and `h` as an
     * authorized, dispatchable target.
     */
    private fun registered(
        target: Agent = this.target,
        origin: ProcessInfo? = null,
    ) {
        every { questions.registrationFor(7) } returns QuestionsService.Registration("asker", closed = false)
        every { authorizer.canDispatchHop(null, "asker", "h") } returns true
        every { agents.agents } returns mapOf("h" to target)
        coEvery { processManager.getProcessInfo(7) } returns origin
    }

    @Test
    fun `validate rejects a registration whose origin is closed`() =
        runTest {
            every { questions.registrationFor(7) } returns QuestionsService.Registration("asker", closed = true)

            assertFailsWith<QuestionsClosedForProcessException> {
                gate().check(7, "h", "resume", emptyMap(), null)
            }
        }

    // An unauthorized hop answers as an unknown agent, so agent code cannot probe which agents exist.
    @Test
    fun `validate rejects a hop that is not authorized`() =
        runTest {
            registered()
            every { authorizer.canDispatchHop(null, "asker", "h") } returns false

            assertFailsWith<DispatchAgentNotFoundException> {
                gate().check(7, "h", "resume", emptyMap(), null)
            }
        }

    @Test
    fun `validate rejects a target that is not opted in as a dispatch target`() =
        runTest {
            registered(target.copy(dispatch = null))

            assertFailsWith<AgentNotDispatchableException> {
                gate().check(7, "h", "resume", emptyMap(), null)
            }
        }

    @Test
    fun `validate rejects a target whose required input no param satisfies`() =
        runTest {
            // A real resolver: the point is the registration-time satisfiability check itself.
            val required = target.copy(inputs = listOf(Param(paramName = "ticket", envName = "TICKET_ID", required = true)))
            registered(required)

            val refused =
                assertFailsWith<ValidationException> {
                    gate(AgentInputResolver()).check(7, "h", "resume", mapOf("other" to "x"), null)
                }
            assertEquals("params", refused.field)
        }

    @Test
    fun `validate rejects a non-positive ttl and accepts the positive boundary`() =
        runTest {
            registered()

            val zero = assertFailsWith<ValidationException> { gate().check(7, "h", "resume", emptyMap(), 0) }
            assertEquals("ttlSec", zero.field)

            // No caller ttl falls back to the configured default, which is positive.
            gate().check(7, "h", "resume", emptyMap(), null)
            gate().check(7, "h", "resume", emptyMap(), 1)
        }

    @Test
    fun `validateJoin rejects an empty sub list and one over maxJoinSubs`() =
        runTest {
            registered()

            val empty = assertFailsWith<ValidationException> { gate().validateJoin(7, "h", emptyList(), "resume", emptyMap(), null) }
            assertEquals("subs", empty.field)

            val over =
                assertFailsWith<ValidationException> {
                    gate(
                        config = DispatchConfig(maxJoinSubs = 2),
                    ).validateJoin(7, "h", listOf("h", "h", "h"), "resume", emptyMap(), null)
                }
            assertEquals("subs", over.field)
        }

    // Every sub's hop is re-checked against the origin's agent, so a join cannot fan out to an
    // agent the origin may not dispatch to. See ADR-0026.
    @Test
    fun `validateJoin checks every sub's own hop`() =
        runTest {
            registered()
            every { authorizer.canDispatchHop(null, "asker", "other") } returns false

            assertFailsWith<DispatchAgentNotFoundException> {
                gate().validateJoin(7, "h", listOf("h", "other"), "resume", emptyMap(), null)
            }
        }

    // The target's `secret: true` names are snapshotted at registration, since the definition may be
    // edited before the fire; a flipped flag must not expose a stored value. See ADR-0052.
    @Test
    fun `pendingContinuation snapshots the target's secret flags and counts the ttl from now`() =
        runTest {
            registered(
                origin = ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker", owner = "alice"),
            )
            every { authorizer.canDispatchHop("alice", "asker", "h") } returns true

            val row =
                gate(config = DispatchConfig(defaultTtlSec = 60)).pendingContinuation(
                    originProcessId = 7,
                    target = "h",
                    params = emptyMap(),
                    resumeParam = "resume",
                    ttlSec = null,
                )

            assertEquals(setOf("API_TOKEN"), row.secretInputKeys)
            assertEquals(setOf("token"), row.secretParamNames)
            assertEquals(1000L, row.createdAt)
            assertEquals(1060L, row.expiresAt)
            assertEquals("alice", row.owner)
            assertEquals("asker", row.originAgentName)
            assertEquals(ContinuationStatus.PENDING, row.status)
        }
}
