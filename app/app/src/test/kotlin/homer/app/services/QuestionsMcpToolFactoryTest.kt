package homer.app.services

import homer.app.fixtures.DispatchAnswerFixture
import homer.app.fixtures.PersistenceTestSupport
import homer.app.fixtures.SECRET_ANSWER
import homer.app.fixtures.TestFixtures
import homer.app.fixtures.TestFixtures.firstText
import homer.app.fixtures.all
import homer.app.fixtures.passthroughDispatchRecordService
import homer.app.models.NewRunRecord
import homer.app.models.QuestionsConfig
import homer.app.models.RunMessagesConfig
import homer.app.models.DispatchRegistration
import homer.app.services.persistence.RunMessagesRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuestionsMcpToolFactoryTest {
    private val connection = mockk<ClientConnection>(relaxed = true)

    @AfterEach
    fun teardown() {
        unmockkAll()
    }

    private fun service(config: QuestionsConfig = QuestionsConfig()) = PersistenceTestSupport.questionsService(config = config)

    private fun factory(
        service: QuestionsService,
        config: QuestionsConfig = QuestionsConfig(),
        dispatchRecordService: DispatchRecordService = passthroughDispatchRecordService(),
        dispatchGroupService: DispatchGroupService = mockk(relaxed = true),
        runMessagesService: RunMessagesService = mockk(relaxed = true),
    ) = QuestionsMcpToolFactory(
        questionsService = service,
        dispatchRecordService = dispatchRecordService,
        dispatchGroupService = dispatchGroupService,
        runMessagesService = runMessagesService,
        logger = TestFixtures.mockLogger(),
        waitPolicy = QuestionWaitPolicy(config.maxWaitSec),
    )

    private fun request(
        args: JsonObject? = null,
        progressToken: Int? = null,
    ) = CallToolRequest(
        CallToolRequestParams(
            name = "test",
            arguments = args,
            meta = progressToken?.let { RequestMeta(buildJsonObject { put("progressToken", it) }) },
        ),
    )

    private fun askArgs(
        text: String = "Proceed?",
        ttlSec: Int? = null,
    ) = buildJsonObject {
        put("text", text)
        ttlSec?.let { put("ttlSec", it) }
    }

    private fun structured(
        result: CallToolResult,
        key: String,
    ): String? = (result.structuredContent?.get(key) as? JsonPrimitive)?.content

    @Test
    fun `buildServer registers the question tools and check_messages`() {
        val server = factory(service()).buildServer(processId = 1)

        assertEquals(
            setOf(
                "ask_user",
                "check_answer",
                "ask_user_and_wait",
                "ask_and_dispatch",
                "ask_and_dispatch_group",
                "check_messages",
            ),
            server.tools.keys,
        )
    }

    @Test
    fun `ask_user creates an open question and instructs polling`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")

            val args =
                buildJsonObject {
                    put("text", "Deploy **now**?")
                    put(
                        "options",
                        buildJsonArray {
                            add(JsonPrimitive("yes"))
                            add(JsonPrimitive("no"))
                        },
                    )
                }
            val result = factory(service).askUser(1, request(args))

            assertEquals(false, result.isError == true)
            val questionId = assertNotNull(structured(result, "questionId"))
            assertEquals("OPEN", structured(result, "status"))
            assertTrue("check_answer" in firstText(result), "result must instruct re-polling: ${firstText(result)}")
            val question = assertNotNull(service.get(questionId))
            assertEquals("Deploy **now**?", question.text)
            assertEquals(listOf("yes", "no"), question.options)
        }

    @Test
    fun `ask_user without text is a tool error`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")

            val result = factory(service).askUser(1, request(buildJsonObject { }))

            assertEquals(true, result.isError)
        }

    @Test
    fun `ask_user on a terminal process is a tool error`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            service.expireForProcess(1)

            val result = factory(service).askUser(1, request(askArgs()))

            assertEquals(true, result.isError)
        }

    @Test
    fun `check_answer returns the answer once given`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            val question = service.ask(1, "Proceed?")
            service.answer(question.id, "yes, go")

            val result =
                factory(service).checkAnswer(1, request(buildJsonObject { put("questionId", question.id) }))

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals("yes, go", structured(result, "answer"))
            assertTrue("yes, go" in firstText(result))
        }

    @Test
    fun `check_answer waits for an answer mid-poll`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            val question = service.ask(1, "Proceed?")
            launch {
                delay(2_000)
                service.answer(question.id, "late yes")
            }

            val result =
                factory(service).checkAnswer(
                    1,
                    request(
                        buildJsonObject {
                            put("questionId", question.id)
                            put("waitSec", 10)
                        },
                    ),
                )

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals(2_000, currentTime)
        }

    @Test
    fun `check_answer clamps waitSec to 50 seconds and stays resumable`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            val question = service.ask(1, "Proceed?")

            val result =
                factory(service).checkAnswer(
                    1,
                    request(
                        buildJsonObject {
                            put("questionId", question.id)
                            put("waitSec", 500)
                        },
                    ),
                )

            assertEquals("OPEN", structured(result, "status"))
            assertNull(structured(result, "answer"))
            assertTrue("check_answer" in firstText(result), "OPEN result must instruct re-polling")
            assertEquals(50_000, currentTime)
        }

    @Test
    fun `check_answer reads unknown and foreign questions as the same not found error`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            service.registerProcess(2, "agent-b")
            val foreign = service.ask(2, "other process question")
            val factory = factory(service)

            val unknown = factory.checkAnswer(1, request(buildJsonObject { put("questionId", "nope") }))
            val crossProcess = factory.checkAnswer(1, request(buildJsonObject { put("questionId", foreign.id) }))

            assertEquals(true, unknown.isError)
            assertEquals(true, crossProcess.isError)
            assertEquals(
                firstText(unknown).replace("nope", "X"),
                firstText(crossProcess).replace(foreign.id, "X"),
                "foreign ids must be indistinguishable from unknown ones",
            )
        }

    @Test
    fun `ask_user_and_wait returns the answer and sends progress between chunks`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            launch {
                delay(40_000)
                val open = service.all(QuestionsService.QuestionStatus.OPEN).single()
                service.answer(open.id, "answered mid-hold")
            }

            val result =
                factory(service).askUserAndWait(connection, 1, request(askArgs(), progressToken = 7))

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals("answered mid-hold", structured(result, "answer"))
            // 40s of 15s chunks = notifications after 15s and 30s.
            coVerify(exactly = 2) { connection.notification(any(), any()) }
        }

    @Test
    fun `ask_user_and_wait carries on when a progress notification cannot be sent`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            coEvery { connection.notification(any(), any()) } throws IllegalStateException("stream closed")
            launch {
                delay(40_000)
                val open = service.all(QuestionsService.QuestionStatus.OPEN).single()
                service.answer(open.id, "answered mid-hold")
            }

            val result =
                factory(service).askUserAndWait(connection, 1, request(askArgs(), progressToken = 7))

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals("answered mid-hold", structured(result, "answer"))
            coVerify(exactly = 2) { connection.notification(any(), any()) }
        }

    @Test
    fun `ask_user_and_wait holds ttlSec in hold chunks, the last one only the remainder`() =
        runTest {
            val service = spyk(service())
            service.registerProcess(1, "agent-a")

            val result =
                factory(service).askUserAndWait(connection, 1, request(askArgs(ttlSec = 20), progressToken = 7))

            assertEquals("OPEN", structured(result, "status"))
            // 20 s of TTL: a full 15 s chunk, then the 5 s remainder — never the
            // 15 s chunk overshooting the TTL.
            coVerify(exactly = 1) { service.awaitAnswer(any(), 15) }
            coVerify(exactly = 1) { service.awaitAnswer(any(), 5) }
            assertEquals(20_000, currentTime)
            coVerify(exactly = 1) { connection.notification(any(), any()) }
        }

    @Test
    fun `ask_user_and_wait with a ttlSec of exactly one chunk sends no progress notification`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")

            val result =
                factory(service).askUserAndWait(connection, 1, request(askArgs(ttlSec = 15), progressToken = 7))

            assertEquals("OPEN", structured(result, "status"))
            assertEquals(15_000, currentTime)
            // The chunk boundary is exclusive: nothing is left to report progress about.
            coVerify(exactly = 0) { connection.notification(any(), any()) }
        }

    @Test
    fun `ask_user_and_wait returns an answer that lands in the final short chunk`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            launch {
                delay(17_000)
                val open = service.all(QuestionsService.QuestionStatus.OPEN).single()
                service.answer(open.id, "in the last chunk")
            }

            val result =
                factory(service).askUserAndWait(connection, 1, request(askArgs(ttlSec = 20), progressToken = 7))

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals("in the last chunk", structured(result, "answer"))
            assertEquals(17_000, currentTime)
        }

    @Test
    fun `ask_user_and_wait without a progressToken sends no notifications`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            launch {
                delay(20_000)
                val open = service.all(QuestionsService.QuestionStatus.OPEN).single()
                service.answer(open.id, "ok")
            }

            val result = factory(service).askUserAndWait(connection, 1, request(askArgs()))

            assertEquals("ANSWERED", structured(result, "status"))
            coVerify(exactly = 0) { connection.notification(any(), any()) }
        }

    @Test
    fun `ask_user_and_wait times out OPEN with re-poll instructions`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")

            val result =
                factory(service).askUserAndWait(connection, 1, request(askArgs(ttlSec = 30)))

            assertEquals("OPEN", structured(result, "status"))
            assertTrue("check_answer" in firstText(result), "timeout must instruct re-polling: ${firstText(result)}")
            assertEquals(30_000, currentTime)
        }

    @Test
    fun `the wait policy clamps a requested ttl to its maximum`() {
        val policy = QuestionWaitPolicy(maxWaitSec = 60)

        assertEquals(60, policy.ttlSec(5_000.0), "a ttl past the cap is clamped to it")
        assertEquals(7, policy.ttlSec(7.0))
        assertEquals(1, policy.ttlSec(0.0), "a ttl below one second is floored at one")
        assertEquals(60, policy.ttlSec(null), "an absent ttl is the cap")
        assertEquals(15, policy.holdChunkSec)
    }

    @Test
    fun `ask_user_and_wait clamps ttl to maxWaitSec`() =
        runTest {
            val config = QuestionsConfig(maxWaitSec = 60)
            val service = service(config)
            service.registerProcess(1, "agent-a")

            val result =
                factory(service, config).askUserAndWait(connection, 1, request(askArgs(ttlSec = 5_000)))

            assertEquals("OPEN", structured(result, "status"))
            assertEquals(60_000, currentTime)
        }

    @Test
    fun `ask_user_and_wait reports expiry when the process turns terminal`() =
        runTest {
            val service = service()
            service.registerProcess(1, "agent-a")
            launch {
                delay(5_000)
                service.expireForProcess(1)
            }

            val result = factory(service).askUserAndWait(connection, 1, request(askArgs()))

            assertEquals("EXPIRED", structured(result, "status"))
            assertTrue("EXPIRED" in firstText(result))
        }

    @Test
    fun `check_answer masks a dispatch-bound answer whose answerParam is secret for the target`() =
        runBlocking {
            val f = DispatchAnswerFixture()
            val factory = factory(f.questions, dispatchRecordService = f.dispatchRecords)

            val result = factory.checkAnswer(7, request(buildJsonObject { put("questionId", f.questionId) }))

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals("***", structured(result, "answer"))
            assertFalse(SECRET_ANSWER in firstText(result), firstText(result))
        }

    @Test
    fun `check_answer masks a group member's answer under the group's secret answerParam`() =
        runBlocking {
            val f = DispatchAnswerFixture(group = true)
            val factory = factory(f.questions, dispatchRecordService = f.dispatchRecords)

            val result = factory.checkAnswer(7, request(buildJsonObject { put("questionId", f.questionId) }))

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals("***", structured(result, "answer"))
            assertFalse(SECRET_ANSWER in firstText(result), firstText(result))
        }

    @Test
    fun `check_answer serves a dispatch-bound answer whose answerParam is not secret unchanged`() =
        runBlocking {
            val f = DispatchAnswerFixture(secretAtRegistration = false, secretNow = false)
            val factory = factory(f.questions, dispatchRecordService = f.dispatchRecords)

            val result = factory.checkAnswer(7, request(buildJsonObject { put("questionId", f.questionId) }))

            assertEquals(SECRET_ANSWER, structured(result, "answer"))
            assertTrue(SECRET_ANSWER in firstText(result))
        }

    @Test
    fun `ask_user_and_wait masks a dispatch-bound answer whose answerParam is secret for the target`() =
        runBlocking {
            val f = DispatchAnswerFixture()
            // The tool mints its own question, never dispatch-bound, so `ask` hands it the fixture's
            // answered one: the outlet masks whatever question it returns (ADR-0052).
            val questions = spyk(f.questions)
            coEvery { questions.ask(7, any(), any()) } returns assertNotNull(f.questions.get(f.questionId))
            val factory = factory(questions, dispatchRecordService = f.dispatchRecords)

            val result = factory.askUserAndWait(connection, 7, request(askArgs()))

            assertEquals("ANSWERED", structured(result, "status"))
            assertEquals("***", structured(result, "answer"))
            assertFalse(SECRET_ANSWER in firstText(result), firstText(result))
        }

    @Test
    fun `ask_and_dispatch tool creates a dispatch and returns ids`() =
        runTest {
            val dispatchRecordService = mockk<DispatchRecordService>()
            coEvery {
                dispatchRecordService.create(
                    DispatchRegistration(5, "handler", "reply", mapOf("p1" to "v1"), null),
                    "q",
                    emptyList(),
                )
            } returns DispatchRecordService.CreateResult(dispatchId = 11, questionId = "qid-1")
            val factory = factory(service(), dispatchRecordService = dispatchRecordService)

            val args =
                buildJsonObject {
                    put("text", "q")
                    put("agent", "handler")
                    put("answerParam", "reply")
                    put("params", buildJsonObject { put("p1", "v1") })
                }
            val result = factory.askAndDispatch(processId = 5, request(args))

            assertFalse(result.isError ?: false)
            assertTrue(firstText(result).contains("qid-1"))
        }

    private suspend fun inbox(): Pair<RunMessagesService, Int> {
        val db = PersistenceTestSupport.tempDatabase()
        val pm = PersistenceTestSupport.processManager(db = db)
        val id = pm.obtainProcessId(NewRunRecord("agent-a"))
        val messages =
            RunMessagesService(RunMessagesRepository(db), ProcessEventBroadcaster(), RunMessagesConfig(), TestFixtures.mockLogger())
        return messages to id
    }

    @Test
    fun `check_messages returns the queued messages and marks them delivered`() =
        runTest {
            val (messages, id) = inbox()
            val service = service()
            service.registerProcess(id, "agent-a")
            val sent = messages.send(id, "alice", "use the staging cluster")

            val result = factory(service, runMessagesService = messages).checkMessages(id)

            assertFalse(result.isError ?: false)
            assertEquals(RunMessageHookOutput.contextText(listOf(sent)), firstText(result))
            assertEquals(listOf(RunMessageStatus.DELIVERED), messages.list(id).map { it.status })
        }

    @Test
    fun `check_messages with an empty inbox says so`() =
        runTest {
            val (messages, id) = inbox()
            val service = service()
            service.registerProcess(id, "agent-a")

            val result = factory(service, runMessagesService = messages).checkMessages(id)

            assertFalse(result.isError ?: false)
            assertEquals("No messages from the operator.", firstText(result))
        }

    @Test
    fun `check_messages on a closed run is a tool error and leaves the messages queued`() =
        runTest {
            val (messages, id) = inbox()
            val service = service()
            service.registerProcess(id, "agent-a")
            messages.send(id, "alice", "too late")
            service.expireForProcess(id)

            val result = factory(service, runMessagesService = messages).checkMessages(id)

            assertEquals(true, result.isError)
            assertEquals(listOf(RunMessageStatus.QUEUED), messages.list(id).map { it.status })
        }
}
