package homer.app.services

import homer.app.executors.RunMessageExpiry
import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.HookChainFixture
import homer.app.fixtures.PersistenceTestSupport
import homer.app.fixtures.TestFixtures
import homer.app.infra.ProcessJobRegistry
import homer.app.models.Agent
import homer.app.models.AgentDispatchConfig
import homer.app.models.AgentHook
import homer.app.models.NewRunRecord
import homer.app.models.ProcessStatus
import homer.app.services.QuestionsService.QuestionStatus
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.DispatchRepository
import homer.app.services.persistence.NewPendingHook
import homer.app.services.persistence.ProcessRepository
import homer.app.services.persistence.QuestionsRepository
import homer.app.services.persistence.RecordedHooks
import homer.app.services.persistence.insertPendingHooksTx
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class StartupReconciliationTest {
    private class Harness(
        val db: DatabaseService = PersistenceTestSupport.tempDatabase(),
        dispatchService: DispatchService = mockk(relaxed = true),
        continuationService: ContinuationService = mockk(relaxed = true),
        agents: Map<String, Agent> = emptyMap(),
        runMessagesService: RunMessageExpiry = mockk(relaxed = true),
    ) {
        val processRepository = ProcessRepository(db, ProcessJobRegistry())
        val agentsService = mockk<AgentsService> { every { this@mockk.agents } returns agents }
        val questionsService =
            QuestionsService(QuestionsRepository(db), TestFixtures.mockLogger(), ProcessEventBroadcaster())
        private val hookService = TestFixtures.mockHookService()
        val reconciliation =
            StartupReconciliation(
                interruptedRuns =
                    InterruptedRunReconciler(
                        processRepository = processRepository,
                        questionsService = questionsService,
                        runMessagesService = runMessagesService,
                        hookService = hookService,
                        agentsService = agentsService,
                        logger = TestFixtures.mockLogger(),
                    ),
                dispatchService = dispatchService,
                continuationService = continuationService,
                hookService = hookService,
                config = ReconciliationConfig { NOW_SEC },
            )
    }

    @Test
    fun `reconcile fails orphaned dispatching then re-fires pending-answered dispatches`() =
        runTest {
            val dispatchService = mockk<DispatchService>(relaxed = true)
            val continuationService = mockk<ContinuationService>(relaxed = true)
            val reconciler = mockk<InterruptedRunReconciler>()
            coEvery { reconciler.reconcile(any()) } returns RecordedHooks()
            StartupReconciliation(
                reconciler,
                dispatchService,
                continuationService,
                mockk(relaxed = true),
                ReconciliationConfig { 1L },
            ).reconcile()
            coVerifyOrder {
                dispatchService.failOrphanedDispatching()
                dispatchService.refirePendingAnswered()
            }
        }

    @Test
    fun `reconcile runs the interrupted sweep first, then dispatch, continuation and hook recovery`() =
        runTest {
            val reconciler = mockk<InterruptedRunReconciler>()
            val recorded = RecordedHooks(rows = listOf(hookRow(11)))
            coEvery { reconciler.reconcile(any()) } returns recorded
            val dispatchService = mockk<DispatchService>(relaxed = true)
            val continuationService = mockk<ContinuationService>(relaxed = true)
            val hookService = TestFixtures.mockHookService()

            StartupReconciliation(
                reconciler,
                dispatchService,
                continuationService,
                hookService,
                ReconciliationConfig { 7L },
            ).reconcile()

            coVerifyOrder {
                reconciler.reconcile(7L)
                dispatchService.failOrphanedDispatching()
                dispatchService.refirePendingAnswered()
                continuationService.failOrphanedDispatching()
                continuationService.refirePendingTerminal()
                hookService.failOrphanedDispatching()
                hookService.onRowsRecorded(recorded)
                hookService.refirePending()
            }
        }

    // --- Grouped ask-and-dispatch crash safety (ADR-0109) ---

    /** A real [DispatchService] over [db] whose target start is the only stubbed collaborator. */
    private fun groupHarness(db: DatabaseService): Triple<Harness, DispatchService, AgentRunStarter> {
        val agent = AgentFixtures.simpleAgent(name = "handler").copy(dispatch = AgentDispatchConfig(enabled = true))
        val agentsService = mockk<AgentsService> { every { agents } returns mapOf("handler" to agent) }
        val runStarter = mockk<AgentRunStarter>()
        coEvery { runStarter.start(any(), any(), any(), any()) } returns 99
        val questionsService = QuestionsService(QuestionsRepository(db), TestFixtures.mockLogger(), ProcessEventBroadcaster())
        val dispatchService =
            PersistenceTestSupport.dispatchService(
                db = db,
                questionsService = questionsService,
                agentsService = agentsService,
                runStarter = runStarter,
                inputResolver = mockk(relaxed = true),
                processManager = PersistenceTestSupport.processManager(db = db),
            )
        val harness = Harness(db = db, dispatchService = dispatchService, agents = mapOf("handler" to agent))
        return Triple(harness, dispatchService, runStarter)
    }

    /** A PENDING group of two questions on origin process 1, as the callback route registers one. */
    private suspend fun seedGroup(db: DatabaseService): Int {
        val repo = DispatchRepository(db)
        val members =
            listOf("m1", "m2").map {
                QuestionsService.Question(it, 1, "asker", "text", emptyList(), QuestionStatus.OPEN, createdAt = 1, dispatchBound = true)
            }
        val dispatch =
            Dispatch(
                0,
                DispatchGroupService.GROUP_QUESTION_ID_PREFIX + "sentinel",
                DispatchStatus.PENDING,
                "handler",
                "answer",
                emptyMap(),
                1,
                "asker",
                null,
                1,
                kind = DispatchKind.GROUP,
            )
        return (
            repo.createGroup(
                members,
                dispatch,
                maxPending = 10,
                maxOpenPerProcess = 10,
            ) as DispatchRepository.GroupCreateOutcome.Created
        ).dispatchId
    }

    @Test
    fun `reconcile re-fires a fully answered pending group exactly once`() =
        runTest {
            val db = PersistenceTestSupport.tempDatabase()
            val (h, _, runStarter) = groupHarness(db)
            val id = seedGroup(db)
            listOf("m1", "m2").forEach { QuestionsRepository(db).markAnswered(it, "a-$it", 9) }

            h.reconciliation.reconcile()
            // A second boot must not fire the same group again.
            h.reconciliation.reconcile()

            coVerify(exactly = 1) { runStarter.start(any(), any(), any(), any()) }
            assertEquals(DispatchStatus.DISPATCHED, DispatchRepository(db).get(id)!!.status)
        }

    @Test
    fun `reconcile never re-fires a partly answered group`() =
        runTest {
            val db = PersistenceTestSupport.tempDatabase()
            val (h, _, runStarter) = groupHarness(db)
            val id = seedGroup(db)
            QuestionsRepository(db).markAnswered("m1", "a-m1", 9)

            h.reconciliation.reconcile()

            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
            assertEquals(DispatchStatus.PENDING, DispatchRepository(db).get(id)!!.status)
        }

    @Test
    fun `reconcile settles a group interrupted mid-fire FAILED and never re-fires it`() =
        runTest {
            val db = PersistenceTestSupport.tempDatabase()
            val (h, _, runStarter) = groupHarness(db)
            val repo = DispatchRepository(db)
            val id = seedGroup(db)
            listOf("m1", "m2").forEach { QuestionsRepository(db).markAnswered(it, "a-$it", 9) }
            // The claim committed but the process died before the start: the answers are gone from
            // the fired run's point of view, so the group must settle FAILED, not fire twice.
            repo.claim(id)

            h.reconciliation.reconcile()

            assertEquals(DispatchStatus.FAILED, repo.get(id)!!.status)
            coVerify(exactly = 0) { runStarter.start(any(), any(), any(), any()) }
        }

    @Test
    fun `reconcile fails orphaned continuations then re-fires already-terminal watched`() =
        runTest {
            val continuationService = mockk<ContinuationService>(relaxed = true)
            val reconciler = mockk<InterruptedRunReconciler>()
            coEvery { reconciler.reconcile(any()) } returns RecordedHooks()
            StartupReconciliation(
                reconciler,
                mockk(relaxed = true),
                continuationService,
                mockk(relaxed = true),
                ReconciliationConfig { 1L },
            ).reconcile()
            coVerifyOrder {
                continuationService.failOrphanedDispatching()
                continuationService.refirePendingTerminal()
            }
        }

    @Test
    fun `reconcile fails orphaned hook fires, fires the rows UNKNOWN recorded, then replays the pending`() =
        runTest {
            val hookService = TestFixtures.mockHookService()
            val recorded = RecordedHooks(rows = listOf(hookRow(11), hookRow(12)))
            val reconciler = mockk<InterruptedRunReconciler>()
            coEvery { reconciler.reconcile(any()) } returns recorded
            StartupReconciliation(
                reconciler,
                mockk(relaxed = true),
                mockk(relaxed = true),
                hookService,
                ReconciliationConfig { 1L },
            ).reconcile()

            coVerifyOrder {
                hookService.failOrphanedDispatching()
                hookService.onRowsRecorded(recorded)
                hookService.refirePending()
            }
        }

    /** A PENDING row as the insert hands it back, at [id] — what `onRowsRecorded` fires. */
    private fun hookRow(id: Int) =
        PendingHook(
            id = id,
            processId = 7,
            declaringAgent = "declarer",
            triggeringStatus = ProcessStatus.FINISHED,
            targetAgentName = "notifier",
            owner = null,
            status = HookStatus.PENDING,
            fireAttempts = 0,
            nextAttemptAt = null,
            firedProcessId = null,
            firedAt = null,
            error = null,
            createdAt = 1,
        )

    @Test
    fun `a run interrupted by the restart fires its UNKNOWN hook once, and a second boot fires nothing`() =
        runTest {
            val f = chain(ProcessStatus.UNKNOWN to "notifier")
            val working = f.processManager.obtainProcessId(NewRunRecord("declarer", owner = "alice"))
            f.processManager.setProcessStatus(working, ProcessStatus.WORKING)
            assertEquals(emptyList(), f.started)

            reconciliationOver(f).reconcile()

            assertEquals(ProcessStatus.UNKNOWN, f.processManager.getProcessStatus(working))
            assertEquals(listOf("notifier"), f.started)

            // The row is settled DISPATCHED, so the next boot replays nothing.
            reconciliationOver(f).reconcile()

            assertEquals(listOf("notifier"), f.started)
        }

    @Test
    fun `a hook row left PENDING by the previous run fires once at boot, and a second boot fires nothing`() =
        runTest {
            // The server stopped between the status write's commit and its fire: the boot replay is
            // the only thing that can fire the durable PENDING row, so it is seeded as that write left it.
            val f = chain(ProcessStatus.FINISHED to "notifier")
            val run = f.processManager.obtainProcessId(NewRunRecord("declarer", owner = "alice"))
            f.db.query {
                insertPendingHooksTx(
                    listOf(
                        NewPendingHook(
                            processId = run,
                            declaringAgent = "declarer",
                            triggeringStatus = ProcessStatus.FINISHED,
                            targetAgentName = "notifier",
                            owner = "alice",
                            createdAt = HookChainFixture.NOW_SEC,
                        ),
                    ),
                    maxPending = 10,
                )
            }

            reconciliationOver(f).reconcile()
            assertEquals(listOf("notifier"), f.started)

            reconciliationOver(f).reconcile()
            assertEquals(listOf("notifier"), f.started)
        }

    /** A declaring agent with [hooks], plus every agent they name, all loaded. */
    private fun chain(vararg hooks: Pair<ProcessStatus, String>): HookChainFixture =
        HookChainFixture(
            agents =
                buildMap {
                    put(
                        "declarer",
                        AgentFixtures
                            .simpleAgent(name = "declarer")
                            .copy(hooks = hooks.map { AgentHook(it.first, it.second) }),
                    )
                    hooks.map { it.second }.distinct().forEach {
                        put(it, AgentFixtures.simpleAgent(name = it))
                    }
                },
        )

    /** A reconciliation over [f]'s own database and hook service, so the boot steps run the real chain. */
    private fun reconciliationOver(f: HookChainFixture) =
        StartupReconciliation(
            interruptedRuns =
                InterruptedRunReconciler(
                    processRepository = f.repository,
                    questionsService = mockk(relaxed = true),
                    runMessagesService = mockk<RunMessageExpiry>(relaxed = true),
                    hookService = f.hookService,
                    agentsService = f.agentsService,
                    logger = TestFixtures.mockLogger(),
                ),
            dispatchService = mockk(relaxed = true),
            continuationService = mockk(relaxed = true),
            hookService = f.hookService,
            config = ReconciliationConfig { HookChainFixture.NOW_SEC },
        )

    private companion object {
        const val NOW_SEC = 999L
    }
}
