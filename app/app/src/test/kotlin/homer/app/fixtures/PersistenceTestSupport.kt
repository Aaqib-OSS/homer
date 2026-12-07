package homer.app.fixtures

import homer.app.infra.AgentInputResolver
import homer.app.infra.ProcessJobRegistry
import homer.app.models.DispatchConfig
import homer.app.models.QuestionsConfig
import homer.app.models.RecordPageRequest
import homer.app.services.AgentRunStarter
import homer.app.services.AgentsService
import homer.app.services.Authorizer
import homer.app.services.ContinuationService
import homer.app.services.DispatchGroupService
import homer.app.services.DispatchService
import homer.app.services.ProcessEventBroadcaster
import homer.app.services.ProcessManager
import homer.app.services.ProcessManagerConfig
import homer.app.services.ProcessTransitionEffects
import homer.app.services.QuestionsService
import homer.app.services.ResultTokenService
import homer.app.services.persistence.ContinuationRepository
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.DispatchRepository
import homer.app.services.persistence.ProcessRepository
import homer.app.services.persistence.QuestionsRepository
import homer.app.services.persistence.ResultTokenRepository
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.slf4j.Logger
import java.nio.file.Files

/**
 * Helpers for tests that need a real SQLite-backed persistence layer: each [tempDatabase] is an isolated on-disk
 * database (a temp file, as `:memory:` gives each Exposed connection its own empty db). The default dispatcher is
 * [Dispatchers.Unconfined] so `runTest` stays deterministic; pass [Dispatchers.IO] for parallel writers.
 */
object PersistenceTestSupport {
    fun tempDatabasePath(): String =
        Files
            .createTempFile("homer-test-", ".db")
            .also { it.toFile().deleteOnExit() }
            .toString()

    fun tempDatabase(
        path: String = tempDatabasePath(),
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): DatabaseService = DatabaseService(path, TestFixtures.mockLogger(), dispatcher).also { it.migrate() }

    /** A [ProcessManager] backed by a fresh isolated SQLite database. */
    fun processManager(
        logger: Logger = TestFixtures.mockLogger(),
        broadcaster: ProcessEventBroadcaster = ProcessEventBroadcaster(),
        maxProcesses: Int = ProcessManager.DEFAULT_MAX_PROCESSES,
        onProcessEvicted: suspend (Int) -> Unit = {},
        db: DatabaseService = tempDatabase(),
    ): ProcessManager {
        val registry = ProcessJobRegistry()
        val evicted = onProcessEvicted
        return ProcessManager(
            ProcessRepository(db, registry),
            registry,
            logger,
            broadcaster,
            config = ProcessManagerConfig(maxProcesses = maxProcesses),
            effects =
                object : ProcessTransitionEffects {
                    override suspend fun onProcessEvicted(processId: Int) = evicted(processId)
                },
        )
    }

    /** A [QuestionsService] backed by a fresh isolated SQLite database. */
    fun questionsService(
        logger: Logger = TestFixtures.mockLogger(),
        broadcaster: ProcessEventBroadcaster = ProcessEventBroadcaster(),
        config: QuestionsConfig = QuestionsConfig(),
        db: DatabaseService = tempDatabase(),
    ): QuestionsService = QuestionsService(QuestionsRepository(db), logger, broadcaster, config)

    /**
     * A [DispatchService] sharing [db] with [questionsService]; [agentsService], [runStarter] and [inputResolver] are
     * caller-supplied mocks (the run start is the heavy dependency a route test stubs out).
     */
    internal fun dispatchService(
        db: DatabaseService,
        questionsService: QuestionsService,
        agentsService: AgentsService,
        runStarter: AgentRunStarter,
        inputResolver: AgentInputResolver,
        processManager: ProcessManager = processManager(db = db),
        broadcaster: ProcessEventBroadcaster = ProcessEventBroadcaster(),
        config: DispatchConfig = DispatchConfig(),
        logger: Logger = TestFixtures.mockLogger(),
        authorizer: Authorizer = Authorizer(emptyMap(), emptyMap(), enabled = false),
        groupService: DispatchGroupService =
            DispatchGroupService(
                DispatchRepository(db),
                questionsService,
                agentsService,
                authorizer,
                inputResolver,
                processManager,
                broadcaster,
                logger,
                config,
            ),
        nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    ): DispatchService =
        DispatchService(
            DispatchRepository(db),
            questionsService,
            agentsService,
            authorizer,
            runStarter,
            inputResolver,
            processManager,
            broadcaster,
            groupService,
            logger,
            config,
            nowSec,
        )

    /**
     * A [DispatchGroupService] sharing [db] with [questionsService] — the group create path and
     * the group's fire gate, with the same caller-supplied mocks [dispatchService] takes.
     */
    internal fun dispatchGroupService(
        db: DatabaseService,
        questionsService: QuestionsService,
        agentsService: AgentsService,
        inputResolver: AgentInputResolver,
        processManager: ProcessManager = processManager(db = db),
        broadcaster: ProcessEventBroadcaster = ProcessEventBroadcaster(),
        config: DispatchConfig = DispatchConfig(),
        questionsConfig: QuestionsConfig = QuestionsConfig(),
        logger: Logger = TestFixtures.mockLogger(),
        authorizer: Authorizer = Authorizer(emptyMap(), emptyMap(), enabled = false),
        nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    ): DispatchGroupService =
        DispatchGroupService(
            DispatchRepository(db),
            questionsService,
            agentsService,
            authorizer,
            inputResolver,
            processManager,
            broadcaster,
            logger,
            config,
            questionsConfig,
            nowSec,
        )

    /**
     * A [ContinuationService] sharing [db] with [questionsService]; run-start collaborators are caller-supplied mocks.
     * [processManager] backs the already-terminal race re-check, [dispatchService] the sub the start paths start.
     */
    internal fun continuationService(
        db: DatabaseService,
        questionsService: QuestionsService,
        agentsService: AgentsService,
        runStarter: AgentRunStarter,
        inputResolver: AgentInputResolver,
        processManager: ProcessManager,
        config: DispatchConfig = DispatchConfig(),
        logger: Logger = TestFixtures.mockLogger(),
        authorizer: Authorizer = Authorizer(emptyMap(), emptyMap(), enabled = false),
        dispatchService: DispatchService = mockk(relaxed = true),
    ): ContinuationService =
        ContinuationService(
            ContinuationRepository(db),
            questionsService,
            agentsService,
            authorizer,
            runStarter,
            inputResolver,
            processManager,
            dispatchService,
            ResultTokenService(ResultTokenRepository(db), logger, config),
            logger,
            config,
        )
}

/** Every question matching [status] and [processId], unpaged: a test helper over [QuestionsService.page]. */
suspend fun QuestionsService.all(
    status: QuestionsService.QuestionStatus? = null,
    processId: Int? = null,
): List<QuestionsService.Question> =
    page(status, processId, RecordPageRequest(visibleOwner = null, visibleAgents = null, offset = 0, limit = 1000)).items
