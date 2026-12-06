package homer.app.routes

import homer.app.apiJson
import homer.app.fixtures.DispatchAnswerFixture
import homer.app.fixtures.PersistenceTestSupport
import homer.app.fixtures.SECRET_ANSWER
import homer.app.fixtures.authorizerFor
import homer.app.fixtures.installGrantsApp
import homer.app.fixtures.mountApiV1Routes
import homer.app.models.Action
import homer.app.models.Agent
import homer.app.models.AgentDispatchConfig
import homer.app.models.ErrorResponse
import homer.app.models.Grant
import homer.app.models.NewRunRecord
import homer.app.models.ProcessInfo
import homer.app.models.ProcessInfoResponse
import homer.app.models.ProcessListResponse
import homer.app.models.ProcessStatus
import homer.app.models.QuestionResponse
import homer.app.models.QuestionsConfig
import homer.app.models.QuestionsListResponse
import homer.app.models.RunStartRequest
import homer.app.models.TokenConfig
import homer.app.services.AgentRunStarter
import homer.app.services.AgentsService
import homer.app.services.Authorizer
import homer.app.services.DispatchGroupService
import homer.app.services.DispatchRecordService
import homer.app.services.DispatchService
import homer.app.services.DispatchStatus
import homer.app.services.ProcessEventBroadcaster
import homer.app.services.ProcessManager
import homer.app.services.QuestionsService
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuestionsRoutesTest {
    private fun newService(broadcaster: ProcessEventBroadcaster = ProcessEventBroadcaster()) =
        PersistenceTestSupport.questionsService(broadcaster = broadcaster)

    /** The ApiDeps an [installGrantsApp] mount needs: grants, questions, answer masking and process rows. */
    private fun grantsDeps(
        authorizer: Authorizer,
        questionsService: QuestionsService,
        processManager: ProcessManager,
        dispatchService: DispatchService = mockk(relaxed = true),
        dispatchRecordService: DispatchRecordService = mockk(relaxed = true),
        agentsService: AgentsService = mockk(relaxed = true),
    ): ApiDeps =
        mockk(relaxed = true) {
            every { this@mockk.authorizer } returns authorizer
            every { this@mockk.questionsService } returns questionsService
            every { this@mockk.processManager } returns processManager
            every { this@mockk.dispatchService } returns dispatchService
            every { this@mockk.dispatchRecordService } returns dispatchRecordService
            every { this@mockk.agentsService } returns agentsService
        }

    private suspend fun HttpClient.answer(
        token: String,
        questionId: String,
    ) = post("/api/v1/questions/$questionId/answer") {
        header(HttpHeaders.Authorization, "Bearer $token")
        contentType(ContentType.Application.Json)
        setBody("""{"answer":"yes, go"}""")
    }

    private suspend fun HttpClient.answerWith(
        questionId: String,
        answer: String,
    ) = post("/api/v1/questions/$questionId/answer") {
        contentType(ContentType.Application.Json)
        setBody("""{"answer":"$answer"}""")
    }

    /** The same call as [answer], with the raw [body] the caller sends instead of a decodable answer. */
    private suspend fun HttpClient.answerRaw(
        token: String,
        questionId: String,
        body: String,
    ) = post("/api/v1/questions/$questionId/answer") {
        header(HttpHeaders.Authorization, "Bearer $token")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    /** A two-question group on origin process 7, with the services the answer route resolves. */
    private class GroupFixture(
        val questions: QuestionsService,
        val agents: AgentsService,
        val dispatches: DispatchService,
        val dispatchRecords: DispatchRecordService,
        val runStarter: AgentRunStarter,
        val created: DispatchGroupService.CreateResult,
    )

    /**
     * A group of two questions to a dispatch-enabled `handler`, created at [createdAt] and swept at [sweepAt];
     * the real clock keeps a default-TTL group unlapsed. [secretAnswer] makes the group's `answerParam` a
     * `secret: true` input of the target.
     */
    private fun groupFixture(
        ttlSec: Int? = null,
        createdAt: Long = System.currentTimeMillis() / 1000,
        sweepAt: Long = createdAt,
        secretAnswer: Boolean = false,
    ): GroupFixture {
        val db = PersistenceTestSupport.tempDatabase()
        val questions = PersistenceTestSupport.questionsService(db = db)
        val handler = mockk<Agent>(relaxed = true)
        every { handler.dispatch } returns AgentDispatchConfig(enabled = true)
        if (secretAnswer) {
            every { handler.secretEnvNames } returns setOf("ANSWER")
            every { handler.secretParamNames } returns setOf("answer")
        }
        val agents = mockk<AgentsService> { every { this@mockk.agents } returns mapOf("handler" to handler) }
        val runStarter = mockk<AgentRunStarter>()
        val dispatches =
            PersistenceTestSupport.dispatchService(
                db = db,
                questionsService = questions,
                agentsService = agents,
                runStarter = runStarter,
                inputResolver = mockk(relaxed = true),
                nowSec = { sweepAt },
            )
        val dispatchRecords =
            PersistenceTestSupport.dispatchRecordService(
                db = db,
                questionsService = questions,
                agentsService = agents,
                inputResolver = mockk(relaxed = true),
                nowSec = { sweepAt },
            )
        val groups =
            PersistenceTestSupport.dispatchGroupService(
                db = db,
                questionsService = questions,
                agentsService = agents,
                inputResolver = mockk(relaxed = true),
                nowSec = { createdAt },
            )
        val created =
            runBlocking {
                questions.registerProcess(7, "asker")
                groups.create(
                    7,
                    listOf("First?", "Second?").map { DispatchGroupService.QuestionSpec(it) },
                    "handler",
                    "answer",
                    emptyMap(),
                    ttlSec,
                )
            }
        return GroupFixture(questions, agents, dispatches, dispatchRecords, runStarter, created)
    }

    @Test
    fun `each member question of a group answers independently and carries the group annotation`() =
        testApplication {
            val f = groupFixture()
            coEvery { f.runStarter.start(any(), any(), any(), any()) } returns 42
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { agentsService } returns f.agents
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
            }

            val inbox =
                apiJson.decodeFromString<QuestionsListResponse>(client.get("/api/v1/questions").bodyAsText())
            assertEquals(listOf("First?", "Second?"), inbox.questions.map { it.text })
            // Each member carries the group's dispatch, which is what the console inbox annotates.
            assertEquals(
                listOf(f.created.dispatchId, f.created.dispatchId),
                inbox.questions.map { it.dispatch?.id },
            )

            // One member answered: the group is still short of its gate, so nothing fires.
            assertEquals(HttpStatusCode.OK, client.answerWith(f.created.questionIds[0], "one").status)
            coVerify(exactly = 0) { f.runStarter.start(any(), any(), any(), any()) }
            assertEquals(DispatchStatus.PENDING, runBlocking { f.dispatchRecords.get(f.created.dispatchId) }?.status)

            // The last one fires the target exactly once.
            assertEquals(HttpStatusCode.OK, client.answerWith(f.created.questionIds[1], "two").status)
            coVerify(exactly = 1) { f.runStarter.start(any(), any(), any(), any()) }
            assertEquals(DispatchStatus.DISPATCHED, runBlocking { f.dispatchRecords.get(f.created.dispatchId) }?.status)
        }

    @Test
    fun `an answer after the group was cancelled is rejected and fires nothing`() =
        testApplication {
            val f = groupFixture()
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
            }
            runBlocking { f.dispatchRecords.cancel(f.created.dispatchId) }

            // The member questions went with the group, so there is nothing left to answer.
            assertEquals(HttpStatusCode.NotFound, client.answerWith(f.created.questionIds.first(), "one").status)
            coVerify(exactly = 0) { f.runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `an answer after the group expired is rejected and fires nothing`() =
        testApplication {
            val f = groupFixture(ttlSec = 30, createdAt = 1_000L, sweepAt = 1_031L)
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
            }
            runBlocking { f.dispatchRecords.sweepExpired() }

            assertEquals(HttpStatusCode.NotFound, client.answerWith(f.created.questionIds.first(), "one").status)
            coVerify(exactly = 0) { f.runStarter.start(any(), any(), any(), any()) }
        }

    // ---------- a dispatch-bound answer is the target's input: masked on the read outlets ----------

    /** A READ grant on [agent] alone, the viewer the questions list serves. */
    private fun readOnlyTokens(agent: String = "asker") =
        mapOf("bob" to TokenConfig(token = "read-token", grants = listOf(Grant(listOf(agent), listOf(Action.READ)))))

    @Test
    fun `GET questions masks a dispatch-bound answer whose answerParam is secret for the target`() =
        testApplication {
            val f = DispatchAnswerFixture()
            val tokens = readOnlyTokens()
            application {
                installGrantsApp(
                    tokens,
                    grantsDeps(authorizerFor(tokens), f.questions, mockk(relaxed = true), f.dispatches, f.dispatchRecords, f.agents),
                )
            }

            val response = client.get("/api/v1/questions") { header(HttpHeaders.Authorization, "Bearer read-token") }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = apiJson.decodeFromString<QuestionsListResponse>(response.bodyAsText())
            assertEquals(listOf(f.questionId), body.questions.map { it.id })
            assertEquals("***", body.questions.single().answer)
            assertTrue(SECRET_ANSWER !in response.bodyAsText(), response.bodyAsText())
        }

    @Test
    fun `GET questions masks a dispatch-bound answer the registration snapshot alone marks secret`() =
        testApplication {
            // The target's `secret: true` flag was removed before the read: the snapshot still masks.
            val f = DispatchAnswerFixture(secretAtRegistration = true, secretNow = false)
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
                every { agentsService } returns f.agents
            }

            val body = apiJson.decodeFromString<QuestionsListResponse>(client.get("/api/v1/questions").bodyAsText())

            assertEquals("***", body.questions.single().answer)
        }

    @Test
    fun `GET questions masks a dispatch-bound answer when the target agent is gone`() =
        testApplication {
            val f = DispatchAnswerFixture()
            f.agentsByName.remove("handler")
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
                every { agentsService } returns f.agents
            }

            val body = apiJson.decodeFromString<QuestionsListResponse>(client.get("/api/v1/questions").bodyAsText())

            assertEquals("***", body.questions.single().answer)
        }

    @Test
    fun `GET questions serves a non-secret dispatch answer and a plain question unchanged`() =
        testApplication {
            val f = DispatchAnswerFixture(secretAtRegistration = false, secretNow = false)
            runBlocking {
                val plain = f.questions.ask(7, "Plain?")
                f.questions.answer(plain.id, "plain answer")
            }
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
                every { agentsService } returns f.agents
            }

            val body = apiJson.decodeFromString<QuestionsListResponse>(client.get("/api/v1/questions").bodyAsText())

            assertEquals(
                mapOf("Proceed?" to SECRET_ANSWER, "Plain?" to "plain answer"),
                body.questions.associate { it.text to it.answer },
            )
        }

    @Test
    fun `GET questions masks a group member's answer under the group's secret answerParam`() =
        testApplication {
            val f = groupFixture(secretAnswer = true)
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
                every { agentsService } returns f.agents
            }
            assertEquals(HttpStatusCode.OK, client.answerWith(f.created.questionIds.first(), SECRET_ANSWER).status)

            val body = apiJson.decodeFromString<QuestionsListResponse>(client.get("/api/v1/questions").bodyAsText())

            // The answered member is masked; the still-OPEN one has no answer to serve.
            assertEquals(listOf("***", null), body.questions.map { it.answer })
        }

    @Test
    fun `GET questions lists all questions`() =
        testApplication {
            val service = newService()
            runBlocking {
                service.registerProcess(1, "agent-a")
                service.ask(1, "one")
                service.ask(1, "two")
            }
            mountApiV1Routes { every { questionsService } returns service }

            val response = client.get("/api/v1/questions")

            assertEquals(HttpStatusCode.OK, response.status)
            val body = apiJson.decodeFromString<QuestionsListResponse>(response.bodyAsText())
            assertEquals(listOf("one", "two"), body.questions.map { it.text })
        }

    @Test
    fun `GET questions filters by status and processId`() =
        testApplication {
            val service = newService()
            val answeredId =
                runBlocking {
                    service.registerProcess(1, "agent-a")
                    service.registerProcess(2, "agent-b")
                    val q = service.ask(1, "answered one")
                    service.ask(2, "open one")
                    service.answer(q.id, "done").id
                }
            mountApiV1Routes { every { questionsService } returns service }

            val byStatus =
                apiJson.decodeFromString<QuestionsListResponse>(
                    client.get("/api/v1/questions?status=answered").bodyAsText(),
                )
            assertEquals(listOf(answeredId), byStatus.questions.map { it.id })

            val byProcess =
                apiJson.decodeFromString<QuestionsListResponse>(
                    client.get("/api/v1/questions?processId=2").bodyAsText(),
                )
            assertEquals(listOf("open one"), byProcess.questions.map { it.text })
        }

    @Test
    fun `GET questions with invalid status responds 400`() =
        testApplication {
            mountApiV1Routes { every { questionsService } returns newService() }

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/questions?status=bogus").status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/questions?processId=abc").status)
        }

    @Test
    fun `GET questions rejects a limit outside 1 to 1000 and a negative offset with exact bodies`() =
        testApplication {
            mountApiV1Routes { every { questionsService } returns newService() }

            // The questions list shares recordPageParams with the dispatch and continuation lists,
            // so a regression in the shared helper must show up in this family's own error body.
            val cases =
                listOf(
                    "limit=0" to "Validation error for 'limit': Must be between 1 and 1000",
                    "limit=1001" to "Validation error for 'limit': Must be between 1 and 1000",
                    "offset=-1" to "Validation error for 'offset': Must be >= 0",
                )
            for ((query, message) in cases) {
                val response = client.get("/api/v1/questions?$query")

                assertEquals(HttpStatusCode.BadRequest, response.status, query)
                assertEquals(apiJson.encodeToString(ErrorResponse(msg = message)), response.bodyAsText(), query)
            }
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/questions?limit=1000&offset=0").status)
        }

    @Test
    fun `POST answer resolves the question`() =
        testApplication {
            val service = newService()
            val question =
                runBlocking {
                    service.registerProcess(1, "agent-a")
                    service.ask(1, "Proceed?")
                }
            mountApiV1Routes { every { questionsService } returns service }

            val response =
                client.post("/api/v1/questions/${question.id}/answer") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"answer":"yes, go"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = apiJson.decodeFromString<QuestionResponse>(response.bodyAsText())
            assertEquals("ANSWERED", body.status)
            assertEquals("yes, go", body.answer)
            assertEquals("ANSWERED", runBlocking { service.get(question.id) }?.status?.name)
        }

    @Test
    fun `POST answer echoes the answer the caller just supplied even when the target declares it secret`() =
        testApplication {
            val f = DispatchAnswerFixture(answered = false)
            mountApiV1Routes {
                every { questionsService } returns f.questions
                every { dispatchService } returns f.dispatches
                every { dispatchRecordService } returns f.dispatchRecords
                every { agentsService } returns f.agents
            }

            val response = client.answerWith(f.questionId, SECRET_ANSWER)

            assertEquals(HttpStatusCode.OK, response.status)
            val body = apiJson.decodeFromString<QuestionResponse>(response.bodyAsText())
            assertEquals("ANSWERED", body.status)
            assertEquals(SECRET_ANSWER, body.answer)
        }

    @Test
    fun `POST answer still succeeds without a dispatch when the dispatch fire fails`() =
        testApplication {
            val service = newService()
            val question =
                runBlocking {
                    service.registerProcess(1, "agent-a")
                    service.ask(1, "Proceed?")
                }
            val dispatches = mockk<DispatchService>()
            coEvery { dispatches.fire(any(), any()) } throws IllegalStateException("db down")
            mountApiV1Routes {
                every { questionsService } returns service
                every { dispatchService } returns dispatches
            }

            val response =
                client.post("/api/v1/questions/${question.id}/answer") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"answer":"yes, go"}""")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = apiJson.decodeFromString<QuestionResponse>(response.bodyAsText())
            assertEquals("ANSWERED", body.status)
            assertNull(body.dispatch)
            coVerify(exactly = 1) { dispatches.fire(question.id, "yes, go") }
        }

    @Test
    fun `POST answer over maxTextLength responds 400 and leaves the question open`() =
        testApplication {
            val service = PersistenceTestSupport.questionsService(config = QuestionsConfig(maxTextLength = 10))
            val question =
                runBlocking {
                    service.registerProcess(1, "agent-a")
                    service.ask(1, "Proceed?")
                }
            mountApiV1Routes { every { questionsService } returns service }

            val response = client.answerWith(question.id, "y".repeat(11))

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("OPEN", runBlocking { service.get(question.id) }?.status?.name)
        }

    @Test
    fun `POST answer on unknown id responds 404`() =
        testApplication {
            mountApiV1Routes { every { questionsService } returns newService() }

            val response =
                client.post("/api/v1/questions/nope/answer") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"answer":"yes"}""")
                }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `POST answer without control responds 404 identical to an unknown id`() =
        testApplication {
            val service = newService()
            val question =
                runBlocking {
                    service.registerProcess(7, "deploy")
                    service.ask(7, "Proceed?")
                }
            // READ only on "deploy": the question is visible, answering it is not.
            val tokens = mapOf("bob" to TokenConfig(token = "read-token", grants = listOf(Grant(listOf("deploy"), listOf(Action.READ)))))
            val processManager =
                mockk<ProcessManager>(relaxed = true) {
                    coEvery { getProcessInfo(any()) } returns
                        ProcessInfo(id = 7, status = ProcessStatus.WORKING, agentName = "deploy", owner = "alice")
                }
            application { installGrantsApp(tokens, grantsDeps(authorizerFor(tokens), service, processManager)) }

            val denied = client.answer("read-token", question.id)
            val unknown = client.answer("read-token", "nope")
            // The body is decoded only after the gate, so a malformed body cannot turn the denial into a 400.
            val deniedMalformed = client.answerRaw("read-token", question.id, """{not json""")
            val unknownMalformed = client.answerRaw("read-token", "nope", """{not json""")

            assertEquals(HttpStatusCode.NotFound, denied.status)
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertEquals(HttpStatusCode.NotFound, deniedMalformed.status)
            assertEquals(HttpStatusCode.NotFound, unknownMalformed.status)
            assertEquals("Question not found", apiJson.decodeFromString<ErrorResponse>(deniedMalformed.bodyAsText()).msg)
            assertEquals(unknown.bodyAsText(), denied.bodyAsText())
            assertEquals(denied.bodyAsText(), deniedMalformed.bodyAsText())
            assertEquals(denied.bodyAsText(), unknownMalformed.bodyAsText())
            assertEquals("OPEN", runBlocking { service.get(question.id) }?.status?.name)
        }

    @Test
    fun `POST answer with control still rejects a malformed body with 400`() =
        testApplication {
            val service = newService()
            val question =
                runBlocking {
                    service.registerProcess(7, "deploy")
                    service.ask(7, "Proceed?")
                }
            val tokens =
                mapOf(
                    "bob" to
                        TokenConfig(
                            token = "control-token",
                            grants = listOf(Grant(listOf("deploy"), listOf(Action.READ, Action.CONTROL))),
                        ),
                )
            val processManager = mockk<ProcessManager>(relaxed = true) { coEvery { getProcessInfo(any()) } returns null }
            application { installGrantsApp(tokens, grantsDeps(authorizerFor(tokens), service, processManager)) }

            // The gate passes, so the body is read and its decode failure is the caller's own 400.
            val response = client.answerRaw("control-token", question.id, """{not json""")

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("Invalid JSON body: expected { answer }", apiJson.decodeFromString<ErrorResponse>(response.bodyAsText()).msg)
            assertEquals("OPEN", runBlocking { service.get(question.id) }?.status?.name)
        }

    @Test
    fun `POST answer falls back to the question's agent when its process is purged`() =
        testApplication {
            val service = newService()
            val question =
                runBlocking {
                    service.registerProcess(7, "deploy")
                    service.ask(7, "Proceed?")
                }
            // Dispatch-bound questions outlive their asking process: the row is
            // gone, so only the question's own agentName can carry the grant check.
            val tokens =
                mapOf(
                    "bob" to
                        TokenConfig(
                            token = "control-token",
                            grants = listOf(Grant(listOf("deploy"), listOf(Action.READ, Action.CONTROL))),
                        ),
                )
            val processManager = mockk<ProcessManager>(relaxed = true) { coEvery { getProcessInfo(any()) } returns null }
            application { installGrantsApp(tokens, grantsDeps(authorizerFor(tokens), service, processManager)) }

            val response = client.answer("control-token", question.id)

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("ANSWERED", runBlocking { service.get(question.id) }?.status?.name)
        }

    @Test
    fun `POST answer twice responds 409`() =
        testApplication {
            val service = newService()
            val question =
                runBlocking {
                    service.registerProcess(1, "agent-a")
                    val q = service.ask(1, "Proceed?")
                    service.answer(q.id, "first")
                    q
                }
            mountApiV1Routes { every { questionsService } returns service }

            val response =
                client.post("/api/v1/questions/${question.id}/answer") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"answer":"second"}""")
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
        }

    @Test
    fun `status all rows carry openQuestions counts`() =
        testApplication {
            // The list reads the counts with its page, so both share one database.
            val db = PersistenceTestSupport.tempDatabase()
            val service = PersistenceTestSupport.questionsService(db = db)
            val pm = PersistenceTestSupport.processManager(db = db)
            runBlocking {
                val id = pm.obtainProcessId(NewRunRecord("agent-a"))
                service.registerProcess(id, "agent-a")
                service.ask(id, "one")
                service.ask(id, "two")
            }
            mountApiV1Routes {
                every { questionsService } returns service
                every { processManager } returns pm
            }

            val response = client.get("/api/v1/status/all")

            assertEquals(HttpStatusCode.OK, response.status)
            val body = apiJson.decodeFromString<ProcessListResponse>(response.bodyAsText())
            assertEquals(2, body.processes.single().openQuestions)
        }

    @Test
    fun `single process status carries openQuestions count`() =
        testApplication {
            val service = newService()
            val pm = PersistenceTestSupport.processManager()
            val processId =
                runBlocking {
                    val id = pm.obtainProcessId(NewRunRecord("agent-a"))
                    service.registerProcess(id, "agent-a")
                    service.ask(id, "one")
                    id
                }
            mountApiV1Routes {
                every { questionsService } returns service
                every { processManager } returns pm
            }

            val response = client.get("/api/v1/status/$processId")

            assertEquals(HttpStatusCode.OK, response.status)
            val body = apiJson.decodeFromString<ProcessInfoResponse>(response.bodyAsText())
            assertEquals(1, body.openQuestions)
        }

    @Test
    fun `stream processes emits a ping comment immediately on connect`() =
        testApplication {
            val broadcaster = ProcessEventBroadcaster()
            val service = newService(broadcaster)
            mountApiV1Routes {
                every { questionsService } returns service
                every { processEventBroadcaster } returns broadcaster
            }

            // No events are emitted: the first bytes must be the connect ping that
            // flushes the response headers (Netty defers them until the first write).
            client.prepareGet("/api/v1/stream/processes").execute { response ->
                val channel = response.bodyAsChannel()
                val firstLine =
                    withTimeout(5_000) {
                        channel.readLine()
                    }
                assertEquals(": ping", firstLine)
            }
        }

    @Test
    fun `stream processes forwards question asked answered and expired events`() =
        testApplication {
            val broadcaster = ProcessEventBroadcaster()
            val service = newService(broadcaster)
            runBlocking { service.registerProcess(1, "agent-a") }
            mountApiV1Routes {
                every { questionsService } returns service
                every { processEventBroadcaster } returns broadcaster
            }

            client.prepareGet("/api/v1/stream/processes").execute { response ->
                coroutineScope {
                    val trigger =
                        launch {
                            delay(300)
                            val q = service.ask(1, "Proceed?")
                            service.answer(q.id, "yes")
                            service.ask(1, "Still there?")
                            service.expireForProcess(1)
                        }
                    val channel = response.bodyAsChannel()
                    val seen = mutableListOf<String>()
                    withTimeout(10_000) {
                        while (true) {
                            val line = channel.readLine() ?: break
                            if (line.startsWith("event: ")) seen += line.removePrefix("event: ")
                            if ("question.expired" in seen) break
                        }
                    }
                    trigger.join()
                    assertTrue("question.asked" in seen, "expected question.asked in $seen")
                    assertTrue("question.answered" in seen, "expected question.answered in $seen")
                    assertTrue("question.expired" in seen, "expected question.expired in $seen")
                }
            }
        }
}
