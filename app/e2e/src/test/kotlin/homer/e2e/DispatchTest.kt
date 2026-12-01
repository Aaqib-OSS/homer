package homer.e2e

import homer.e2e.support.Awaits
import homer.e2e.support.E2e
import homer.e2e.support.E2eTestBase
import homer.e2e.support.HomerApi
import homer.e2e.support.ProcessList
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DispatchTest : E2eTestBase() {
    @Test
    fun `ask-and-dispatch fires the target agent with the operator answer`() =
        runBlocking {
            val askerId = HomerApi.startRun("dispatcher")
            // The dispatcher registers and returns — the dispatch outlives the run.
            assertEquals("FINISHED", Awaits.awaitTerminal(askerId).status)

            val dispatch =
                Awaits.awaitNotNull("PENDING dispatch registered by process $askerId") {
                    HomerApi.dispatches(status = "PENDING").dispatches.firstOrNull { it.originProcessId == askerId }
                }
            assertEquals("echo", dispatch.agentName)
            assertEquals("message", dispatch.answerParam)

            val question =
                Awaits.awaitNotNull("dispatch-bound question ${dispatch.questionId}") {
                    HomerApi
                        .questions(processId = askerId)
                        .questions
                        .firstOrNull { it.id == dispatch.questionId }
                }
            assertEquals("OPEN", question.status, "dispatch-bound question must survive the asker's terminal state")
            assertNotNull(question.dispatch, "question must carry its dispatch annotation")

            assertEquals(HttpStatusCode.OK, HomerApi.answer(question.id, "ping").status)

            val fired =
                Awaits.awaitNotNull("dispatch ${dispatch.id} to fire") {
                    HomerApi
                        .dispatches()
                        .dispatches
                        .firstOrNull { it.id == dispatch.id && it.status == "DISPATCHED" && it.dispatchedProcessId != null }
                }
            val target = Awaits.awaitTerminal(fired.dispatchedProcessId!!)
            assertEquals("echo", target.agentName)
            assertEquals("FINISHED", target.status)
            assertTrue(
                HomerApi.artifact(target.id, "cmd_0.out").bodyAsText().contains("got: ping"),
                "the operator answer must arrive as the target's input",
            )
        }

    @Test
    fun `ask-and-dispatch to the asking agent inherits the origin run's inputs`() =
        runBlocking {
            // The dispatched run gets the asker's subject (fromInputs tag, lock key) and keeps its
            // secret input masked, though the dispatch record carries neither (ADR-0101).
            val ticket = "e2e-dispatch-${System.nanoTime()}"
            val secret = "dispatch-secret-${System.nanoTime()}"
            val askerId =
                HomerApi.startRun(
                    "continuation-inherit",
                    query =
                        mapOf(
                            "ticket" to ticket,
                            "token" to secret,
                            "askDispatch" to "true",
                            "dispatchSub" to "false",
                        ),
                )
            assertEquals("FINISHED", Awaits.awaitTerminal(askerId).status)

            val dispatch =
                Awaits.awaitNotNull("PENDING dispatch registered by process $askerId") {
                    HomerApi.dispatches(status = "PENDING").dispatches.firstOrNull { it.originProcessId == askerId }
                }
            assertEquals("continuation-inherit", dispatch.agentName)
            assertEquals("note", dispatch.answerParam)

            // The asking run's secret input is not part of the dispatch record at all.
            val rawDispatch = E2e.client.get("/api/v1/dispatches/${dispatch.id}").bodyAsText()
            assertFalse(rawDispatch.contains(secret), "the dispatch record must not carry the origin run's secret: $rawDispatch")

            val question =
                Awaits.awaitNotNull("dispatch-bound question ${dispatch.questionId}") {
                    HomerApi
                        .questions(processId = askerId)
                        .questions
                        .firstOrNull { it.id == dispatch.questionId }
                }
            assertEquals(HttpStatusCode.OK, HomerApi.answer(question.id, "beta").status)

            val fired =
                Awaits.awaitNotNull("dispatch ${dispatch.id} to fire") {
                    HomerApi
                        .dispatches()
                        .dispatches
                        .firstOrNull { it.id == dispatch.id && it.status == "DISPATCHED" && it.dispatchedProcessId != null }
                }
            val target = Awaits.awaitTerminal(fired.dispatchedProcessId!!)
            assertEquals("FINISHED", target.status, "the dispatched run must run: ${target.failureReason}")

            // The subject arrives by inheritance alone: the dispatch's own params carry
            // only the answer param and the fixture's command arguments.
            assertEquals(ticket, target.inputParams["TICKET_ID"], "the dispatched run must inherit the subject input")
            assertTrue(
                target.tags.contains("ticket:$ticket"),
                "the fromInputs tag must be derived from the inherited input: ${target.tags}",
            )
            assertTrue(
                target.tags.none { it.contains(secret) },
                "no tag may embed the inherited secret input: ${target.tags}",
            )

            // The inherited secret input is masked, and the raw value is nowhere in the response.
            assertEquals("***", target.inputParams["SECRET_TOKEN"], "the inherited secret input must be masked")
            val rawStatus = HomerApi.statusResponse(target.id).bodyAsText()
            assertFalse(rawStatus.contains(secret), "the run's status must not carry the inherited secret: $rawStatus")

            // The operator's answer and the inherited subject both reached the command env.
            val hold = target.executions[1]
            assertFalse(hold.skipped, "the hold command must run in the dispatched run: ${target.executions}")
            val stdout = HomerApi.artifactText(target.id, hold.stdOut, "cmd_1.out")
            assertTrue(stdout.contains("ticket=$ticket"), "the inherited input must reach the command env: $stdout")
            assertTrue(stdout.contains("note=beta"), "the operator answer must reach the command env: $stdout")
        }

    @Test
    fun `a dispatch-bound answer that fills a secret target input is masked on every read outlet`() =
        runBlocking {
            val askerId = HomerApi.startRun("secret-dispatcher")

            val group =
                Awaits.awaitNotNull("PENDING group registered by process $askerId") {
                    HomerApi.dispatches(status = "PENDING").dispatches.firstOrNull { it.originProcessId == askerId }
                }
            assertEquals("GROUP", group.kind)
            assertEquals("secret-echo", group.agentName)
            assertEquals("message", group.answerParam)

            val members =
                Awaits.awaitNotNull("the two OPEN members of group ${group.id}") {
                    val byId = HomerApi.questions(processId = askerId).questions.associateBy { it.id }
                    group.questionIds
                        .map { byId[it] }
                        .takeIf { found -> found.all { it != null && it.status == "OPEN" } }
                        ?.map { it!! }
                }

            // The asker's script is still polling its first question, so the answer lands while it
            // runs; the group stays short of its gate, so the answered member's row stays readable.
            val answer = "whisper-${System.nanoTime()}"
            assertEquals(HttpStatusCode.OK, HomerApi.answer(members[0].id, answer).status)

            // Read outlet: the questions list.
            val listed =
                Awaits.awaitNotNull("ANSWERED question ${members[0].id}") {
                    HomerApi
                        .questions(processId = askerId)
                        .questions
                        .firstOrNull { it.id == members[0].id && it.status == "ANSWERED" }
                }
            assertEquals("***", listed.answer, "the questions list must mask the answer: $listed")

            // Read outlets: the asking run's callback poll and its question MCP tool — the fixture
            // script drives both with the run's own callback token and prints them to its stdout.
            Awaits.awaitTerminal(askerId)
            val askerOut = HomerApi.artifact(askerId, "cmd_0.out").bodyAsText()
            assertTrue(askerOut.contains("poll: ***"), "the callback poll must mask the answer: $askerOut")
            assertTrue(
                askerOut.contains("The operator answered question ${members[0].id}: ***"),
                "the question tool must mask the answer: $askerOut",
            )
            assertFalse(askerOut.contains(answer), "no asking-run outlet may serve the plaintext answer: $askerOut")

            // The group's last answer fires the target once, with both answers in ask order.
            assertEquals(HttpStatusCode.OK, HomerApi.answer(members[1].id, "second").status)
            val fired =
                Awaits.awaitNotNull("group ${group.id} to fire") {
                    HomerApi.dispatch(group.id).takeIf { it.status == "DISPATCHED" && it.dispatchedProcessId != null }
                }
            val target = Awaits.awaitTerminal(fired.dispatchedProcessId!!)
            assertEquals("FINISHED", target.status, "the secret-input target must run: ${target.failureReason}")
            assertEquals("***", target.inputParams["MESSAGE"], "the target run's status must mask the secret input")
            assertTrue(
                HomerApi.artifact(target.id, "cmd_0.out").bodyAsText().contains("""got: ["$answer","second"]"""),
                "the target run itself must still receive the real value",
            )
        }

    @Test
    fun `a non-secret dispatch answer reads back as plaintext on every read outlet`() =
        runBlocking {
            val askerId = HomerApi.startRun("plain-dispatcher")

            val group =
                Awaits.awaitNotNull("PENDING group registered by process $askerId") {
                    HomerApi.dispatches(status = "PENDING").dispatches.firstOrNull { it.originProcessId == askerId }
                }
            assertEquals("GROUP", group.kind)
            assertEquals("echo", group.agentName)
            assertEquals("message", group.answerParam)

            val members =
                Awaits.awaitNotNull("the two OPEN members of group ${group.id}") {
                    val byId = HomerApi.questions(processId = askerId).questions.associateBy { it.id }
                    group.questionIds
                        .map { byId[it] }
                        .takeIf { found -> found.all { it != null && it.status == "OPEN" } }
                        ?.map { it!! }
                }

            // The group still waits on its second answer, so the answered member's row stays on the
            // list; the asker's script reads the same answer through its own callback outlets.
            val answer = "plain-${System.nanoTime()}"
            assertEquals(HttpStatusCode.OK, HomerApi.answer(members[0].id, answer).status)

            // Read outlet: the questions list.
            val listed =
                Awaits.awaitNotNull("ANSWERED question ${members[0].id}") {
                    HomerApi
                        .questions(processId = askerId)
                        .questions
                        .firstOrNull { it.id == members[0].id && it.status == "ANSWERED" }
                }
            assertEquals(answer, listed.answer, "a non-secret dispatch answer must not be masked: $listed")
            val byText = HomerApi.questions(processId = askerId).questions.associateBy { it.text }
            assertEquals(
                mapOf("Which message should echo print?" to answer, "And which second message?" to null),
                byText.mapValues { it.value.answer },
                "only the answered member carries an answer",
            )

            // Read outlets: the asking run's callback poll and its question MCP tool — the fixture
            // script drives both with the run's own callback token and prints them to its stdout.
            Awaits.awaitTerminal(askerId)
            val askerOut = HomerApi.artifact(askerId, "cmd_0.out").bodyAsText()
            assertTrue(askerOut.contains("poll: $answer"), "the callback poll must serve the plaintext answer: $askerOut")
            assertTrue(
                askerOut.contains("The operator answered question ${members[0].id}: $answer"),
                "the question tool must serve the plaintext answer: $askerOut",
            )
            assertFalse(askerOut.contains("poll: ***"), "a non-secret answer must not be masked: $askerOut")
        }

    @Test
    fun `a dispatch whose target agent is gone masks the answer (fail closed)`() =
        runBlocking {
            // A dispatchable target the suite creates itself, so its definition can be rewritten
            // mid-test without touching a shared fixture.
            val target = uniqueAgentName("gone-echo")
            assertEquals(HttpStatusCode.Created, createAgent(target).status)
            assertEquals(
                HttpStatusCode.OK,
                putFile(
                    target,
                    "agent.yaml",
                    """
                    name: $target
                    description: Created by the E2E suite as a dispatch target
                    dispatch:
                      enabled: true
                    commands:
                      - !<cmd>
                        cmd: [echo, never-runs]
                    inputs:
                      - paramName: message
                        envName: MESSAGE
                        src: query
                        type: ANY
                        required: true
                    """.trimIndent() + "\n",
                ).status,
            )

            val askerId = HomerApi.startRun("dispatch-to-input", query = mapOf("target" to target))
            val dispatch =
                Awaits.awaitNotNull("PENDING dispatch registered by process $askerId") {
                    HomerApi.dispatches(status = "PENDING").dispatches.firstOrNull { it.originProcessId == askerId }
                }
            assertEquals(target, dispatch.agentName)
            assertEquals("message", dispatch.answerParam)

            // The target leaves the catalog before the answer: the refused definition never
            // loads, so the stored answer must mask on read, not fall back (ADR-0047).
            assertEquals(
                HttpStatusCode.OK,
                putFile(
                    target,
                    "agent.yaml",
                    """
                    name: $target
                    description: Never loads — a captured result chooses the LLM executable, which the load-time checks refuse
                    commands:
                      - !<cmd>
                        label: fetch
                        cmd: [echo, never-runs]
                        resultEnvParam:
                          - src: STD_OUT
                            envName: TOOL
                      - !<claude>
                        label: run
                        cmd: "{{TOOL}}"
                        prompt: !<prompt>
                          prompt: never runs
                        options: {}
                    """.trimIndent() + "\n",
                ).status,
            )
            assertFalse(
                HomerApi.agents().agents.any { it.name == target },
                "the refused definition must leave the catalog",
            )

            val answer = "gone-${System.nanoTime()}"
            assertEquals(HttpStatusCode.OK, HomerApi.answer(dispatch.questionId, answer).status)

            val listed =
                Awaits.awaitNotNull("ANSWERED question ${dispatch.questionId}") {
                    HomerApi
                        .questions(processId = askerId)
                        .questions
                        .firstOrNull { it.id == dispatch.questionId && it.status == "ANSWERED" }
                }
            assertEquals("***", listed.answer, "an unknown target agent must mask the answer: $listed")
        }

    private var counter = 0

    /** Unique per run: agent dirs persist in the volume between suite runs without `down -v`. */
    private fun uniqueAgentName(prefix: String): String {
        counter += 1
        return "e2e-$prefix-${System.currentTimeMillis()}-$counter"
    }

    private suspend fun createAgent(name: String): HttpResponse =
        E2e.client.post("/api/v1/agents") {
            setBody(TextContent("""{"name":${E2e.json.encodeToString(name)}}""", ContentType.Application.Json))
        }

    private suspend fun putFile(
        agent: String,
        path: String,
        content: String,
    ): HttpResponse =
        E2e.client.put("/api/v1/agents/$agent/files/$path") {
            setBody(TextContent("""{"content":${E2e.json.encodeToString(content)}}""", ContentType.Application.Json))
        }

    @Test
    fun `grouped ask-and-dispatch starts its target once, after the last of its answers`() =
        runBlocking {
            val askerId = HomerApi.startRun("group-dispatcher")
            // The asker registers the group and returns — it outlives the run.
            assertEquals("FINISHED", Awaits.awaitTerminal(askerId).status)

            val group =
                Awaits.awaitNotNull("PENDING group registered by process $askerId") {
                    HomerApi.dispatches(status = "PENDING").dispatches.firstOrNull { it.originProcessId == askerId }
                }
            assertEquals("GROUP", group.kind)
            assertEquals("echo", group.agentName)
            assertEquals("message", group.answerParam)
            assertEquals(3, group.questionIds.size, "the fixture registers three questions")

            // Every member is OPEN, in ask order, and carries the group's own dispatch.
            val members =
                Awaits.awaitNotNull("the three OPEN members of group ${group.id}") {
                    val byId = HomerApi.questions(processId = askerId).questions.associateBy { it.id }
                    group.questionIds
                        .map { byId[it] }
                        .takeIf { found -> found.all { it != null && it.status == "OPEN" } }
                        ?.map { it!! }
                }
            assertEquals(listOf("First message?", "Second message?", "Third message?"), members.map { it.text })
            assertEquals(listOf("one", "two"), members.first().options)
            assertTrue(members.all { it.dispatch?.id == group.id }, "every member must carry the group: $members")

            // Two of three answers leave the group short of its gate: nothing starts.
            assertEquals(HttpStatusCode.OK, HomerApi.answer(members[0].id, "one").status)
            assertEquals(HttpStatusCode.OK, HomerApi.answer(members[1].id, "two").status)
            assertEquals("PENDING", HomerApi.dispatch(group.id).status, "a partly answered group must not fire")

            // The last answer fires the target once, with all three answers in ask order.
            assertEquals(HttpStatusCode.OK, HomerApi.answer(members[2].id, "three").status)
            val fired =
                Awaits.awaitNotNull("group ${group.id} to fire") {
                    HomerApi.dispatch(group.id).takeIf { it.status == "DISPATCHED" && it.dispatchedProcessId != null }
                }
            val target = Awaits.awaitTerminal(fired.dispatchedProcessId!!)
            assertEquals("FINISHED", target.status, "the group's target must run: ${target.failureReason}")
            val started: ProcessList = HomerApi.decode(HomerApi.statusAll(mapOf("parentProcessId" to "$askerId")))
            val startedIds = started.processes.map { it.id }
            assertTrue(
                startedIds == listOf(target.id),
                "the group must start exactly one target run, and this one: $startedIds",
            )
            val printed = HomerApi.artifact(target.id, "cmd_0.out").bodyAsText()
            assertTrue(
                printed.contains("""got: ["one","two","three"]"""),
                "all three answers, in ask order, must arrive as the target's input: $printed",
            )
        }

    @Test
    fun `question, dispatch and continuation listings respond with their documented paginated shapes`() =
        runBlocking {
            val listings =
                listOf("/api/v1/questions" to "questions", "/api/v1/dispatches" to "dispatches", "/api/v1/continuations" to "continuations")
            for ((path, key) in listings) {
                val response = E2e.client.get("$path?limit=1")
                assertEquals(HttpStatusCode.OK, response.status, path)
                val body = E2e.json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertTrue(body.containsKey(key), "$path: $body")
                assertTrue(body.getValue(key).jsonArray.size <= 1, "$path must honour limit=1: $body")
                assertEquals(1, body.getValue("limit").jsonPrimitive.int, path)
                assertEquals(0, body.getValue("offset").jsonPrimitive.int, path)
                assertTrue(body.getValue("total").jsonPrimitive.int >= body.getValue(key).jsonArray.size, "$path: $body")

                assertEquals(HttpStatusCode.BadRequest, E2e.client.get("$path?limit=1001").status, "$path caps limit at 1000")
                assertEquals(HttpStatusCode.BadRequest, E2e.client.get("$path?offset=-1").status, "$path rejects a negative offset")
            }
        }
}
