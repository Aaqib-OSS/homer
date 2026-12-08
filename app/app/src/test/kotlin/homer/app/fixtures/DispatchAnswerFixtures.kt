package homer.app.fixtures

import homer.app.models.Agent
import homer.app.models.AgentDispatchConfig
import homer.app.models.DispatchRegistration
import homer.app.models.Param
import homer.app.models.ParamSource
import homer.app.services.AgentsService
import homer.app.services.DispatchGroupService
import homer.app.services.DispatchRecordService
import homer.app.services.DispatchService
import homer.app.services.QuestionsService
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking

/** The value a secret-`answerParam` dispatch is answered with, and the one no read outlet may serve. */
internal const val SECRET_ANSWER = "s3cret-answer"

/** The `handler` dispatch target whose `answer` input is declared `secret` exactly when [secret]. */
internal fun answerTarget(secret: Boolean): Agent =
    AgentFixtures.simpleAgent(name = "handler").copy(
        dispatch = AgentDispatchConfig(enabled = true),
        inputs = listOf(Param(paramName = "answer", envName = "ANSWER", src = ParamSource.BODY, secret = secret)),
    )

/**
 * An answered dispatch from origin process 7 (`asker`) to `handler`, whose `answer` input is secret at
 * registration ([secretAtRegistration]) and now ([secretNow]) — either flag alone masks the answer under
 * the ADR-0052 union rule. [group] registers a one-question group, whose question is a member of its row.
 */
internal class DispatchAnswerFixture(
    secretAtRegistration: Boolean = true,
    secretNow: Boolean = true,
    answered: Boolean = true,
    answer: String = SECRET_ANSWER,
    group: Boolean = false,
) {
    private val db = PersistenceTestSupport.tempDatabase()
    val questions: QuestionsService = PersistenceTestSupport.questionsService(db = db)
    val agentsByName: MutableMap<String, Agent> =
        mutableMapOf(
            "asker" to AgentFixtures.simpleAgent(name = "asker"),
            "handler" to answerTarget(secretAtRegistration),
        )
    val agents: AgentsService = mockk<AgentsService> { every { this@mockk.agents } returns agentsByName }
    val dispatches: DispatchService =
        PersistenceTestSupport.dispatchService(
            db = db,
            questionsService = questions,
            agentsService = agents,
            runStarter = mockk(relaxed = true),
            inputResolver = mockk(relaxed = true),
        )

    /** The registration and row outlets over the same database, as the operator routes wire them. */
    val dispatchRecords: DispatchRecordService =
        PersistenceTestSupport.dispatchRecordService(
            db = db,
            questionsService = questions,
            agentsService = agents,
            inputResolver = mockk(relaxed = true),
        )

    /** The origin run's callback token, for the outlets a running command polls. */
    val callbackToken: String
    val questionId: String
    val dispatchId: Int

    init {
        // Registered before the dispatch: create gates on a live origin registration.
        callbackToken = runBlocking { questions.registerProcess(7, "asker") }
        val registered =
            runBlocking {
                if (group) {
                    val created =
                        PersistenceTestSupport
                            .dispatchGroupService(
                                db = db,
                                questionsService = questions,
                                agentsService = agents,
                                inputResolver = mockk(relaxed = true),
                            ).create(
                                DispatchRegistration(7, "handler", "answer", emptyMap(), null),
                                listOf(DispatchGroupService.QuestionSpec("Proceed?")),
                            )
                    created.dispatchId to created.questionIds.single()
                } else {
                    val created =
                        dispatchRecords.create(
                            DispatchRegistration(7, "handler", "answer", emptyMap(), null),
                            "Proceed?",
                            emptyList(),
                        )
                    created.dispatchId to created.questionId
                }
            }
        dispatchId = registered.first
        questionId = registered.second
        if (answered) runBlocking { questions.answer(questionId, answer) }
        // After registration, so the row keeps [secretAtRegistration] while the live flags take [secretNow].
        agentsByName["handler"] = answerTarget(secretNow)
    }
}
