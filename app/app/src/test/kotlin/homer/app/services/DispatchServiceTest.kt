package homer.app.services

import homer.app.config.DispatchTuning
import homer.app.exceptions.AgentNotDispatchableException
import homer.app.exceptions.CostCapExceededException
import homer.app.exceptions.DispatchAgentNotFoundException
import homer.app.exceptions.DispatchGroupAnswersTooLargeException
import homer.app.exceptions.QuestionsClosedForProcessException
import homer.app.exceptions.ServerDrainingException
import homer.app.exceptions.ValidationException
import homer.app.infra.AgentInputResolver
import homer.app.models.Agent
import homer.app.models.AgentContinuationConfig
import homer.app.models.AgentDispatchConfig
import homer.app.models.Command
import homer.app.models.DispatchConfig
import homer.app.models.Param
import homer.app.models.ParamSource
import homer.app.models.ParamType
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.RunStartRequest
import homer.app.models.Transformer
import homer.app.redactInputParams
import homer.app.services.persistence.DispatchRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DispatchServiceTest {
    private val repo = mockk<DispatchRepository>(relaxed = true)
    private val questions = mockk<QuestionsService>(relaxed = true)
    private val agents = mockk<AgentsService>()
    private val runStarter = mockk<AgentRunStarter>()
    private val inputResolver = mockk<AgentInputResolver>(relaxed = true)
    private val processManager = mockk<ProcessManager>(relaxed = true)
    private val broadcaster = mockk<ProcessEventBroadcaster>(relaxed = true)

    /**
     * The group fire gate. Relaxed, so it reports "not every member answered" by default
     * ([DispatchGroupService.aggregateAnswers] returns null) — the group tests stub it.
     */
    private val groupService = mockk<DispatchGroupService>(relaxed = true)
    private val authorizer =
        mockk<Authorizer>().also {
            every { it.canDispatchHop(any(), any(), any()) } returns true
            // The fire paths gate the derived flow root on the fired run owner's
            // visibility; the denial case has its own test below.
            every { it.canSee(any(), any(), any()) } returns true
        }

    private fun service(config: DispatchConfig = DispatchConfig()) =
        DispatchService(
            repository = repo,
            questionsService = questions,
            groupService = groupService,
            derivedRunStarter =
                DerivedRunStarter(agents, authorizer, runStarter, inputResolver, processManager, LoggerFactory.getLogger("t")),
            logger = LoggerFactory.getLogger("t"),
            tuning = DispatchTuning(dispatch = config, nowSec = { 1000L }),
        )

    /** The same service over a real resolver, so the fire's input resolution really runs. */
    private fun serviceWith(
        resolver: AgentInputResolver,
        config: DispatchConfig = DispatchConfig(),
    ) = DispatchService(
        repository = repo,
        questionsService = questions,
        groupService = groupService,
        derivedRunStarter =
            DerivedRunStarter(agents, authorizer, runStarter, resolver, processManager, LoggerFactory.getLogger("t")),
        logger = LoggerFactory.getLogger("t"),
        tuning = DispatchTuning(dispatch = config, nowSec = { 1000L }),
    )

    @Test
    fun `fire inherits the origin run's inputs, and the dispatch's own params and answer win`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.name } returns "h"
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agent.continuation } returns AgentContinuationConfig(inheritInputs = true)
            every { agent.effectiveInputs } returns
                listOf(
                    Param(paramName = "ticket", envName = "TICKET_ID"),
                    Param(paramName = "region", envName = "REGION"),
                )
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    id = 5,
                    questionId = "q1",
                    status = DispatchStatus.PENDING,
                    agentName = "h",
                    answerParam = "reply",
                    params = mapOf("ticket" to "own"),
                    originProcessId = 7,
                    originAgentName = "h",
                    expiresAt = null,
                    createdAt = 1,
                )
            coEvery { repo.claim(5) } returns true
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.WORKING,
                    agentName = "h",
                    inputParams = mapOf("TICKET_ID" to "123", "REGION" to "eu"),
                )
            val resolve = slot<RunStartRequest>()
            coEvery {
                runStarter.start(capture(resolve), any(), any(), any())
            } coAnswers
                {
                    resolve.captured.resolveInputs.invoke()
                    99
                }
            val params = slot<Map<String, String>>()
            every { inputResolver.resolveFromParams(capture(params), any(), any(), any()) } returns emptyMap()

            service().fire(questionId = "q1", answer = "us-east")

            // The origin run's stored REGION rides in keyed by its paramName; the dispatch's
            // own `ticket` and the operator's answer both win over the stored values. ADR-0101.
            assertEquals("eu", params.captured["region"])
            assertEquals("own", params.captured["ticket"])
            assertEquals("us-east", params.captured["reply"])
        }

    @Test
    fun `fire unions the origin run's inherited secret keys into the starter's secret snapshot`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.name } returns "h"
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agent.continuation } returns AgentContinuationConfig(inheritInputs = true)
            every { agent.effectiveInputs } returns listOf(Param(paramName = "ticket", envName = "TICKET_ID"))
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", emptyMap(), 7, "h", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.WORKING,
                    agentName = "h",
                    inputParams = mapOf("TICKET_ID" to "123"),
                    secretInputKeys = setOf("SECRET_TOKEN"),
                )
            val secretKeys = slot<Set<String>>()
            coEvery {
                runStarter.start(any(), extraAttributes = any(), extraSecretInputKeys = capture(secretKeys), serverDerivedParent = any())
            } returns 99

            service().fire(questionId = "q1", answer = "us-east")

            // Without this union an inherited `secret: true` value reaches the fired run's
            // status, logs and tags unmasked. ADR-0052, ADR-0101.
            assertEquals(setOf("SECRET_TOKEN"), secretKeys.captured)

            // The flag off inherits nothing: the snapshot is the dispatch's own (none here).
            every { agent.continuation } returns null
            service().fire(questionId = "q1", answer = "us-east")

            assertEquals(emptySet(), secretKeys.captured)
        }

    @Test
    fun `fire fails the dispatch naming the param when the target rejects an inherited value`() =
        runTest {
            // Real resolver: the origin accepted `TICKET_ID` as ANY, the target now declares an integer.
            // The dispatch settles FAILED naming the param, never the value. ADR-0101.
            val strict =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("true"), timeout = 60)),
                    inputs =
                        listOf(
                            Param(paramName = "ticket", envName = "TICKET_ID", src = ParamSource.QUERY, type = ParamType.INT),
                        ),
                    dispatch = AgentDispatchConfig(enabled = true),
                    continuation = AgentContinuationConfig(inheritInputs = true),
                )
            every { agents.agents } returns mapOf("h" to strict)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", emptyMap(), 7, "h", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.FINISHED,
                    agentName = "h",
                    inputParams = mapOf("TICKET_ID" to "not-a-number"),
                )
            val strictService =
                serviceWith(AgentInputResolver())
            // The mocked starter invokes the fire's input resolution, so the real resolver
            // really rejects the inherited value.
            val resolve = slot<RunStartRequest>()
            coEvery {
                runStarter.start(capture(resolve), any(), any(), any())
            } coAnswers
                {
                    resolve.captured.resolveInputs.invoke()
                    99
                }

            val result = strictService.fire(questionId = "q1", answer = "us-east")

            coVerify { repo.markFailed(5, match { it.contains("'ticket'") && !it.contains("not-a-number") }, 1000L) }
            coVerify(exactly = 0) { repo.markDispatched(5, any(), any()) }
            assertEquals(DispatchStatus.FAILED, result?.status)
        }

    @Test
    fun `fire validates an inherited stored value without running its transformer a second time`() =
        runTest {
            // The origin stored SUMMARY post-transformer; transforming it again would reject it. Real
            // resolver, so dropping the fire's skipTransformFor argument fails here. ADR-0101.
            val graph =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("true"), timeout = 60)),
                    inputs =
                        listOf(
                            Param(
                                paramName = "summary",
                                envName = "SUMMARY",
                                src = ParamSource.QUERY,
                                type = ParamType.ANY,
                                transformer = Transformer.JsonPath("$.summary"),
                            ),
                        ),
                    dispatch = AgentDispatchConfig(enabled = true),
                    continuation = AgentContinuationConfig(inheritInputs = true),
                )
            every { agents.agents } returns mapOf("h" to graph)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", emptyMap(), 7, "h", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.FINISHED,
                    agentName = "h",
                    inputParams = mapOf("SUMMARY" to "the subject"),
                )
            val realResolverService =
                serviceWith(AgentInputResolver())
            val resolve = slot<RunStartRequest>()
            coEvery {
                runStarter.start(capture(resolve), any(), any(), any())
            } coAnswers
                {
                    resolve.captured.resolveInputs.invoke()
                    99
                }

            realResolverService.fire(questionId = "q1", answer = "us-east")

            coVerify { repo.markDispatched(5, 99, 1000L) }
            coVerify(exactly = 0) { repo.markFailed(5, any(), any()) }
        }

    @Test
    fun `fire transforms the dispatch's own param of an inherited name as caller-supplied input`() =
        runTest {
            // An own param named like an inherited one wins and is transformed as caller-supplied input,
            // never passed through as a stored value. Real resolver, so the transformer runs. ADR-0101.
            val graph =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("true"), timeout = 60)),
                    inputs =
                        listOf(
                            Param(
                                paramName = "summary",
                                envName = "SUMMARY",
                                src = ParamSource.QUERY,
                                type = ParamType.ANY,
                                transformer = Transformer.JsonPath("$.summary"),
                            ),
                        ),
                    dispatch = AgentDispatchConfig(enabled = true),
                    continuation = AgentContinuationConfig(inheritInputs = true),
                )
            every { agents.agents } returns mapOf("h" to graph)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    5,
                    "q1",
                    DispatchStatus.PENDING,
                    "h",
                    "reply",
                    params = mapOf("summary" to "{\"summary\": \"own raw\"}"),
                    originProcessId = 7,
                    originAgentName = "h",
                    expiresAt = null,
                    createdAt = 1,
                )
            coEvery { repo.claim(5) } returns true
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.FINISHED,
                    agentName = "h",
                    inputParams = mapOf("SUMMARY" to "the subject"),
                )
            val realResolverService =
                serviceWith(AgentInputResolver())
            val resolve = slot<RunStartRequest>()
            var resolved: Map<String, String>? = null
            coEvery {
                runStarter.start(capture(resolve), any(), any(), any())
            } coAnswers
                {
                    resolved = resolve.captured.resolveInputs.invoke()
                    99
                }

            realResolverService.fire(questionId = "q1", answer = "us-east")

            assertEquals("own raw", resolved?.get("SUMMARY"))
            coVerify { repo.markDispatched(5, 99, 1000L) }
        }

    @Test
    fun `fire claims, starts the target run with params plus answer, and marks dispatched`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", mapOf("p1" to "v1"), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery {
                runStarter.start(
                    match {
                        it.agent == agent &&
                            it.invocationChain.isEmpty() &&
                            it.source == "dispatch"
                    },
                    any(),
                    any(),
                    any(),
                )
            } returns
                99

            val result = service().fire(questionId = "q1", answer = "us-east")

            coVerify { repo.claim(5) }
            coVerify { repo.markDispatched(5, 99, 1000L) }
            assertEquals(DispatchStatus.DISPATCHED, result?.status)
            assertEquals(99, result?.dispatchedProcessId)
            assertEquals(1000L, result?.dispatchedAt)
        }

    @Test
    fun `fire links the started run to the dispatch's origin process`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", mapOf("p1" to "v1"), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            service().fire(questionId = "q1", answer = "us-east")

            coVerify {
                runStarter.start(
                    match {
                        it.source == "dispatch" &&
                            it.parentProcessId == 7
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `fire marks the origin as a server-derived parent`() =
        runTest {
            // The origin is the run that asked for this dispatch: while it is still WORKING the
            // fired start is part of admitted work and does not park at the gate. ADR-0092.
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", mapOf("p1" to "v1"), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            service().fire(questionId = "q1", answer = "us-east")

            coVerify {
                runStarter.start(
                    match {
                        it.source == "dispatch" &&
                            it.parentProcessId == 7
                    },
                    extraAttributes = any(),
                    extraSecretInputKeys = any(),
                    serverDerivedParent = true,
                )
            }
        }

    @Test
    fun `dispatchNow marks the origin as a server-derived parent`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            service().dispatchNow(originProcessId = 7, agent = "h", params = emptyMap())

            coVerify {
                runStarter.start(
                    match {
                        it.source == "dispatch" &&
                            it.parentProcessId == 7
                    },
                    extraAttributes = any(),
                    extraSecretInputKeys = any(),
                    serverDerivedParent = true,
                )
            }
        }

    @Test
    fun `fire joins the origin process's flow`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", mapOf("p1" to "v1"), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99
            // The asker is a segment of the flow rooted at 3: the fired run joins that flow. The gate
            // reads the root row to check the owner's visibility, so it must resolve too.
            coEvery { processManager.getProcessInfo(3) } returns
                ProcessInfo(id = 3, status = ProcessStatus.WORKING, agentName = "asker")
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.WORKING,
                    agentName = "asker",
                    parentProcessId = 1,
                    rootProcessId = 3,
                )

            service().fire(questionId = "q1", answer = "us-east")

            coVerify { runStarter.start(match { it.rootProcessId == 3 }, any(), any(), any()) }
        }

    @Test
    fun `fire drops the derived root when the fired run's owner cannot see the root row`() =
        runTest {
            // CWE-200: a flow root the dispatch's owner cannot see must not reach the new row, its
            // HMR_ROOT_PROCESS_ID env or its span; the run is stored rootless.
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", mapOf("p1" to "v1"), 7, "asker", null, 1, owner = "ci")
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99
            // The flow root runs an agent the dispatch owner holds no grant on — the
            // derived id is dropped.
            coEvery { processManager.getProcessInfo(3) } returns
                ProcessInfo(id = 3, status = ProcessStatus.WORKING, agentName = "asker", owner = "alice")
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.WORKING,
                    agentName = "asker",
                    parentProcessId = 1,
                    rootProcessId = 3,
                )
            every { authorizer.canSee("ci", "alice", "asker") } returns false

            service().fire(questionId = "q1", answer = "us-east")

            coVerify { runStarter.start(match { it.rootProcessId == null }, any(), any(), any()) }
        }

    @Test
    fun `dispatchNow links the started run to the origin process`() =
        runTest {
            every { questions.registrationFor(7) } returns QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            service().dispatchNow(7, "h", emptyMap())

            coVerify {
                runStarter.start(
                    match {
                        it.agent == agent &&
                            it.source == "dispatch" &&
                            it.parentProcessId == 7
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `dispatchNow joins the origin process's flow`() =
        runTest {
            every { questions.registrationFor(7) } returns QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99
            // A rootless origin row: the origin itself is the flow's root, so the fired
            // run is rooted at the origin rather than at a fresh flow of its own.
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.WORKING,
                    agentName = "asker",
                )

            service().dispatchNow(7, "h", emptyMap())

            coVerify {
                runStarter.start(
                    match {
                        it.agent == agent &&
                            it.rootProcessId == 7
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `dispatchNow drops the derived root when the origin owner cannot see the root row`() =
        runTest {
            // Same denial path as fire: the fired run carries the dispatch owner's grant,
            // not the origin process's, so a foreign flow-root id reaches no row or env.
            every { questions.registrationFor(7) } returns QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99
            coEvery { processManager.getProcessInfo(3) } returns
                ProcessInfo(id = 3, status = ProcessStatus.WORKING, agentName = "asker", owner = "alice")
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.WORKING,
                    agentName = "asker",
                    owner = "ci",
                    parentProcessId = 1,
                    rootProcessId = 3,
                )
            every { authorizer.canSee("ci", "alice", "asker") } returns false

            service().dispatchNow(7, "h", emptyMap())

            coVerify {
                runStarter.start(
                    match {
                        it.agent == agent &&
                            it.rootProcessId == null
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `fire passes the dispatch's owner to agentRunStarter`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "reply", mapOf("p1" to "v1"), 7, "asker", null, 1, owner = "ci")
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            service().fire(questionId = "q1", answer = "us-east")

            coVerify {
                runStarter.start(
                    match {
                        it.agent == agent &&
                            it.invocationChain.isEmpty() &&
                            it.source == "dispatch" &&
                            it.owner == "ci"
                    },
                    any(),
                    any(),
                    any(),
                )
            }
        }

    @Test
    fun `fire marks the dispatch FAILED when the hop is unauthorized`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agents.agents } returns mapOf("b" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "b", "reply", emptyMap(), 7, "a", null, 1, owner = "alice")
            coEvery { repo.claim(5) } returns true
            every { authorizer.canDispatchHop("alice", "a", "b") } returns false

            val result = service().fire(questionId = "q1", answer = "ans")

            assertEquals(DispatchStatus.FAILED, result?.status)
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
            coVerify { repo.markFailed(5, match { it.contains("not authorized") }, 1000L) }
        }

    @Test
    fun `fire starts the run when the hop is authorized`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("b" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "b", "reply", emptyMap(), 7, "a", null, 1, owner = "alice")
            coEvery { repo.claim(5) } returns true
            every { authorizer.canDispatchHop("alice", "a", "b") } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            val result = service().fire(questionId = "q1", answer = "ans")

            assertEquals(DispatchStatus.DISPATCHED, result?.status)
        }

    @Test
    fun `fire does not let stored params inject host-controlled env names`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    5,
                    "q1",
                    DispatchStatus.PENDING,
                    "h",
                    "HMR_LG_RESUME",
                    mapOf("PATH" to "/tmp/evil:/usr/bin", "LD_PRELOAD" to "/tmp/evil.so", "HMR_LG_THREAD" to "t-1"),
                    7,
                    "asker",
                    null,
                    1,
                )
            coEvery { repo.claim(5) } returns true
            val resolve = slot<RunStartRequest>()
            coEvery {
                runStarter.start(
                    capture(resolve),
                    any(),
                    any(),
                    any(),
                )
            } returns 99

            service().fire("q1", "the-answer")

            assertEquals(agent, resolve.captured.agent)
            assertTrue(resolve.captured.invocationChain.isEmpty())
            assertEquals("dispatch", resolve.captured.source)
            val env = resolve.captured.resolveInputs.invoke()
            assertNull(env["PATH"])
            assertNull(env["LD_PRELOAD"])
            // The legitimate control marker still rides through.
            assertEquals("t-1", env["HMR_LG_THREAD"])
        }

    @Test
    fun `fire passes reserved langgraph control params through to the run env`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            // answerParam is the reserved HMR_LG_RESUME; params carry the thread + interrupt id.
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    5,
                    "q1",
                    DispatchStatus.PENDING,
                    "h",
                    "HMR_LG_RESUME",
                    mapOf("HMR_LG_THREAD" to "t-1", "HMR_LG_INTERRUPT" to "int-1"),
                    7,
                    "asker",
                    null,
                    1,
                )
            coEvery { repo.claim(5) } returns true
            val resolve = slot<RunStartRequest>()
            coEvery {
                runStarter.start(
                    capture(resolve),
                    any(),
                    any(),
                    any(),
                )
            } returns 99

            service().fire("q1", "the-answer")

            // The resolved declared inputs (relaxed mock → empty) PLUS the reserved control params
            // must both reach the run env; the reserved ones are otherwise dropped by resolveDebug.
            assertEquals(agent, resolve.captured.agent)
            assertTrue(resolve.captured.invocationChain.isEmpty())
            assertEquals("dispatch", resolve.captured.source)
            val env = resolve.captured.resolveInputs.invoke()
            assertEquals("t-1", env["HMR_LG_THREAD"])
            assertEquals("int-1", env["HMR_LG_INTERRUPT"])
            assertEquals("the-answer", env["HMR_LG_RESUME"])
        }

    @Test
    fun `fire records FAILED when the run fails`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } throws
                CostCapExceededException("global", 1.0, 2.0)

            val result = service().fire("q1", "yes")

            coVerify { repo.markFailed(5, any(), 1000L) }
            assertEquals(DispatchStatus.FAILED, result?.status)
        }

    @Test
    fun `fire releases a drain-refused dispatch for the next boot's re-fire, not FAILED`() =
        runTest {
            // The drain gate refuses the start: FAILED would consume the answer for a run that never
            // started, so the row goes back to PENDING for `refirePendingAnswered`. ADR-0102.
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } throws
                ServerDrainingException()

            val result = service().fire("q1", "yes")

            coVerify { repo.releaseForRetry(5) }
            coVerify(exactly = 0) { repo.markFailed(5, any(), any()) }
            assertEquals(DispatchStatus.PENDING, result?.status)
        }

    @Test
    fun `fire marks FAILED and returns FAILED on an unexpected (non-Homer) exception`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } throws
                RuntimeException("unexpected")

            val result = service().fire("q1", "yes")

            coVerify { repo.markFailed(5, any(), 1000L) }
            assertEquals(DispatchStatus.FAILED, result?.status)
        }

    // A failure that carries no message still settles the dispatch FAILED, under the
    // named fallback rather than an empty reason.
    @Test
    fun `fire names the fallback reason when a Homer failure carries no message`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            // MockK cannot subclass the sealed HomerException itself; ValidationException is
            // the concrete permitted subclass the catch clause sees.
            val messageLess = mockk<ValidationException>()
            every { messageLess.message } returns null
            coEvery { runStarter.start(any(), any(), any(), any()) } throws
                messageLess

            val result = service().fire("q1", "yes")

            coVerify { repo.markFailed(5, "Dispatch failed", 1000L) }
            assertEquals(DispatchStatus.FAILED, result?.status)
            // The returned row carries the same fallback reason the stored row keeps, so the
            // immediate answer and any later poll agree.
            assertEquals("Dispatch failed", result?.error)
        }

    @Test
    fun `fire names the fallback reason when an unexpected failure carries no message`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } throws
                RuntimeException()

            val result = service().fire("q1", "yes")

            coVerify { repo.markFailed(5, "Unexpected dispatch failure", 1000L) }
            assertEquals("Unexpected dispatch failure", result?.error)
        }

    @Test
    fun `fire is a no-op when no pending dispatch`() =
        runTest {
            coEvery { repo.findByQuestionId("q1") } returns null
            assertNull(service().fire("q1", "yes"))
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `fire no-ops when the claim is lost to a concurrent cancel`() =
        runTest {
            every { agents.agents } returns mapOf("h" to mockk<Agent>(relaxed = true))
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns false

            assertNull(service().fire("q1", "yes"))
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `fire records FAILED when the target agent no longer exists`() =
        runTest {
            every { agents.agents } returns emptyMap()
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "gone", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true
            val result = service().fire("q1", "yes")
            coVerify { repo.markFailed(5, match { it.contains("gone") }, 1000L) }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
            assertEquals(DispatchStatus.FAILED, result?.status)
        }

    @Test
    fun `fire marks FAILED when the target agent is no longer dispatch-enabled`() =
        runTest {
            // Registered while dispatchable, but the agent was reloaded to dispatch.enabled=false
            // (or replaced) before the operator answered. The stale dispatch must not fire.
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = false)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(5, "q1", DispatchStatus.PENDING, "h", "answer", emptyMap(), 7, "asker", null, 1)
            coEvery { repo.claim(5) } returns true

            val result = service().fire("q1", "yes")

            assertEquals(DispatchStatus.FAILED, result?.status)
            coVerify { repo.markFailed(5, match { it.contains("no longer an allowed dispatch target") }, 1000L) }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `validateDispatchNow refuses params the target rejects and starts nothing`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            every { inputResolver.resolveFromParams(eq(mapOf("BAD" to "x")), agent, any()) } throws
                ValidationException("unknown input", "BAD")

            service().validateDispatchNow(7, "h", emptyMap())
            assertFailsWith<ValidationException> { service().validateDispatchNow(7, "h", mapOf("BAD" to "x")) }
            assertFailsWith<DispatchAgentNotFoundException> { service().validateDispatchNow(7, "missing", emptyMap()) }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `dispatchNow starts a decoupled run, tags the referer, and returns the new pid`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            val attrs = slot<Attributes>()
            val resolveInputs = slot<RunStartRequest>()
            coEvery {
                runStarter.start(
                    capture(resolveInputs),
                    extraAttributes = capture(attrs),
                    extraSecretInputKeys = any(),
                    serverDerivedParent = any(),
                )
            } returns 99

            val pid = service().dispatchNow(7, "h", mapOf("foo" to "bar"))

            assertEquals(99, pid)
            // Fully decoupled: fresh empty chain, no dispatch row written.
            coVerify(exactly = 0) { repo.create(any(), any(), any()) }
            // The params must reach the run: invoking the captured resolver feeds them to
            // resolveFromParams against the target agent, with required enforcement.
            assertEquals(agent, resolveInputs.captured.agent)
            assertTrue(resolveInputs.captured.invocationChain.isEmpty())
            assertEquals("dispatch", resolveInputs.captured.source)
            resolveInputs.captured.resolveInputs.invoke()
            verify {
                inputResolver.resolveFromParams(
                    match<Map<String, String>> { it["foo"] == "bar" },
                    agent,
                    true,
                )
            }
            // Linkage back to the origin is recorded as the referer on the span.
            assertEquals(7L, attrs.captured.get(AttributeKey.longKey("referer.process.id")))
            assertEquals("asker", attrs.captured.get(AttributeKey.stringKey("referer.agent.name")))
        }

    @Test
    fun `dispatchNow satisfies a body-input target and delivers it to the run env`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val agent =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("echo"))),
                    dispatch = AgentDispatchConfig(enabled = true),
                    inputs =
                        listOf(
                            Param(
                                paramName = "payload",
                                envName = "PAYLOAD",
                                src = ParamSource.BODY,
                                type = ParamType.ANY,
                                required = true,
                            ),
                        ),
                )
            every { agents.agents } returns mapOf("h" to agent)
            // Real AgentInputResolver so the body routing is actually exercised, not just the wiring.
            val service =
                serviceWith(AgentInputResolver())
            val resolveInputs = slot<RunStartRequest>()
            coEvery {
                runStarter.start(
                    capture(resolveInputs),
                    any(),
                    any(),
                    any(),
                )
            } returns 99

            val pid = service.dispatchNow(7, "h", mapOf("payload" to "hello"))

            assertEquals(99, pid)
            assertEquals(agent, resolveInputs.captured.agent)
            assertTrue(resolveInputs.captured.invocationChain.isEmpty())
            assertEquals("dispatch", resolveInputs.captured.source)
            assertEquals(mapOf("PAYLOAD" to "hello"), resolveInputs.captured.resolveInputs.invoke())
        }

    @Test
    fun `dispatchNow rejects when the origin registration is closed`() =
        runTest {
            every { questions.registrationFor(7) } returns QuestionsService.Registration("asker", closed = true)
            assertFailsWith<QuestionsClosedForProcessException> {
                service().dispatchNow(7, "h", emptyMap())
            }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `dispatchNow rejects an unknown target agent`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            every { agents.agents } returns emptyMap()
            assertFailsWith<DispatchAgentNotFoundException> {
                service().dispatchNow(7, "missing", emptyMap())
            }
        }

    @Test
    fun `dispatchNow rejects a non-dispatchable target agent`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("asker", closed = false)
            val noBlock = mockk<Agent>().also { every { it.dispatch } returns null }
            val disabled = mockk<Agent>().also { every { it.dispatch } returns AgentDispatchConfig(enabled = false) }
            every { agents.agents } returns mapOf("noblock" to noBlock, "disabled" to disabled)
            assertFailsWith<AgentNotDispatchableException> { service().dispatchNow(7, "noblock", emptyMap()) }
            assertFailsWith<AgentNotDispatchableException> { service().dispatchNow(7, "disabled", emptyMap()) }
        }

    @Test
    fun `dispatchNow reports an unauthorized hop as not found and starts nothing`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("a", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("b" to agent)
            coEvery { processManager.getProcessInfo(7) } returns
                mockk(relaxed = true) { every { owner } returns "alice" }
            every { authorizer.canDispatchHop("alice", "a", "b") } returns false

            assertFailsWith<DispatchAgentNotFoundException> {
                service().dispatchNow(7, "b", emptyMap())
            }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    // ADR-0047 rule 3: an unauthorized hop must not learn that the target exists, nor whether it
    // opted into dispatch -- the answer is the one an unknown agent gets.
    @Test
    fun `dispatchNow reports an unauthorized hop to a non-dispatchable agent exactly like an unknown agent`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("a", closed = false)
            val disabled = mockk<Agent>().also { every { it.dispatch } returns null }
            every { agents.agents } returns mapOf("disabled" to disabled)
            coEvery { processManager.getProcessInfo(7) } returns
                mockk(relaxed = true) { every { owner } returns "alice" }
            every { authorizer.canDispatchHop("alice", "a", "disabled") } returns false
            every { authorizer.canDispatchHop("alice", "a", "missing") } returns false

            val hidden = assertFailsWith<DispatchAgentNotFoundException> { service().dispatchNow(7, "disabled", emptyMap()) }
            val unknown = assertFailsWith<DispatchAgentNotFoundException> { service().dispatchNow(7, "missing", emptyMap()) }
            assertEquals(unknown.message?.replace("missing", "disabled"), hidden.message)
        }

    @Test
    fun `dispatchNow passes the origin owner into start when authorized`() =
        runTest {
            every { questions.registrationFor(7) } returns
                QuestionsService.Registration("a", closed = false)
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("b" to agent)
            coEvery { processManager.getProcessInfo(7) } returns
                mockk(relaxed = true) { every { owner } returns "alice" }
            every { authorizer.canDispatchHop("alice", "a", "b") } returns true
            val request = slot<RunStartRequest>()
            coEvery { runStarter.start(capture(request), any(), any(), any()) } returns 99

            service().dispatchNow(7, "b", emptyMap())

            assertEquals("alice", request.captured.owner)
        }

    @Test
    fun `fire passes the registration-time secret snapshot to agentRunStarter`() =
        runTest {
            // The registration-time snapshot wins over a `secret` flag flipped since: otherwise a
            // traceTags input would export the stored value as a cleartext Langfuse tag. ADR-0052.
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    5,
                    "q1",
                    DispatchStatus.PENDING,
                    "h",
                    "reply",
                    mapOf("TOKEN" to "tok-historical"),
                    7,
                    "asker",
                    null,
                    1,
                    secretInputKeys = setOf("TOKEN"),
                )
            coEvery { repo.claim(5) } returns true
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            service().fire(questionId = "q1", answer = "us-east")

            coVerify {
                runStarter.start(any(), extraAttributes = any(), extraSecretInputKeys = eq(setOf("TOKEN")), serverDerivedParent = any())
            }
        }

    // The input was secret at registration and now maps a non-secret envName; the paramName
    // snapshot keeps the new envName secret beside the literal envName snapshot. ADR-0052, CWE-200.
    @Test
    fun `a re-pointed secret paramName stays in the fired run's secret keys`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agent.effectiveInputs } returns
                listOf(
                    Param(paramName = "token", envName = "OTHER", src = ParamSource.QUERY, type = ParamType.ANY),
                    Param(paramName = "plain", envName = "PLAIN", src = ParamSource.QUERY, type = ParamType.ANY),
                )
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    5,
                    "q1",
                    DispatchStatus.PENDING,
                    "h",
                    "reply",
                    mapOf("token" to "tok-value", "plain" to "plain-value"),
                    7,
                    "asker",
                    null,
                    1,
                    secretInputKeys = setOf("API_TOKEN"),
                    secretParamNames = setOf("token"),
                )
            coEvery { repo.claim(5) } returns true
            val secretKeys = slot<Set<String>>()
            coEvery {
                runStarter.start(any(), extraAttributes = any(), extraSecretInputKeys = capture(secretKeys), serverDerivedParent = any())
            } returns 99

            service().fire(questionId = "q1", answer = "us-east")

            assertEquals(setOf("API_TOKEN", "OTHER"), secretKeys.captured)
        }

    // The masking the fired run's row really serves: real resolution plus the params API's
    // redaction, from the stored secret keys. ADR-0052, CWE-200.
    @Test
    fun `a re-pointed secret paramName is masked in the fired run's stored params`() =
        runTest {
            // A real definition, so the fire's resolution and the redaction read real inputs.
            val target =
                Agent(
                    name = "h",
                    commands = listOf(Command.Cmd(cmd = listOf("true"), timeout = 60)),
                    inputs =
                        listOf(
                            Param(paramName = "token", envName = "OTHER", src = ParamSource.QUERY, type = ParamType.ANY),
                            Param(paramName = "plain", envName = "PLAIN", src = ParamSource.QUERY, type = ParamType.ANY),
                        ),
                    dispatch = AgentDispatchConfig(enabled = true),
                )
            every { agents.agents } returns mapOf("h" to target)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    5,
                    "q1",
                    DispatchStatus.PENDING,
                    "h",
                    "reply",
                    mapOf("token" to "tok-value", "plain" to "plain-value"),
                    7,
                    "asker",
                    null,
                    1,
                    secretInputKeys = setOf("API_TOKEN"),
                    secretParamNames = setOf("token"),
                )
            coEvery { repo.claim(5) } returns true
            val secretKeys = slot<Set<String>>()
            val resolve = slot<RunStartRequest>()
            var resolved: Map<String, String>? = null
            coEvery {
                runStarter.start(
                    capture(resolve),
                    extraAttributes = any(),
                    extraSecretInputKeys = capture(secretKeys),
                    serverDerivedParent = any(),
                )
            } coAnswers
                {
                    resolved = resolve.captured.resolveInputs.invoke()
                    99
                }

            serviceWith(AgentInputResolver()).fire(questionId = "q1", answer = "us-east")

            // The fired row's secret keys are the target's current flags plus the handed-over set,
            // as the run captures them; the params API redacts through that union.
            val served = redactInputParams(resolved.orEmpty(), target, target.secretEnvNames + secretKeys.captured)
            assertEquals("***", served.getValue("OTHER"))
            assertEquals("plain-value", served.getValue("PLAIN"))
        }

    @Test
    fun `a null paramName snapshot on a dispatch fire keeps the envName snapshot only`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
            every { agent.effectiveInputs } returns
                listOf(Param(paramName = "token", envName = "OTHER", src = ParamSource.QUERY, type = ParamType.ANY))
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("q1") } returns
                Dispatch(
                    5,
                    "q1",
                    DispatchStatus.PENDING,
                    "h",
                    "reply",
                    mapOf("token" to "tok-value"),
                    7,
                    "asker",
                    null,
                    1,
                    secretInputKeys = setOf("API_TOKEN"),
                    secretParamNames = null,
                )
            coEvery { repo.claim(5) } returns true
            val secretKeys = slot<Set<String>>()
            coEvery {
                runStarter.start(any(), extraAttributes = any(), extraSecretInputKeys = capture(secretKeys), serverDerivedParent = any())
            } returns 99

            service().fire(questionId = "q1", answer = "us-east")

            assertEquals(setOf("API_TOKEN"), secretKeys.captured)
        }

    // ── grouped ask-and-dispatch (ADR-0109) ──────────────────────────────────────────

    /** A PENDING GROUP row as [DispatchRepository.findByQuestionId] resolves one of its members. */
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

    private fun dispatchEnabledTarget() {
        val agent = mockk<Agent>(relaxed = true)
        every { agent.dispatch } returns AgentDispatchConfig(enabled = true)
        every { agents.agents } returns mapOf("h" to agent)
    }

    // The member question's answer is the trigger, but the group is the gate: while one member is
    // still OPEN the target must not start, and the group must stay claimable.
    @Test
    fun `fire leaves a group pending while any member is unanswered`() =
        runTest {
            dispatchEnabledTarget()
            coEvery { repo.findByQuestionId("m1") } returns groupDispatch()
            coEvery { groupService.aggregateAnswers(5) } returns null

            assertNull(service().fire("m1", "one"))

            coVerify(exactly = 0) { repo.claim(any()) }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `fire starts the target once with every answer aggregated in question order`() =
        runTest {
            dispatchEnabledTarget()
            coEvery { repo.findByQuestionId("m2") } returns groupDispatch()
            coEvery { groupService.aggregateAnswers(5) } returns """["one","two"]"""
            coEvery { repo.claim(5) } returns true
            val resolve = slot<RunStartRequest>()
            coEvery {
                runStarter.start(capture(resolve), any(), any(), any())
            } coAnswers
                {
                    resolve.captured.resolveInputs.invoke()
                    99
                }
            val params = slot<Map<String, String>>()
            every { inputResolver.resolveFromParams(capture(params), any(), any(), any()) } returns emptyMap()

            val result = service().fire("m2", "two")

            coVerify { repo.claim(5) }
            coVerify { repo.markDispatched(5, 99, 1000L) }
            assertEquals(DispatchStatus.DISPATCHED, result?.status)
            // The aggregate, not the last member's answer: the target gets all of them.
            assertEquals("""["one","two"]""", params.captured["answer"])
        }

    // The gate read is only a pre-check; the claim CAS is the gate. Two members answered
    // concurrently (or a boot re-fire racing a live answer) must still start exactly one run.
    @Test
    fun `fire of a group whose claim is lost starts nothing`() =
        runTest {
            dispatchEnabledTarget()
            coEvery { repo.findByQuestionId("m2") } returns groupDispatch()
            coEvery { groupService.aggregateAnswers(5) } returns """["one","two"]"""
            coEvery { repo.claim(5) } returnsMany listOf(true, false)
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            assertEquals(DispatchStatus.DISPATCHED, service().fire("m2", "two")?.status)
            assertNull(service().fire("m2", "two"))
            coVerify(exactly = 1) { runStarter.start(any(), any(), any(), any()) }
        }

    // The group arm runs the same hop gate as a single dispatch: an agent reloaded to
    // dispatch.enabled=false between create and the last answer must not fire.
    @Test
    fun `fire of a group marks FAILED when the target is no longer dispatch-enabled`() =
        runTest {
            val agent = mockk<Agent>(relaxed = true)
            every { agent.dispatch } returns AgentDispatchConfig(enabled = false)
            every { agents.agents } returns mapOf("h" to agent)
            coEvery { repo.findByQuestionId("m2") } returns groupDispatch()
            coEvery { groupService.aggregateAnswers(5) } returns """["one","two"]"""
            coEvery { repo.claim(5) } returns true

            val result = service().fire("m2", "two")

            assertEquals(DispatchStatus.FAILED, result?.status)
            coVerify { repo.markFailed(5, match { it.contains("no longer an allowed dispatch target") }, 1000L) }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    // An undeliverable aggregate settles the group FAILED. The throw must not escape `fire`: it also
    // runs on the boot path, where it would abort startup reconciliation.
    @Test
    fun `fire settles a group FAILED when the aggregated answers are over the payload bound`() =
        runTest {
            dispatchEnabledTarget()
            coEvery { repo.findByQuestionId("m2") } returns groupDispatch()
            coEvery { groupService.aggregateAnswers(5) } throws
                DispatchGroupAnswersTooLargeException(DispatchGroupService.MAX_ANSWER_BYTES)
            coEvery { repo.claim(5) } returns true

            val result = service().fire("m2", "two")

            assertEquals(DispatchStatus.FAILED, result?.status)
            coVerify { repo.markFailed(5, match { it.contains("exceed") }, 1000L) }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }
}
