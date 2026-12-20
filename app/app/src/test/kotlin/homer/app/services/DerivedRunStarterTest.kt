package homer.app.services

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import homer.app.exceptions.ServerDrainingException
import homer.app.fixtures.AgentFixtures
import homer.app.infra.AgentInputResolver
import homer.app.models.Agent
import homer.app.models.AgentContinuationConfig
import homer.app.models.AgentDispatchConfig
import homer.app.models.Param
import homer.app.models.ParamSource
import homer.app.models.ParamType
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.RunStartRequest
import homer.app.models.Transformer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger

class DerivedRunStarterTest {
    private val agents = mockk<AgentsService>()
    private val runStarter = mockk<AgentRunStarter>()
    private val inputResolver = mockk<AgentInputResolver>(relaxed = true)
    private val processManager = mockk<ProcessManager>(relaxed = true)
    private val authorizer =
        mockk<Authorizer>().also {
            every { it.canDispatchHop(any(), any(), any()) } returns true
            every { it.canSee(any(), any(), any()) } returns true
        }

    private val logger = LoggerFactory.getLogger("t")

    private val dispatchable =
        AgentFixtures.simpleAgent(name = "h").copy(dispatch = AgentDispatchConfig(enabled = true))

    /** The starter over [resolver]; the inheritance cases below pass a real one. */
    private fun starter(resolver: AgentInputResolver = inputResolver) =
        DerivedRunStarter(agents, authorizer, runStarter, resolver, processManager, logger)

    @Test
    fun `checkTarget reports a target that is no longer loaded`() {
        every { agents.agents } returns emptyMap()

        assertEquals(DerivedTargetCheck.NotLoaded, starter().checkTarget("h", null, "asker"))
    }

    @Test
    fun `checkTarget reports a hop that is no longer authorized`() {
        every { agents.agents } returns mapOf("h" to dispatchable)
        every { authorizer.canDispatchHop(null, "asker", "h") } returns false

        assertEquals(DerivedTargetCheck.NotAuthorized, starter().checkTarget("h", null, "asker"))
    }

    @Test
    fun `checkTarget reports a target that is no longer opted in`() {
        every { agents.agents } returns mapOf("h" to dispatchable.copy(dispatch = null))

        assertEquals(DerivedTargetCheck.NotOptedIn, starter().checkTarget("h", null, "asker"))
    }

    // A hook is not a dispatch, so its re-check passes `requireOptIn = false`: the target
    // must be reachable without `dispatch.enabled`. See ADR-0107.
    @Test
    fun `checkTarget ignores the opt-in when the caller does not require it`() {
        val plain = dispatchable.copy(dispatch = null)
        every { agents.agents } returns mapOf("h" to plain)

        assertSame(plain, (starter().checkTarget("h", null, "asker", requireOptIn = false) as DerivedTargetCheck.Ready).agent)
    }

    @Test
    fun `startInheriting passes the server-derived flag the maintenance gate reads`() =
        runTest {
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker", rootProcessId = null)
            coEvery { runStarter.start(any(), any(), any(), any()) } returns 99

            starter().startInheriting(
                OriginRun(7, "asker", null) {
                    processManager.getProcessInfo(7)
                },
                dispatchable,
                emptyMap(),
                "HMR_LG_RESUME",
                { "{}" },
                RegistrationSecretSnapshot(),
                "continuation",
                "Continuation",
            )

            coVerify {
                runStarter.start(
                    match { it.parentProcessId == 7 && it.source == "continuation" },
                    extraAttributes = any(),
                    extraSecretInputKeys = any(),
                    serverDerivedParent = true,
                )
            }
        }

    // The flow-root id is gated on the owner's visibility: a root the origin's owner cannot see
    // is dropped rather than carried onto the child. See ADR-0058 (CWE-200).
    @Test
    fun `startInheriting drops a flow root the owner cannot see and keeps a visible one`() =
        runTest {
            val request = slot<RunStartRequest>()
            coEvery { runStarter.start(capture(request), any(), any(), any()) } returns 99
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker", rootProcessId = 3)
            coEvery { processManager.getProcessInfo(3) } returns
                ProcessInfo(id = 3, status = ProcessStatus.FINISHED, agentName = "other", owner = "bob")
            every { authorizer.canSee("alice", "bob", "other") } returns false

            starter().startInheriting(
                OriginRun(7, "asker", "alice") {
                    processManager.getProcessInfo(7)
                },
                dispatchable,
                emptyMap(),
                "p",
                { "{}" },
                RegistrationSecretSnapshot(),
                "dispatch",
                "Dispatch",
            )
            assertNull(request.captured.rootProcessId)

            every { authorizer.canSee("alice", "bob", "other") } returns true
            starter().startInheriting(
                OriginRun(7, "asker", "alice") {
                    processManager.getProcessInfo(7)
                },
                dispatchable,
                emptyMap(),
                "p",
                { "{}" },
                RegistrationSecretSnapshot(),
                "dispatch",
                "Dispatch",
            )
            assertEquals(3, request.captured.rootProcessId)
        }

    // The origin stored the value already transformed; running the transformer again would reject
    // it and fail every inheriting fire. See ADR-0101.
    @Test
    fun `startInheriting validates an inherited stored value without transforming it again`() =
        runTest {
            val graph =
                Agent(
                    name = "h",
                    commands = dispatchable.commands,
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
                    continuation = AgentContinuationConfig(inheritInputs = true),
                )
            every { agents.agents } returns mapOf("h" to graph)
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.FINISHED,
                    agentName = "h",
                    inputParams = mapOf("SUMMARY" to "the subject"),
                )
            val request = slot<RunStartRequest>()
            coEvery { runStarter.start(capture(request), any(), any(), any()) } returns 99

            starter(
                AgentInputResolver(),
            ).startInheriting(
                OriginRun(7, "h", null) {
                    processManager.getProcessInfo(7)
                },
                graph,
                emptyMap(),
                "p",
                { "{}" },
                RegistrationSecretSnapshot(),
                "continuation",
                "Continuation",
            )

            assertEquals("the subject", request.captured.resolveInputs.invoke()["SUMMARY"])
        }

    @Test
    fun `startInheriting lets a drain refusal propagate to the caller`() =
        runTest {
            coEvery { runStarter.start(any(), any(), any(), any()) } throws ServerDrainingException()

            assertFailsWith<ServerDrainingException> {
                starter().startInheriting(
                    OriginRun(7, "asker", null) {
                        processManager.getProcessInfo(7)
                    },
                    dispatchable,
                    emptyMap(),
                    "p",
                    { "{}" },
                    RegistrationSecretSnapshot(),
                    "dispatch",
                    "Dispatch",
                )
            }
        }

    private fun rePointedTarget(): Agent =
        Agent(
            name = "h",
            commands = dispatchable.commands,
            inputs =
                listOf(
                    Param(paramName = "token", envName = "OTHER", src = ParamSource.QUERY, type = ParamType.ANY),
                    Param(paramName = "plain", envName = "PLAIN", src = ParamSource.QUERY, type = ParamType.ANY),
                ),
            dispatch = AgentDispatchConfig(enabled = true),
        )

    // A paramName secret re-pointed to a non-secret envName before the fire still joins the
    // fired run's secret set beside the literal envName snapshot. ADR-0052, CWE-200.
    @Test
    fun `a paramName secret at registration stays secret after the target re-points it to a non-secret envName (CWE-200)`() =
        runTest {
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker")
            val secretKeys = slot<Set<String>>()
            coEvery { runStarter.start(any(), any(), capture(secretKeys), any()) } returns 99

            starter().startInheriting(
                OriginRun(7, "asker", null) { processManager.getProcessInfo(7) },
                rePointedTarget(),
                emptyMap(),
                "p",
                { "{}" },
                RegistrationSecretSnapshot(setOf("API_TOKEN"), setOf("token")),
                "dispatch",
                "Dispatch",
            )

            // Exact, not membership: an implementation that over-masks every input must fail here.
            assertEquals(setOf("API_TOKEN", "OTHER"), secretKeys.captured)
        }

    // A snapshot paramName absent from the target's definition is ignored without error, and the
    // value stored under it never reaches the exception or log text. ADR-0052, CWE-200.
    @Test
    fun `an absent paramName snapshot entry adds no secret key`() =
        runTest {
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker")
            val secretKeys = slot<Set<String>>()
            val request = slot<RunStartRequest>()
            coEvery { runStarter.start(capture(request), any(), capture(secretKeys), any()) } returns 99
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val logback = logger as LogbackLogger
            logback.addAppender(appender)
            try {
                val target = rePointedTarget()
                starter(AgentInputResolver()).startInheriting(
                    OriginRun(7, "asker", null) { processManager.getProcessInfo(7) },
                    target.copy(inputs = target.inputs?.map { it.copy(required = false) }),
                    mapOf("gone" to "sekret-value"),
                    "p",
                    { "{}" },
                    RegistrationSecretSnapshot(paramNames = setOf("gone")),
                    "dispatch",
                    "Dispatch",
                )

                val resolved = request.captured.resolveInputs.invoke()
                assertTrue(resolved.values.none { "sekret-value" in it })
            } finally {
                logback.detachAppender(appender)
            }

            assertEquals(emptySet(), secretKeys.captured)
            assertTrue(appender.list.none { "sekret-value" in it.formattedMessage })
        }

    @Test
    fun `a null paramName snapshot hands over only the literal envName snapshot`() =
        runTest {
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker")
            val secretKeys = slot<Set<String>>()
            coEvery { runStarter.start(any(), any(), capture(secretKeys), any()) } returns 99

            starter().startInheriting(
                OriginRun(7, "asker", null) { processManager.getProcessInfo(7) },
                rePointedTarget(),
                emptyMap(),
                "p",
                { "{}" },
                RegistrationSecretSnapshot(setOf("API_TOKEN")),
                "dispatch",
                "Dispatch",
            )

            assertEquals(setOf("API_TOKEN"), secretKeys.captured)
        }

    @Test
    fun `startDispatchNow starts at once with the referer on the span and the server-derived flag`() =
        runTest {
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker", owner = "alice")
            every { agents.agents } returns mapOf("h" to dispatchable)
            val attributes = slot<Attributes>()
            coEvery { runStarter.start(any(), capture(attributes), any(), any()) } returns 99

            starter().startDispatchNow(7, "asker", "h", emptyMap())

            coVerify {
                runStarter.start(
                    match { it.parentProcessId == 7 && it.source == "dispatch" && it.invocationChain.isEmpty() },
                    extraAttributes = any(),
                    extraSecretInputKeys = any(),
                    serverDerivedParent = true,
                )
            }
            assertEquals(7L, attributes.captured.get(AttributeKey.longKey("referer.process.id")))
            assertEquals("asker", attributes.captured.get(AttributeKey.stringKey("referer.agent.name")))
        }

    // A multi-run request checks every entry before it starts any, so a bad one leaves no run behind.
    @Test
    fun `validateDispatchNow resolves the target's inputs and starts nothing`() =
        runTest {
            coEvery { processManager.getProcessInfo(7) } returns
                ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "asker", owner = "alice")
            every { agents.agents } returns mapOf("h" to dispatchable)

            starter().validateDispatchNow(7, "asker", "h", mapOf("answer" to "x"))

            coVerify { inputResolver.resolveFromParams(mapOf("answer" to "x"), dispatchable, any(), any()) }
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    // A rootless triggering run is the flow root; a root its owner cannot see is dropped, never
    // replaced by the run's own id. See ADR-0058, ADR-0107 (CWE-200).
    @Test
    fun `startHook extends the declaring agent's chain and drops a foreign flow root`() =
        runTest {
            val request = slot<RunStartRequest>()
            coEvery { runStarter.start(capture(request), any(), any(), any()) } returns 99
            coEvery { processManager.getProcessInfo(3) } returns
                ProcessInfo(id = 3, status = ProcessStatus.FINISHED, agentName = "other", owner = "bob")
            every { authorizer.canSee("alice", "bob", "other") } returns false

            starter().startHook(
                target = dispatchable,
                declaringAgent = "asker",
                owner = "alice",
                processId = 7,
                triggeringRun = ProcessInfo(id = 7, status = ProcessStatus.FINISHED, agentName = "asker", rootProcessId = 3),
                params = emptyMap(),
            )
            assertEquals(listOf("asker"), request.captured.invocationChain)
            assertEquals("hook", request.captured.source)
            assertNull(request.captured.rootProcessId)

            starter().startHook(
                target = dispatchable,
                declaringAgent = "asker",
                owner = "alice",
                processId = 7,
                triggeringRun = ProcessInfo(id = 7, status = ProcessStatus.FINISHED, agentName = "asker", rootProcessId = null),
                params = emptyMap(),
            )
            assertEquals(7, request.captured.rootProcessId)

            coVerify {
                runStarter.start(any(), extraAttributes = any(), extraSecretInputKeys = any(), serverDerivedParent = true)
            }
        }
}
