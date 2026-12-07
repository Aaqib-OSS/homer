package homer.app.fixtures

import homer.app.config.ContinuationTuning
import homer.app.config.DispatchTuning
import homer.app.infra.AgentInputResolver
import homer.app.infra.FileOperations
import homer.app.infra.LocalFileOperations
import homer.app.infra.ProcessJobRegistry
import homer.app.models.DispatchConfig
import homer.app.models.QuestionsConfig
import homer.app.models.RecordPageRequest
import homer.app.services.AgentRunStarter
import homer.app.services.AgentsService
import homer.app.services.Authorizer
import homer.app.services.ContinuationFireService
import homer.app.services.ContinuationRegistrationGate
import homer.app.services.ContinuationResultReader
import homer.app.services.ContinuationService
import homer.app.services.DerivedRunStarter
import homer.app.services.DispatchGroupService
import homer.app.services.DispatchRecordService
import homer.app.services.DispatchService
import homer.app.services.DispatchTargetGate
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

    /** The shared [DispatchTargetGate] the single and the grouped registration path build. */
    internal fun dispatchTargetGate(
        agentsService: AgentsService,
        inputResolver: AgentInputResolver,
        processManager: ProcessManager,
        authorizer: Authorizer = Authorizer(emptyMap(), emptyMap(), enabled = false),
        logger: Logger = TestFixtures.mockLogger(),
    ): DispatchTargetGate = DispatchTargetGate(authorizer, agentsService, inputResolver, processManager, logger)

    /** The [DerivedRunStarter] every fire path of these fixtures starts through. */
    internal fun derivedRunStarter(
        agentsService: AgentsService,
        runStarter: AgentRunStarter,
        inputResolver: AgentInputResolver,
        processManager: ProcessManager,
        authorizer: Authorizer = Authorizer(emptyMap(), emptyMap(), enabled = false),
        logger: Logger = TestFixtures.mockLogger(),
    ): DerivedRunStarter = DerivedRunStarter(agentsService, authorizer, runStarter, inputResolver, processManager, logger)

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
            dispatchGroupService(
                db = db,
                questionsService = questionsService,
                agentsService = agentsService,
                inputResolver = inputResolver,
                processManager = processManager,
                broadcaster = broadcaster,
                config = config,
                logger = logger,
                authorizer = authorizer,
            ),
        nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    ): DispatchService =
        DispatchService(
            repository = DispatchRepository(db),
            questionsService = questionsService,
            groupService = groupService,
            derivedRunStarter = derivedRunStarter(agentsService, runStarter, inputResolver, processManager, authorizer, logger),
            logger = logger,
            tuning = DispatchTuning(dispatch = config, nowSec = nowSec),
        )

    /**
     * A [DispatchRecordService] sharing [db] with [questionsService] — the registration gates, the row
     * outlets and the ADR-0052 answer masking, with the same caller-supplied mocks [dispatchService] takes.
     */
    internal fun dispatchRecordService(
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
    ): DispatchRecordService =
        DispatchRecordService(
            repository = DispatchRepository(db),
            questionsService = questionsService,
            targetGate = dispatchTargetGate(agentsService, inputResolver, processManager, authorizer, logger),
            broadcaster = broadcaster,
            logger = logger,
            tuning = DispatchTuning(dispatch = config, questions = questionsConfig, nowSec = nowSec),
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
            repository = DispatchRepository(db),
            questionsService = questionsService,
            targetGate = dispatchTargetGate(agentsService, inputResolver, processManager, authorizer, logger),
            broadcaster = broadcaster,
            logger = logger,
            tuning = DispatchTuning(dispatch = config, questions = questionsConfig, nowSec = nowSec),
        )

    /**
     * A [ContinuationService] sharing [db] with [questionsService]; run-start collaborators are caller-supplied mocks.
     * [processManager] backs the already-terminal race re-check, and the fire path starts through [runStarter].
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
        fileOperations: FileOperations = LocalFileOperations(),
        nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    ): ContinuationService {
        val repository = ContinuationRepository(db)
        val resultReader =
            ContinuationResultReader(
                processManager = processManager,
                resultTokenService = ResultTokenService(ResultTokenRepository(db), logger, config),
                logger = logger,
                fileOperations = fileOperations,
            )
        return ContinuationService(
            repository = repository,
            gate =
                ContinuationRegistrationGate(
                    DispatchTargetGate(authorizer, agentsService, inputResolver, processManager, logger),
                    questionsService,
                    agentsService,
                    authorizer,
                    ContinuationTuning(config, nowSec),
                ),
            fires =
                ContinuationFireService(
                    repository,
                    derivedRunStarter(agentsService, runStarter, inputResolver, processManager, authorizer, logger),
                    resultReader,
                    processManager,
                    logger,
                    nowSec,
                ),
            processManager = processManager,
            logger = logger,
            tuning = ContinuationTuning(config, nowSec),
        )
    }
}

/** Every question matching [status] and [processId], unpaged: a test helper over [QuestionsService.page]. */
suspend fun QuestionsService.all(
    status: QuestionsService.QuestionStatus? = null,
    processId: Int? = null,
): List<QuestionsService.Question> =
    page(status, processId, RecordPageRequest(visibleOwner = null, visibleAgents = null, offset = 0, limit = 1000)).items
