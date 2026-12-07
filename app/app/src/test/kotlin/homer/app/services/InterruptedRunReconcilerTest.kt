package homer.app.services

import homer.app.executors.RunMessageExpiry
import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.PersistenceTestSupport
import homer.app.fixtures.TestFixtures
import homer.app.infra.ProcessJobRegistry
import homer.app.models.Agent
import homer.app.models.NewRunRecord
import homer.app.models.ProcessStatus
import homer.app.models.Retain
import homer.app.models.RunMessagesConfig
import homer.app.services.QuestionsService.QuestionStatus
import homer.app.services.persistence.DatabaseService
import homer.app.services.persistence.ProcessRepository
import homer.app.services.persistence.Processes
import homer.app.services.persistence.QuestionsRepository
import homer.app.services.persistence.RunMessagesRepository
import homer.app.services.persistence.claimWorkspaceDelete
import homer.app.services.persistence.heldWorkspaceDeletes
import homer.app.services.persistence.pendingWorkspaceDeleteCount
import homer.app.services.persistence.setPurgeAt
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The epoch second every case pins the sweep's clock to. */
private const val NOW_SEC = 999L

/** The restart-interrupted sweep on its own; the boot order around it is StartupReconciliationTest's. */
class InterruptedRunReconcilerTest {
    private class Harness(
        val db: DatabaseService = PersistenceTestSupport.tempDatabase(),
        agents: Map<String, Agent> = emptyMap(),
        val runMessagesService: RunMessageExpiry = mockk(relaxed = true),
    ) {
        val processRepository = ProcessRepository(db, ProcessJobRegistry())
        val agentsService = mockk<AgentsService> { every { this@mockk.agents } returns agents }
        val questionsService =
            QuestionsService(QuestionsRepository(db), TestFixtures.mockLogger(), ProcessEventBroadcaster())
        private val reconciler =
            InterruptedRunReconciler(
                processRepository = processRepository,
                questionsService = questionsService,
                runMessagesService = runMessagesService,
                hookService = TestFixtures.mockHookService(),
                agentsService = agentsService,
                logger = TestFixtures.mockLogger(),
            )

        suspend fun reconcile() = reconciler.reconcile(NOW_SEC)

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

            h.reconcile()

            assertEquals(ProcessStatus.UNKNOWN, h.processRepository.getProcessStatus(interrupted))
            assertEquals(Triple(NOW_SEC + day, NOW_SEC + 7 * day, "[\"decision.json\"]"), h.purgeColumns(interrupted))
        }

    @Test
    fun `reconcile releases a workspace delete claim the crash left in flight`() =
        runTest {
            val h = Harness()
            val dir = "/srv/runs/evicted/artifacts"
            h.processRepository.claimWorkspaceDelete(dir, evictedProcessId = 7, maxPending = 256, attemptToken = "a")

            h.reconcile()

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

            h.reconcile()

            // Workspace() defaults: purgeAfter 5d, no retain block, so the record dies with the directory.
            assertEquals(Triple(NOW_SEC + 5 * day, NOW_SEC + 5 * day, null), h.purgeColumns(orphan))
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

            h.reconcile()

            assertEquals(Triple(NOW_SEC + 5 * day, NOW_SEC + 5 * day, null), h.purgeColumns(unstamped))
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

            h.reconcile()

            assertEquals(ProcessStatus.UNKNOWN, h.processRepository.getProcessStatus(working))
            assertEquals(ProcessStatus.FINISHED, h.processRepository.getProcessStatus(finished))
            assertEquals(QuestionStatus.EXPIRED, h.questionsService.get(question.id)?.status)
            assertEquals(NOW_SEC to ProcessStatus.UNKNOWN, h.processRepository.getProcessHistory(working).last())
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

            h.reconcile()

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

            h.reconcile()

            assertEquals(listOf(RunMessageStatus.UNDELIVERED), messages.list(ended).map { it.status })
            assertEquals(listOf(RunMessageStatus.UNDELIVERED), messages.list(interrupted).map { it.status })
        }

    @Test
    fun `reconcile runs the ended-runs inbox sweep once`() =
        runTest {
            val h = Harness()

            h.reconcile()

            coVerify(exactly = 1) { h.runMessagesService.closeForEndedRuns() }
        }

    @Test
    fun `reconcile is a no-op when there are no interrupted runs`() =
        runTest {
            val h = Harness()
            val finished = h.processRepository.obtainProcessId(NewRunRecord("a"), 100).processId
            h.processRepository.transitionStatus(finished, ProcessStatus.FINISHED, 1, null)

            h.reconcile()

            assertEquals(ProcessStatus.FINISHED, h.processRepository.getProcessStatus(finished))
        }
}
