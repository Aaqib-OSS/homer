package homer.app.services

import homer.app.config.DispatchTuning
import homer.app.exceptions.AgentNotDispatchableException
import homer.app.exceptions.DispatchAgentNotFoundException
import homer.app.exceptions.DispatchNotPendingException
import homer.app.exceptions.QuestionsClosedForProcessException
import homer.app.exceptions.TooManyPendingDispatchesException
import homer.app.exceptions.ValidationException
import homer.app.infra.AgentInputResolver
import homer.app.models.Agent
import homer.app.models.AgentContinuationConfig
import homer.app.models.AgentDispatchConfig
import homer.app.models.Command
import homer.app.models.DispatchConfig
import homer.app.models.DispatchRegistration
import homer.app.models.Param
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.QuestionsConfig
import homer.app.services.persistence.DispatchRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DispatchRecordServiceTest {
    private val repo = mockk<DispatchRepository>(relaxed = true)
    private val questions = mockk<QuestionsService>(relaxed = true)
    private val agents = mockk<AgentsService>()
    private val inputResolver = mockk<AgentInputResolver>(relaxed = true)
    private val processManager = mockk<ProcessManager>(relaxed = true)
    private val broadcaster = mockk<ProcessEventBroadcaster>(relaxed = true)
    private val authorizer =
        mockk<Authorizer>().also {
            every { it.canDispatchHop(any(), any(), any()) } returns true
        }

    private fun service(
        config: DispatchConfig = DispatchConfig(),
        questionsConfig: QuestionsConfig = QuestionsConfig(),
    ) = DispatchRecordService(
        repository = repo,
        questionsService = questions,
        targetGate = DispatchTargetGate(authorizer, agents, inputResolver, processManager, LoggerFactory.getLogger("t")),
        broadcaster = broadcaster,
        logger = LoggerFactory.getLogger("t"),
        tuning = DispatchTuning(dispatch = config, questions = questionsConfig, nowSec = { 1000L }),
    )

    @Test
    fun `create rejects when asker registration is closed`() =
        runTest {
            every { questions.registrationFor(7) } returns QuestionsService.Registration("asker", closed = true)
            assertFailsWith<QuestionsClosedForProcessException> {
                service().create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())
            }
        }

    @Test
    fun `create rejects unknown target agent`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            every { agents.agents } returns emptyMap()
            assertFailsWith<DispatchAgentNotFoundException> {
                service().create(DispatchRegistration(7, "missing", "answer", emptyMap(), null), "q", emptyList())
            }
        }

    @Test
    fun `create rejects a non-dispatchable target agent`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            // Both null (no dispatch block) and explicit enabled=false must reject —
            // only enabled=true opts an agent in as a dispatch target.
            val noBlock = mockk<Agent>().also { every { it.dispatch } returns null }
            val disabled = mockk<Agent>().also { every { it.dispatch } returns AgentDispatchConfig(enabled = false) }
            every { agents.agents } returns mapOf("noblock" to noBlock, "disabled" to disabled)
            assertFailsWith<AgentNotDispatchableException> {
                service().create(DispatchRegistration(7, "noblock", "answer", emptyMap(), null), "q", emptyList())
            }
            assertFailsWith<AgentNotDispatchableException> {
                service().create(DispatchRegistration(7, "disabled", "answer", emptyMap(), null), "q", emptyList())
            }
        }

    @Test
    fun `create maps cap rejection to TooManyPendingDispatchesException`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.create(any(), any(), any()) } returns null
            assertFailsWith<TooManyPendingDispatchesException> {
                service(DispatchConfig(maxPending = 1)).create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())
            }
        }

    @Test
    fun `create rejects an answerParam targeting a non-control reserved env name`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)

            // Without this, answerParam is the second injection vector: the operator's
            // answer text would land in the target's PATH.
            assertFailsWith<ValidationException> {
                service().create(DispatchRegistration(7, "h", "PATH", emptyMap(), null), "q", emptyList())
            }
        }

    // `create` enforces the `ask` question contract via `validateQuestionInput`, so a dispatch
    // never registers a question the ask path would refuse.
    @Test
    fun `create refuses question input the questions service rejects and registers nothing`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            val limits = QuestionsConfig()
            // One case per refusal validateQuestionInput raises: blank text, over-limit
            // text, blank option, duplicate options, over-cap option count.
            val refusals =
                listOf(
                    Triple("", emptyList(), "text"),
                    Triple("x".repeat(limits.maxTextLength + 1), emptyList(), "text"),
                    Triple("q", listOf(" "), "options"),
                    Triple("q", listOf("a", "a"), "options"),
                    Triple("q", List(limits.maxOptions + 1) { "o$it" }, "options"),
                )

            for ((text, options, field) in refusals) {
                every { questions.validateQuestionInput(text, options) } throws
                    ValidationException("question input refused", field)
                val refused =
                    assertFailsWith<ValidationException> {
                        service().create(DispatchRegistration(7, "h", "answer", emptyMap(), null), text, options)
                    }
                assertEquals(field, refused.field)
            }
            coVerify(exactly = 0) { repo.create(any(), any(), any()) }
        }

    // ADR-0023: the ttl is refused on the non-positive side of the boundary only, the
    // caller's ttl wins over the configured default, and the expiry is counted from now.
    @Test
    fun `create refuses a non-positive ttl and stores the ttl-derived expiry`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            val stored = slot<Dispatch>()
            coEvery { repo.create(any(), capture(stored), any()) } returns 5

            val zero =
                assertFailsWith<ValidationException> {
                    service().create(DispatchRegistration(7, "h", "answer", emptyMap(), 0), "q", emptyList())
                }
            assertEquals("ttlSec", zero.field)
            coVerify(exactly = 0) { repo.create(any(), any(), any()) }

            // ttlSec = 1 is the accepted side of the boundary.
            service().create(DispatchRegistration(7, "h", "answer", emptyMap(), 1), "q", emptyList())
            assertEquals(1001L, stored.captured.expiresAt)

            // A caller-supplied ttl wins over the default: only that branch can produce
            // 1060 here, since the configured default would store 1300.
            service(DispatchConfig(defaultTtlSec = 300))
                .create(DispatchRegistration(7, "h", "answer", emptyMap(), 60), "q", emptyList())
            assertEquals(1060L, stored.captured.expiresAt)
            service(DispatchConfig(defaultTtlSec = 300))
                .create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())
            assertEquals(1300L, stored.captured.expiresAt)

            // No ttl and the stock config: the dispatch expires after seven days.
            service()
                .create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())
            assertEquals(1000L + 604_800, stored.captured.expiresAt)
        }

    // ADR-0052: the target's `secret: true` names are snapshotted at registration, since the definition
    // may be edited before the fire; a flipped flag must not expose a stored value.
    @Test
    fun `create snapshots the target's secret input names at registration`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val target =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("echo"))),
                    dispatch = AgentDispatchConfig(enabled = true),
                    inputs = listOf(Param(paramName = "token", envName = "API_TOKEN", secret = true)),
                )
            every { agents.agents } returns mapOf("h" to target)
            val stored = slot<Dispatch>()
            coEvery { repo.create(any(), capture(stored), any()) } returns 5

            service().create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())

            assertEquals(setOf("API_TOKEN"), stored.captured.secretInputKeys)
            assertEquals(setOf("token"), stored.captured.secretParamNames)
        }

    @Test
    fun `create accepts the langgraph resume marker as answerParam`() =
        runTest {
            // The LangGraph HITL gate registers its ask-and-dispatch with
            // answerParam=HMR_LG_RESUME — reserved, but a control marker, so it must pass.
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.create(any(), any(), any()) } returns 5

            val result = service().create(DispatchRegistration(7, "h", "HMR_LG_RESUME", emptyMap(), null), "q", emptyList())

            assertEquals(5, result.dispatchId)
        }

    @Test
    fun `create rejects when the target's required input cannot be satisfied by params or answerParam`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("echo"))),
                    dispatch = AgentDispatchConfig(enabled = true),
                    inputs = listOf(Param(paramName = "required_field", envName = "REQ", required = true)),
                )
            every { agents.agents } returns mapOf("h" to agent)
            // Real AgentInputResolver here (not the class's mocked `inputResolver`) so this
            // exercises actual registration-time satisfiability, not just the wiring.
            val service =
                DispatchRecordService(
                    repository = repo,
                    questionsService = questions,
                    targetGate = DispatchTargetGate(authorizer, agents, AgentInputResolver(), processManager, LoggerFactory.getLogger("t")),
                    broadcaster = broadcaster,
                    logger = LoggerFactory.getLogger("t"),
                    tuning = DispatchTuning(nowSec = { 1000L }),
                )
            assertFailsWith<ValidationException> {
                service.create(DispatchRegistration(7, "h", "answer", mapOf("other" to "x"), null), "q", emptyList())
            }
            coVerify(exactly = 0) { repo.create(any(), any(), any()) }
        }

    @Test
    fun `create counts the origin run's stored inputs for an inheriting same-agent target, and not without the flag`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("h", closed = false)
            val inheriting =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("echo"))),
                    dispatch = AgentDispatchConfig(enabled = true),
                    continuation = AgentContinuationConfig(inheritInputs = true),
                    inputs = listOf(Param(paramName = "ticket", envName = "TICKET_ID", required = true)),
                )
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.WORKING,
                    agentName = "h",
                    inputParams = mapOf("TICKET_ID" to "123"),
                )
            coEvery { repo.create(any(), any(), any()) } returns 5
            // A real AgentInputResolver: the point is registration-time satisfiability.
            val service =
                DispatchRecordService(
                    repository = repo,
                    questionsService = questions,
                    targetGate = DispatchTargetGate(authorizer, agents, AgentInputResolver(), processManager, LoggerFactory.getLogger("t")),
                    broadcaster = broadcaster,
                    logger = LoggerFactory.getLogger("t"),
                    tuning = DispatchTuning(nowSec = { 1000L }),
                )

            // The origin run already carries TICKET_ID, so the required input is satisfiable
            // without the caller passing it. ADR-0101.
            every { agents.agents } returns mapOf("h" to inheriting)
            service.create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())
            coVerify(exactly = 1) { repo.create(any(), any(), any()) }

            // The same target with the flag off is unsatisfiable, exactly as before.
            every { agents.agents } returns mapOf("h" to inheriting.copy(continuation = null))
            assertFailsWith<ValidationException> {
                service.create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())
            }
        }

    @Test
    fun `create reports an unauthorized ask-and-dispatch target as not found`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { processManager.getProcessInfo(7) } returns
                mockk(relaxed = true) { every { owner } returns "alice" }
            every { authorizer.canDispatchHop("alice", "asker", "h") } returns false

            assertFailsWith<DispatchAgentNotFoundException> {
                service().create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())
            }
            coVerify(exactly = 0) { repo.create(any(), any(), any()) }
        }

    @Test
    fun `create copies the origin process's owner onto the dispatch row`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { processManager.getProcessInfo(7) } returns
                mockk(relaxed = true) { every { owner } returns "ci" }
            val dispatchSlot = slot<Dispatch>()
            coEvery { repo.create(any(), capture(dispatchSlot), any()) } returns 5

            service().create(DispatchRegistration(7, "h", "answer", emptyMap(), null), "q", emptyList())

            assertEquals("ci", dispatchSlot.captured.owner)
        }

    @Test
    fun `cancel cancels the dispatch and its question atomically and emits expired`() =
        runTest {
            val pending = Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.get(5) } returns pending
            coEvery { repo.cancelWithQuestion(5) } returns pending.copy(status = DispatchStatus.CANCELLED)

            service().cancel(5)

            coVerify { repo.cancelWithQuestion(5) }
            coVerify { broadcaster.emit(ProcessEvent.QuestionExpired(7, "q1")) }
        }

    @Test
    fun `cancel honors the CAS - lost race throws DispatchNotPendingException without emitting`() =
        runTest {
            val pending = Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.get(5) } returnsMany
                listOf(pending, pending.copy(status = DispatchStatus.DISPATCHING))
            coEvery { repo.cancelWithQuestion(5) } returns null

            assertFailsWith<DispatchNotPendingException> { service().cancel(5) }
            coVerify(exactly = 0) { broadcaster.emit(any()) }
        }

    @Test
    fun `cancel rejects a non-pending dispatch`() =
        runTest {
            coEvery { repo.get(5) } returns
                Dispatch(5, "q1", DispatchStatus.DISPATCHED, "h", "answer", emptyMap(), 7, "asker", null, 1)
            assertFailsWith<DispatchNotPendingException> { service().cancel(5) }
            coVerify(exactly = 0) { repo.cancelWithQuestion(any()) }
        }

    @Test
    fun `cancel of a group emits one expired event per member question`() =
        runTest {
            val pending = groupDispatch()
            coEvery { repo.get(5) } returns pending
            coEvery { repo.cancelWithQuestion(5) } returns pending.copy(status = DispatchStatus.CANCELLED)

            service().cancel(5)

            coVerify { broadcaster.emit(ProcessEvent.QuestionExpired(7, "m1")) }
            coVerify { broadcaster.emit(ProcessEvent.QuestionExpired(7, "m2")) }
        }

    @Test
    fun `pruneSettled prunes rows created more than settledRetentionSec before now`() =
        runTest {
            coEvery { repo.pruneSettled(any()) } returns 2
            service(DispatchConfig(settledRetentionSec = 3_600)).pruneSettled()
            coVerify(exactly = 1) { repo.pruneSettled(1000L - 3_600) }
        }

    /** A PENDING GROUP row as [DispatchRepository.get] resolves one, with two member questions. */
    private fun groupDispatch() =
        Dispatch(
            id = 5,
            questionId = DispatchGroupService.GROUP_QUESTION_ID_PREFIX + "sentinel",
            status = DispatchStatus.PENDING,
            agentName = "h",
            answerParam = "answer",
            params = emptyMap(),
            originProcessId = 7,
            originAgentName = "asker",
            expiresAt = null,
            createdAt = 1,
            kind = DispatchKind.GROUP,
            questionIds = listOf("m1", "m2"),
        )
}
