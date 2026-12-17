package homer.runner

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import homer.app.runners.external.ClaimResponse
import homer.app.runners.external.NextRequest
import homer.app.runners.external.OpResult
import homer.app.runners.external.RunnerOp
import homer.app.runners.external.runnerProtocolJson
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Many sessions, each closed by Homer, run through real [SessionWorker]s sharing one CIO [HomerClient], against a
 * loopback server with Homer's `next` semantics: a per-session mailbox, at most 3 polls open, and on close a
 * `Close` op followed by a closed mailbox, which answers every parked poll at once.
 */
class SessionWorkerPoolLeakTest {
    @TempDir
    lateinit var tmp: Path

    private lateinit var server: HttpServer
    private lateinit var base: String
    private val sessions = ConcurrentHashMap<String, FakeSession>()
    private var claimBarrier = CountDownLatch(POOL_SIZE)

    private class FakeSession {
        val ops = Channel<RunnerOp>(Channel.UNLIMITED)
        val pending = ConcurrentHashMap<String, CompletableDeferred<OpResult>>()
        val openPolls = AtomicInteger()

        suspend fun submit(op: RunnerOp): OpResult {
            val result = CompletableDeferred<OpResult>()
            pending[op.opId] = result
            ops.send(op)
            return withTimeout(30.seconds) { result.await() }
        }

        fun close() {
            ops.trySend(RunnerOp.Close("close", "session closed"))
            ops.close()
        }
    }

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 2 * POOL_SIZE)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            runCatching { handle(ex) }
            ex.close()
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path
        val body = ex.requestBody.readAllBytes().decodeToString()
        when {
            path.endsWith("/next") -> {
                next(ex, path.substringAfter("/sessions/").substringBefore('/'), body)
            }

            path.contains("/output") -> {
                ex.sendResponseHeaders(202, -1)
            }

            path.endsWith("/claim") -> {
                claimBarrier.countDown()
                ex.sendResponseHeaders(if (claimBarrier.await(5, TimeUnit.SECONDS)) 204 else 503, -1)
            }

            else -> {
                ex.sendResponseHeaders(404, -1)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun next(
        ex: HttpExchange,
        sessionId: String,
        body: String,
    ) {
        val session = sessions[sessionId] ?: return ex.sendResponseHeaders(404, -1)
        if (body.isNotBlank()) {
            runnerProtocolJson.decodeFromString(NextRequest.serializer(), body).completed?.let {
                session.pending.remove(it.opId)?.complete(it)
            }
        }
        if (session.openPolls.incrementAndGet() > 3) {
            session.openPolls.decrementAndGet()
            return ex.sendResponseHeaders(429, -1)
        }
        val op =
            try {
                runBlocking {
                    select {
                        session.ops.onReceiveCatching { it.getOrNull() }
                        onTimeout(POLL_MS) { null }
                    }
                }
            } finally {
                session.openPolls.decrementAndGet()
            }
        if (op == null) return ex.sendResponseHeaders(204, -1)
        val out = runnerProtocolJson.encodeToString(RunnerOp.serializer(), op).toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(200, out.size.toLong())
        ex.responseBody.write(out)
    }

    private suspend fun drive(session: FakeSession) {
        try {
            val root = session.submit(RunnerOp.CreateWorkspace("cw")).root!!
            repeat(2) { k ->
                session.submit(RunnerOp.Cmd("c$k", listOf("sh", "-c", "echo $k"), mapOf("PATH" to "/usr/bin:/bin"), null, 10_000, root))
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun `after many sessions closed by Homer, a full pool of requests still gets through`() =
        runBlocking {
            val client = HomerClient(base, "token", CIO.create(), pollTimeout = 10.seconds)
            val gate = Semaphore(CONCURRENCY)
            (0 until SESSIONS)
                .map { n ->
                    launch(Dispatchers.IO) {
                        gate.withPermit {
                            val session = FakeSession().also { sessions["s$n"] = it }
                            val driver = launch { drive(session) }
                            SessionWorker(client, ClaimResponse("s$n", n, "agent", listOf("light")), tmp.resolve("root"), 30.seconds).run()
                            driver.join()
                            sessions.remove("s$n")
                        }
                    }
                }.forEach { it.join() }

            claimBarrier = CountDownLatch(POOL_SIZE)
            val claims = (0 until POOL_SIZE).map { async(Dispatchers.IO) { runCatching { client.claim("instance") } } }.awaitAll()
            client.close()
            assertEquals(POOL_SIZE, claims.count { it.isSuccess }, "concurrent requests that got a connection out of $POOL_SIZE")
        }

    private companion object {
        const val SESSIONS = 600
        const val CONCURRENCY = 8
        const val POLL_MS = 3_000L

        // CIO's default maxConnectionsPerRoute, the pool HomerClient runs on in production.
        const val POOL_SIZE = 100
    }
}
