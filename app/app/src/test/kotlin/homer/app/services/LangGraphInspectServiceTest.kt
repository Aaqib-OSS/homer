package homer.app.services

import homer.app.models.Agent
import homer.app.models.Command
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class LangGraphInspectServiceTest {
    private val langGraphCmd = Command.LangGraph(module = "pkg.mod")

    private val okJson =
        """{"mermaid":"graph TD; a-->b","topology":{"nodes":[{"id":"a"},{"id":"b"}],""" +
            """"edges":[{"source":"a","target":"b","label":null,"conditional":false}]}}"""

    @Test
    fun `maps inspect output to topology and mermaid`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val runner = GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Ok(okJson) }

            val result = LangGraphInspectService(runner).inspect(agent)

            assertEquals(1, result.size)
            assertEquals(listOf("a", "b"), result[0].topology?.nodes?.map { it.id })
            assertEquals("graph TD; a-->b", result[0].mermaid)
            assertEquals("pkg.mod", result[0].module)
            assertNull(result[0].error)
        }

    @Test
    fun `maps failure to error field`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val runner = GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Err("boom") }

            val result = LangGraphInspectService(runner).inspect(agent)

            assertEquals("boom", result[0].error)
            assertNull(result[0].mermaid)
        }

    @Test
    fun `a runner error never gains the configured interpreter path`() =
        runBlocking {
            val python = "/opt/secret-venv/bin/python"
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(Command.LangGraph(module = "pkg.mod", python = python))
                    every { env } returns emptyMap()
                }
            val usage =
                "usage: homer_langgraph [-h] {run,inspect} ...\n" +
                    "homer_langgraph: error: unrecognized arguments: --json"
            val runner = GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Err(usage) }

            val result = LangGraphInspectService(runner).inspect(agent)

            assertEquals(usage, result[0].error)
            assertFalse(python in result[0].error.orEmpty())
        }

    @Test
    fun `ignores non-langgraph commands`() =
        runBlocking {
            val agent = mockk<Agent> { every { commands } returns listOf(Command.Cmd(cmd = listOf("echo", "hi"))) }
            val runner = GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Ok(okJson) }

            assertTrue(LangGraphInspectService(runner).inspect(agent).isEmpty())
        }

    @Test
    fun `forwards the agent env to the runner`() =
        runBlocking {
            val agentEnv = mapOf("PYTHONPATH" to "/app/agents/factory")
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns agentEnv
                }
            var captured: Map<String, String>? = null
            val runner =
                GraphInspectRunner { _, _, env, _ ->
                    captured = env
                    GraphInspectResult.Ok(okJson)
                }

            LangGraphInspectService(runner).inspect(agent)

            assertEquals(agentEnv, captured)
        }

    @Test
    fun `never more inspect subprocesses run at once than the configured limit`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val inFlight = AtomicInteger()
            val peak = AtomicInteger()
            val runner =
                GraphInspectRunner { _, _, _, _ ->
                    val now = inFlight.incrementAndGet()
                    peak.getAndUpdate { max(it, now) }
                    delay(30)
                    inFlight.decrementAndGet()
                    GraphInspectResult.Ok(okJson)
                }
            val service = LangGraphInspectService(runner, maxConcurrentInspects = 2)

            coroutineScope { repeat(10) { launch(Dispatchers.Default) { service.inspect(agent) } } }

            assertTrue(peak.get() in 1..2, "peak concurrency was ${peak.get()}, limit is 2")
        }

    @Test
    fun `a caller that waits out the queue limit is shed, and the slot comes back`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runner =
                GraphInspectRunner { _, _, _, _ ->
                    if (holding.complete(Unit)) release.await()
                    GraphInspectResult.Ok(okJson)
                }
            val service =
                LangGraphInspectService(runner, maxConcurrentInspects = 1, maxQueueWait = 40.milliseconds)

            val occupier = launch(Dispatchers.Default) { service.inspect(agent) }
            holding.await()
            val shed = withTimeout(5.seconds) { service.inspect(agent) }
            release.complete(Unit)
            occupier.join()

            assertEquals(LangGraphInspectService.BUSY_MESSAGE, shed[0].error)
            assertNull(shed[0].mermaid)
            // Permit released, so the next caller is served normally.
            assertEquals("graph TD; a-->b", service.inspect(agent)[0].mermaid)
        }

    @Test
    fun `an agent with several graphs takes one permit for the whole request`() =
        runBlocking {
            // Otherwise an N-graph agent queues N times and can wait N * maxQueueWait.
            val agent =
                mockk<Agent> {
                    every { commands } returns
                        listOf(
                            Command.LangGraph(module = "pkg.a"),
                            Command.LangGraph(module = "pkg.b"),
                            Command.LangGraph(module = "pkg.c"),
                        )
                    every { env } returns emptyMap()
                }
            val acquisitions = AtomicInteger()
            val runner =
                GraphInspectRunner { _, module, _, _ ->
                    acquisitions.incrementAndGet()
                    GraphInspectResult.Ok("""{"mermaid":"graph TD; $module","topology":{"nodes":[{"id":"a"}],"edges":[]}}""")
                }
            val service = LangGraphInspectService(runner, maxConcurrentInspects = 1)

            val result = service.inspect(agent)

            assertEquals(3, result.size)
            assertEquals(3, acquisitions.get(), "every command still runs")
            assertTrue(result.all { it.error == null })
        }

    @Test
    fun `unparseable inspect output becomes an error`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val runner = GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Ok("graph TD; a-->b") }
            val result = LangGraphInspectService(runner).inspect(agent)

            assertNull(result[0].topology)
            assertTrue(result[0].error!!.startsWith("unparseable inspect output"))
        }

    @Test
    fun `inspect output without topology becomes an error`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val runner = GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Ok("""{"mermaid":"graph TD"}""") }
            val result = LangGraphInspectService(runner).inspect(agent)

            assertNull(result[0].topology)
            assertNull(result[0].mermaid)
            assertEquals("inspect output has no graph topology", result[0].error)
        }

    @Test
    fun `an over-bound topology is refused, not served`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val dup = """{"mermaid":"m","topology":{"nodes":[{"id":"a"},{"id":"a"}],"edges":[]}}"""
            val result = LangGraphInspectService(GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Ok(dup) }).inspect(agent)

            assertNull(result[0].topology)
            assertNull(result[0].mermaid)
            assertEquals("graph node id 'a' is duplicated", result[0].error)
        }

    @Test
    fun `CWE-400 a request whose commands outrun the budget returns within it and releases its permit`() =
        runBlocking {
            val budget = 1600.milliseconds
            val slowAgent =
                mockk<Agent> {
                    every { commands } returns
                        (1..10).map { Command.LangGraph(label = "graph-$it", module = "pkg.mod$it") }
                    every { env } returns emptyMap()
                }
            val fastAgent =
                mockk<Agent> {
                    every { commands } returns listOf(Command.LangGraph(label = "fast", module = "pkg.fast"))
                    every { env } returns emptyMap()
                }
            val slowStarts = AtomicInteger()
            val fourHolding = CompletableDeferred<Unit>()
            val runner =
                GraphInspectRunner { _, module, _, timeout ->
                    if (module == "pkg.fast") return@GraphInspectRunner GraphInspectResult.Ok(okJson)
                    if (slowStarts.incrementAndGet() == 4) fourHolding.complete(Unit)
                    delay(timeout.inWholeMilliseconds)
                    GraphInspectResult.Ok(okJson)
                }
            val service =
                LangGraphInspectService(
                    runner,
                    timeout = 200.milliseconds,
                    maxConcurrentInspects = 4,
                    maxQueueWait = 3.seconds,
                    requestBudget = budget,
                )

            val started = TimeSource.Monotonic.markNow()
            val holders = (1..4).map { async(Dispatchers.Default) { service.inspect(slowAgent) } }
            fourHolding.await()
            val fifthStarted = TimeSource.Monotonic.markNow()
            val fifth = service.inspect(fastAgent)
            val fifthElapsed = fifthStarted.elapsedNow()
            val holderResults = holders.map { it.await() }
            val holdersElapsed = started.elapsedNow()

            assertEquals(1, fifth.size)
            assertTrue(fifth[0].error != LangGraphInspectService.BUSY_MESSAGE, "fifth request was shed: ${fifth[0].error}")
            assertTrue(fifthElapsed <= budget + 1.seconds, "fifth request waited $fifthElapsed")
            assertTrue(holdersElapsed <= budget + 1.seconds, "holders ran for $holdersElapsed")
            assertTrue(holderResults.all { result -> result.any { it.error == LangGraphInspectService.BUDGET_MESSAGE } })
        }

    @Test
    fun `commands not reached within the budget get the budget error entry, in order`() =
        runBlocking {
            val modules = listOf("pkg.a", "pkg.b", "pkg.c", "pkg.d", "pkg.e")
            val agent =
                mockk<Agent> {
                    every { commands } returns
                        modules.mapIndexed { i, module -> Command.LangGraph(label = "graph-$i", module = module) }
                    every { env } returns emptyMap()
                }
            val invoked = mutableListOf<String>()
            val runner =
                GraphInspectRunner { _, module, _, timeout ->
                    invoked += module
                    delay(timeout.inWholeMilliseconds)
                    GraphInspectResult.Ok(okJson)
                }
            val service =
                LangGraphInspectService(
                    runner,
                    timeout = 200.milliseconds,
                    requestBudget = 1600.milliseconds,
                )

            val result = service.inspect(agent)

            assertEquals(modules, result.map { it.module })
            assertTrue(invoked.isNotEmpty())
            assertEquals(modules.take(invoked.size), invoked)
            val unreached = result.drop(invoked.size)
            assertTrue(unreached.isNotEmpty(), "all commands were reached")
            assertTrue(unreached.all { it.error == LangGraphInspectService.BUDGET_MESSAGE && it.topology == null })
        }

    @Test
    fun `each command is given the smaller of its timeout and the remaining budget`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns
                        listOf(
                            Command.LangGraph(module = "pkg.a"),
                            Command.LangGraph(module = "pkg.b"),
                            Command.LangGraph(module = "pkg.c"),
                        )
                    every { env } returns emptyMap()
                }
            val timeouts = mutableListOf<Duration>()
            val runner =
                GraphInspectRunner { _, _, _, timeout ->
                    timeouts += timeout
                    delay(timeout.inWholeMilliseconds)
                    GraphInspectResult.Ok(okJson)
                }
            val service =
                LangGraphInspectService(
                    runner,
                    timeout = 2.seconds,
                    requestBudget = 4.seconds,
                )

            service.inspect(agent)

            assertEquals(2, timeouts.size)
            assertEquals(2.seconds, timeouts[0])
            assertTrue(timeouts[1] > Duration.ZERO)
            assertTrue(timeouts[1] < 2.seconds, "second timeout was ${timeouts[1]}")
        }

    @Test
    fun `a request budget below the timeout clamps the first command`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val timeouts = mutableListOf<Duration>()
            val runner =
                GraphInspectRunner { _, _, _, timeout ->
                    timeouts += timeout
                    delay(timeout.inWholeMilliseconds)
                    GraphInspectResult.Ok(okJson)
                }

            val result =
                LangGraphInspectService(runner, timeout = 3.seconds, requestBudget = 1500.milliseconds).inspect(agent)

            // The remaining slice is a hair under the budget, so the clamp is an upper bound, not an equality.
            assertTrue(timeouts.single() <= 1500.milliseconds, "first timeout was ${timeouts.single()}")
            assertTrue(timeouts.single() > Duration.ZERO)
            assertNull(result[0].error)
        }

    @Test
    fun `a queued request's budget starts when its permit arrives`() =
        runBlocking {
            val holderAgent =
                mockk<Agent> {
                    every { commands } returns listOf(Command.LangGraph(module = "pkg.holder"))
                    every { env } returns emptyMap()
                }
            val queuedAgent =
                mockk<Agent> {
                    every { commands } returns listOf(langGraphCmd)
                    every { env } returns emptyMap()
                }
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val timeouts = mutableListOf<Duration>()
            val runner =
                GraphInspectRunner { _, module, _, timeout ->
                    if (module == "pkg.holder") {
                        if (holding.complete(Unit)) release.await()
                        GraphInspectResult.Ok(okJson)
                    } else {
                        timeouts += timeout
                        delay(timeout.inWholeMilliseconds)
                        GraphInspectResult.Ok(okJson)
                    }
                }
            val service =
                LangGraphInspectService(
                    runner,
                    timeout = 2.seconds,
                    maxConcurrentInspects = 1,
                    requestBudget = 2500.milliseconds,
                )

            val occupier = launch(Dispatchers.Default) { service.inspect(holderAgent) }
            holding.await()
            val queued = async(Dispatchers.Default) { service.inspect(queuedAgent) }
            // The queue wait must cost the queued request nothing: its budget starts at the permit (ADR-0027).
            delay(1.seconds)
            release.complete(Unit)

            val result = queued.await()
            occupier.join()

            assertEquals(2.seconds, timeouts.single())
            assertNull(result[0].error)
        }

    @Test
    fun `a spent budget starts no runner call`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns
                        listOf(
                            Command.LangGraph(label = "a", module = "pkg.a"),
                            Command.LangGraph(label = "b", module = "pkg.b"),
                        )
                    every { env } returns emptyMap()
                }
            var calls = 0
            val runner =
                GraphInspectRunner { _, _, _, timeout ->
                    calls += 1
                    delay(timeout.inWholeMilliseconds)
                    GraphInspectResult.Ok(okJson)
                }
            val service =
                LangGraphInspectService(
                    runner,
                    maxConcurrentInspects = 1,
                    maxQueueWait = 100.milliseconds,
                    requestBudget = Duration.ZERO,
                )

            val result = service.inspect(agent)
            val next = service.inspect(agent)

            assertEquals(0, calls)
            assertEquals(listOf("a", "b"), result.map { it.label })
            assertTrue(result.all { it.error == LangGraphInspectService.BUDGET_MESSAGE })
            assertEquals(listOf(LangGraphInspectService.BUDGET_MESSAGE, LangGraphInspectService.BUDGET_MESSAGE), next.map { it.error })
        }

    @Test
    fun `a request whose commands finish quickly returns the same results in order`() =
        runBlocking {
            val agent =
                mockk<Agent> {
                    every { commands } returns
                        listOf(
                            Command.LangGraph(label = "first", module = "pkg.a"),
                            Command.LangGraph(label = "second", module = "pkg.b"),
                            Command.LangGraph(label = "third", module = "pkg.c"),
                        )
                    every { env } returns emptyMap()
                }
            val runner =
                GraphInspectRunner { _, module, _, _ ->
                    when (module) {
                        "pkg.b" -> {
                            GraphInspectResult.Err("boom")
                        }

                        else -> {
                            GraphInspectResult.Ok(
                                """{"mermaid":"graph TD; $module","topology":{"nodes":[{"id":"a"}],"edges":[]}}""",
                            )
                        }
                    }
                }

            val result = LangGraphInspectService(runner).inspect(agent)

            assertEquals(listOf("first", "second", "third"), result.map { it.label })
            assertEquals(listOf("pkg.a", "pkg.b", "pkg.c"), result.map { it.module })
            assertEquals("graph TD; pkg.a", result[0].mermaid)
            assertNull(result[0].error)
            assertEquals("boom", result[1].error)
            assertNull(result[1].topology)
            assertEquals("graph TD; pkg.c", result[2].mermaid)
            assertNull(result[2].error)
        }

    @Test
    fun `budget error text carries no agent env value`() =
        runBlocking {
            val secret = "super-secret-env-value"
            val agent =
                mockk<Agent> {
                    every { commands } returns listOf(Command.LangGraph(label = "a", module = "pkg.a"))
                    every { env } returns mapOf("API_TOKEN" to secret)
                }
            val runner = GraphInspectRunner { _, _, _, _ -> GraphInspectResult.Ok(okJson) }

            val result = LangGraphInspectService(runner, requestBudget = Duration.ZERO).inspect(agent)

            assertEquals(LangGraphInspectService.BUDGET_MESSAGE, result.single().error)
            assertFalse(secret in result.single().error.orEmpty())
        }
}
