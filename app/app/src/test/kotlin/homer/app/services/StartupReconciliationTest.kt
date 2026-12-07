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
import homer.app.models.Retain
import homer.app.models.RunMessagesConfig
import homer.app.models.RunStartRequest
import homer.app.services.QuestionsService.QuestionStatus
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.DispatchRepository
import homer.app.services.persistence.InterruptedResult
import homer.app.services.persistence.NewPendingHook
import homer.app.services.persistence.ProcessRepository
import homer.app.services.persistence.Processes
import homer.app.services.persistence.QuestionsRepository
import homer.app.services.persistence.RecordedHooks
import homer.app.services.persistence.RunMessagesRepository
import homer.app.services.persistence.claimWorkspaceDelete
import homer.app.services.persistence.heldWorkspaceDeletes
import homer.app.services.persistence.insertPendingHooksTx
import homer.app.services.persistence.pendingWorkspaceDeleteCount
import homer.app.services.persistence.setPurgeAt
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StartupReconciliationTest {
    private class Harness(
        val db: DatabaseService = PersistenceTestSupport.tempDatabase(),
        dispatchService: DispatchService = mockk(relaxed = true),
        continuationService: ContinuationService = mockk(relaxed = true),
        agents: Map<String, Agent> = emptyMap(),
        val runMessagesService: RunMessageExpiry = mockk(relaxed = true),
    ) {
        val processRepository = ProcessRepository(db, ProcessJobRegistry())
        val agentsService = mockk<AgentsService> { every { this@mockk.agents } returns agents }
        val questionsService =
            QuestionsService(QuestionsRepository(db), TestFixtures.mockLogger(), ProcessEventBroadcaster())
        val reconciliation =
            StartupReconciliation(
                processRepository = processRepository,
                questionsService = questionsService,
                runMessagesService = runMessagesService,
                dispatchService = dispatchService,
                continuationService = continuationService,
                hookService = TestFixtures.mockHookService(),
                agentsService = agentsService,
                logger = TestFixtures.mockLogger(),
                nowSec = { 999L },
            )

        /** (purge_at, record_purge_at, retain_artifacts) exactly as stored. */
        suspend fun purgeColumns(processId: Int): Triple<Long?, Long?, String?> =
            db.read {
                Processes
                    .select(Processes.purgeAt, Processes.recordPurgeAt, Processes.retainArtifacts)
                    .where { Processes.id eq processId }
                    .single()
                    .let { Triple(it[Processes.purgeAt], it[Processes.recordPurgeAt], it[Processes.retainArtifacts]) }
            }
    }

    private val day = 86_400L

    @Test
    fun `reconcile stamps purge times on UNKNOWN rows from the agent's current workspace config`() =
        runTest {
            val keeper = AgentFixtures.simpleAgent(name = "keeper")
            val keeperAgent =
                keeper.copy(
                    workspace =
                        keeper.workspace.copy(
                            purgeAfter = "1d",
                            retain = Retain(recordFor = "7d", artifacts = listOf("decision.json")),
                        ),
                )
            val h = Harness(agents = mapOf("keeper" to keeperAgent))
            val interrupted = h.processRepository.obtainProcessId(NewRunRecord("keeper"), 100).processId
            h.processRepository.transitionStatus(interrupted, ProcessStatus.WORKING, 1, null)

            h.reconciliation.reconcile()

            assertEquals(ProcessStatus.UNKNOWN, h.processRepository.getProcessStatus(interrupted))
            assertEquals(Triple(999L + day, 999L + 7 * day, "[\"decision.json\"]"), h.purgeColumns(interrupted))
        }

    @Test
    fun `reconcile releases a workspace delete claim the crash left in flight`() =
        runTest {
            val h = Harness()
            val dir = "/srv/runs/evicted/artifacts"
            h.processRepository.claimWorkspaceDelete(dir, evictedProcessId = 7, maxPending = 256, attemptToken = "a")

            h.reconciliation.reconcile()

            // No delete is running in a process that just started, so the sweep must retry this one
            // instead of leaving the directory deleted by nobody.
            assertEquals(1, h.processRepository.pendingWorkspaceDeleteCount())
            assertEquals(listOf(7), h.processRepository.heldWorkspaceDeletes(limit = 8).map { it.evictedProcessId })
        }

    @Test
    fun `reconcile stamps the default purge times when the agent no longer exists`() =
        runTest {
            val h = Harness()
            val orphan = h.processRepository.obtainProcessId(NewRunRecord("removed-agent"), 100).processId
            h.processRepository.transitionStatus(orphan, ProcessStatus.WORKING, 1, null)

            h.reconciliation.reconcile()

            // Workspace() defaults: purgeAfter 5d, no retain block, so the record dies with the directory.
            assertEquals(Triple(999L + 5 * day, 999L + 5 * day, null), h.purgeColumns(orphan))
        }

    @Test
    fun `reconcile backfills UNKNOWN rows left unstamped by an earlier restart and leaves stamped rows alone`() =
        runTest {
            val h = Harness()
            val unstamped = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(unstamped, ProcessStatus.UNKNOWN, 1, null)

            val stamped = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(stamped, ProcessStatus.UNKNOWN, 1, null)
            h.processRepository.setPurgeAt(stamped, purgeAt = 123, recordPurgeAt = 456, retainArtifacts = listOf("x.json"))

            // Not UNKNOWN: its own coroutine stamps it, reconciliation must not.
            val finished = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(finished, ProcessStatus.FINISHED, 1, null)

            h.reconciliation.reconcile()

            assertEquals(Triple(999L + 5 * day, 999L + 5 * day, null), h.purgeColumns(unstamped))
            assertEquals(Triple(123L, 456L, "[\"x.json\"]"), h.purgeColumns(stamped))
            assertNull(h.purgeColumns(finished).first)
        }

    @Test
    fun `reconcile marks interrupted runs UNKNOWN and expires their open questions`() =
        runTest {
            val h = Harness()
            val working = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(working, ProcessStatus.WORKING, 1, null)
            h.questionsService.registerProcess(working, "a")
            val question = h.questionsService.ask(working, "Resume?")

            val finished = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(finished, ProcessStatus.FINISHED, 1, null)

            h.reconciliation.reconcile()

            assertEquals(ProcessStatus.UNKNOWN, h.processRepository.getProcessStatus(working))
            assertEquals(ProcessStatus.FINISHED, h.processRepository.getProcessStatus(finished))
            assertEquals(QuestionStatus.EXPIRED, h.questionsService.get(question.id)?.status)
            assertEquals(999L to ProcessStatus.UNKNOWN, h.processRepository.getProcessHistory(working).last())
        }

    @Test
    fun `reconcile closes the inbox of each interrupted run and only those`() =
        runTest {
            val h = Harness()
            val a = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(a, ProcessStatus.WORKING, 1, null)
            val b = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(b, ProcessStatus.WORKING, 1, null)
            val done = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(done, ProcessStatus.FINISHED, 1, null)

            h.reconciliation.reconcile()

            coVerify(exactly = 1) { h.runMessagesService.closeForProcess(a) }
            coVerify(exactly = 1) { h.runMessagesService.closeForProcess(b) }
            coVerify(exactly = 0) { h.runMessagesService.closeForProcess(done) }
        }

    @Test
    fun `reconcile marks QUEUED messages of runs that ended without closing their inbox UNDELIVERED`() =
        runTest {
            val db = PersistenceTestSupport.tempDatabase()
            val messages =
                RunMessagesService(RunMessagesRepository(db), ProcessEventBroadcaster(), RunMessagesConfig(), TestFixtures.mockLogger())
            val h = Harness(db = db, runMessagesService = messages)
            val ended = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(ended, ProcessStatus.WORKING, 1, null)
            val interrupted = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(interrupted, ProcessStatus.WORKING, 1, null)
            messages.send(ended, null, "lost")
            messages.send(interrupted, null, "cut off")
            // The terminal status committed, but the run-end close never ran (it failed, or the server stopped).
            h.processRepository.transitionStatus(ended, ProcessStatus.FINISHED, 2, null)

            h.reconciliation.reconcile()

            assertEquals(listOf(RunMessageStatus.UNDELIVERED), messages.list(ended).map { it.status })
            assertEquals(listOf(RunMessageStatus.UNDELIVERED), messages.list(interrupted).map { it.status })
        }

    @Test
    fun `reconcile runs the ended-runs inbox sweep once`() =
        runTest {
            val h = Harness()

            h.reconciliation.reconcile()

            coVerify(exactly = 1) { h.runMessagesService.closeForEndedRuns() }
        }

    @Test
    fun `reconcile is a no-op when there are no interrupted runs`() =
        runTest {
            val h = Harness()
            val finished = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(finished, ProcessStatus.FINISHED, 1, null)

            h.reconciliation.reconcile()

            assertEquals(ProcessStatus.FINISHED, h.processRepository.getProcessStatus(finished))
        }

    @Test
    fun `reconcile fails orphaned dispatching then re-fires pending-answered dispatches`() =
        runTest {
            val dispatchService = mockk<DispatchService>(relaxed = true)
            val continuationService = mockk<ContinuationService>(relaxed = true)
            val processRepository = mockk<ProcessRepository>(relaxed = true)
            val questionsService = mockk<QuestionsService>(relaxed = true)
            val logger = TestFixtures.mockLogger()
            coEvery { processRepository.markInterruptedAsUnknown(any(), any()) } returns
                InterruptedResult(emptyList())
            StartupReconciliation(
                processRepository,
                questionsService,
                mockk<RunMessageExpiry>(relaxed = true),
                dispatchService,
                continuationService,
                mockk(relaxed = true),
                mockk(relaxed = true),
                logger,
            ) { 1L }.reconcile()
            coVerifyOrder {
                dispatchService.failOrphanedDispatching()
                dispatchService.refirePendingAnswered()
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
            val dispatchService = mockk<DispatchService>(relaxed = true)
            val continuationService = mockk<ContinuationService>(relaxed = true)
            val processRepository = mockk<ProcessRepository>(relaxed = true)
            val questionsService = mockk<QuestionsService>(relaxed = true)
            val logger = TestFixtures.mockLogger()
            coEvery { processRepository.markInterruptedAsUnknown(any(), any()) } returns
                InterruptedResult(emptyList())
            StartupReconciliation(
                processRepository,
                questionsService,
                mockk<RunMessageExpiry>(relaxed = true),
                dispatchService,
                continuationService,
                mockk(relaxed = true),
                mockk(relaxed = true),
                logger,
            ) { 1L }.reconcile()
            coVerifyOrder {
                continuationService.failOrphanedDispatching()
                continuationService.refirePendingTerminal()
            }
        }

    @Test
    fun `reconcile fails orphaned hook fires, fires the rows UNKNOWN recorded, then replays the pending`() =
        runTest {
            val hookService = TestFixtures.mockHookService()
            val processRepository = mockk<ProcessRepository>(relaxed = true)
            coEvery { processRepository.markInterruptedAsUnknown(any(), any()) } returns
                InterruptedResult(listOf(7), RecordedHooks(rows = listOf(hookRow(11), hookRow(12))))
            StartupReconciliation(
                processRepository,
                mockk(relaxed = true),
                mockk<RunMessageExpiry>(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                hookService,
                mockk(relaxed = true),
                TestFixtures.mockLogger(),
            ) { 1L }.reconcile()

            coVerifyOrder {
                hookService.failOrphanedDispatching()
                hookService.onRowsRecorded(RecordedHooks(rows = listOf(hookRow(11), hookRow(12))))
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
            processRepository = f.repository,
            questionsService = mockk(relaxed = true),
            runMessagesService = mockk<RunMessageExpiry>(relaxed = true),
            dispatchService = mockk(relaxed = true),
            continuationService = mockk(relaxed = true),
            hookService = f.hookService,
            agentsService = f.agentsService,
            logger = TestFixtures.mockLogger(),
            nowSec = { HookChainFixture.NOW_SEC },
        )
}
