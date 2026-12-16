package homer.app.services

import homer.app.executors.RunMessageExpiry
import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.PersistenceTestSupport
import homer.app.fixtures.TestFixtures
import homer.app.infra.PathSafety
import homer.app.infra.ProcessJobRegistry
import homer.app.models.NewRunRecord
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.Retain
import homer.app.services.persistence.ProcessRepository
import homer.app.services.persistence.QuestionsRepository
import homer.app.services.persistence.setPurgeAt
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspacePurgeServiceTest {
    private lateinit var processManager: ProcessManager
    private lateinit var questionsService: QuestionsService
    private lateinit var logger: Logger
    private lateinit var service: WorkspacePurgeService
    private val now = System.currentTimeMillis() / 1000

    @BeforeEach
    fun setup() {
        processManager = mockk(relaxed = true)
        questionsService = mockk(relaxed = true)
        logger = TestFixtures.mockLogger()
        service =
            WorkspacePurgeService(
                processManager = processManager,
                questionsService = questionsService,
                // The existing tests create their temp workspaces under the JVM temp dir,
                // so root the purge there; the containment test uses its own narrow root.
                workspaceRoot = Path.of(System.getProperty("java.io.tmpdir")),
                maxRetainedArtifactBytes = 16L * 1024 * 1024,
                logger = logger,
            )
        // Two sweeps now: one for the directory, one for the row. Default both to
        // empty so each test states exactly which phase it is exercising.
        coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns emptyList()
        coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns emptyList()
    }

    @Test
    fun `purgeExpired retries the held eviction deletes before both sweeps`() =
        runTest {
            service.purgeExpired()

            coVerify(exactly = 1) { processManager.retryEvictedWorkspaceDeletes() }
        }

    @Test
    fun `a failing eviction retry does not stop the sweeps`() =
        runTest {
            coEvery { processManager.retryEvictedWorkspaceDeletes() } throws IllegalStateException("db down")

            service.purgeExpired()

            coVerify(exactly = 1) { processManager.getWorkspacePurgeableProcesses(any(), any()) }
            coVerify(exactly = 1) { processManager.getRecordPurgeableProcesses(any(), any()) }
        }

    @Test
    fun `purgeExpired removes process and workspace when purgeAt has passed`() =
        runTest {
            val tmpDir = Files.createTempDirectory("homer-test")
            val artifactsDir = tmpDir.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("cmd_0.out").toFile().createNewFile()

            val process =
                ProcessInfo(
                    id = 1,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )

            // The status/purgeAt filter lives in the SQL queries (see ProcessRepositoryTest).
            // Default retention: both windows fall due together.
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            coVerify { processManager.removeProcess(1) }
            coVerify { questionsService.removeForProcess(1) }
            assertFalse(tmpDir.toFile().exists(), "projectRoot should be deleted")
        }

    @Test
    fun `purgeExpired deletes a projectRoot whose workdir the bounded cleanup left behind`() =
        runTest {
            // The end-of-run cleanup stops at its budget and leaves a partial workdir;
            // the purgeAfter sweep removes the whole projectRoot.
            val tmpDir = Files.createTempDirectory("homer-test")
            val artifactsDir = tmpDir.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            tmpDir.resolve("workdir").resolve("leftover.txt").toFile().apply {
                parentFile.mkdirs()
                createNewFile()
            }

            val process =
                ProcessInfo(
                    id = 1,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            assertFalse(tmpDir.toFile().exists(), "projectRoot with a leftover workdir should be deleted")
        }

    @Test
    fun `purgeExpired does nothing when no processes are due`() =
        runTest {
            service.purgeExpired()

            coVerify(exactly = 0) { processManager.removeProcess(any()) }
            coVerify(exactly = 0) { questionsService.removeForProcess(any()) }
        }

    @Test
    fun `a workspace sweep cancelled mid-row stops instead of moving to the next row`() =
        runTest {
            val first =
                ProcessInfo(id = 1, status = ProcessStatus.FINISHED, agentName = "a", artifactsDir = Path.of("/nowhere/1/artifacts"))
            val second = first.copy(id = 2, artifactsDir = Path.of("/nowhere/2/artifacts"))
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(first, second)
            coEvery { processManager.isArtifactsDirShared(any(), 1) } throws CancellationException("stopped")

            assertFailsWith<CancellationException> { service.purgeExpired() }

            coVerify(exactly = 0) { processManager.isArtifactsDirShared(any(), 2) }
            coVerify(exactly = 0) { processManager.getRecordPurgeableProcesses(any(), any()) }
        }

    @Test
    fun `a record sweep cancelled mid-row stops instead of moving to the next row`() =
        runTest {
            val first = ProcessInfo(id = 1, status = ProcessStatus.FINISHED, agentName = "a")
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(first, first.copy(id = 2))
            coEvery { processManager.removeProcess(1) } throws CancellationException("stopped")

            assertFailsWith<CancellationException> { service.purgeExpired() }

            coVerify(exactly = 0) { processManager.removeProcess(2) }
        }

    @Test
    fun `purgeExpired keeps the workspace dir when another record references it`() =
        runTest {
            val tmpDir = Files.createTempDirectory("homer-test")
            val artifactsDir = tmpDir.resolve("artifacts")
            artifactsDir.toFile().mkdirs()

            val process =
                ProcessInfo(
                    id = 1,
                    status = ProcessStatus.FINISHED,
                    agentName = "improver",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)
            coEvery { processManager.isArtifactsDirShared(artifactsDir, 1) } returns true

            service.purgeExpired()

            coVerify { processManager.removeProcess(1) }
            coVerify { questionsService.removeForProcess(1) }
            assertTrue(tmpDir.toFile().exists(), "shared workspace dir must NOT be deleted")
            tmpDir.toFile().deleteRecursively()
        }

    @Test
    fun `purgeExpired keeps the workspace dir when an active process references it`() =
        runTest {
            // Same mechanism as above — an active (CREATED/WORKING) run is just another
            // row referencing the dir; this documents the running-process case (42260).
            val tmpDir = Files.createTempDirectory("homer-test")
            val artifactsDir = tmpDir.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("state.json").toFile().createNewFile()

            val expired =
                ProcessInfo(
                    id = 33502,
                    status = ProcessStatus.FINISHED,
                    agentName = "mobile-improver",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(expired)
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(expired)
            coEvery { processManager.isArtifactsDirShared(artifactsDir, 33502) } returns true

            service.purgeExpired()

            coVerify { processManager.removeProcess(33502) }
            assertTrue(artifactsDir.resolve("state.json").toFile().exists(), "live run state must survive purge")
            tmpDir.toFile().deleteRecursively()
        }

    @Test
    fun `purgeExpired deletes a dir shared by two expired records exactly when the last one is purged`() =
        runTest {
            // Order matters: clearing each row before the next shared-dir check; batching the clears
            // after all checks would see both ids still referencing the dir and never delete it.
            val tmpDir = Files.createTempDirectory("homer-test")
            val artifactsDir = tmpDir.resolve("artifacts")
            artifactsDir.toFile().mkdirs()

            val liveIds = mutableSetOf(1, 2)
            val processA =
                ProcessInfo(
                    id = 1,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            val processB =
                ProcessInfo(
                    id = 2,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(processA, processB)
            coEvery { processManager.isArtifactsDirShared(artifactsDir, any()) } answers {
                val excludeId = secondArg<Int>()
                liveIds.any { it != excludeId }
            }
            coEvery { processManager.clearArtifactsDir(any()) } answers {
                liveIds.remove(firstArg<Int>())
            }

            service.purgeExpired()

            coVerify { processManager.clearArtifactsDir(1) }
            coVerify { processManager.clearArtifactsDir(2) }
            assertFalse(tmpDir.toFile().exists(), "shared dir must be deleted once the last referencing record is purged")
        }

    @Test
    fun `purgeExpired refuses to delete a workspace resolving outside the workspace root`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val outside = Files.createTempDirectory("homer-outside")
            val artifactsDir = outside.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("keep.txt").toFile().createNewFile()

            // A purge service whose configured root does NOT contain the (poisoned) dir.
            val narrowService =
                WorkspacePurgeService(processManager, questionsService, root, 16L * 1024 * 1024, TestFixtures.mockLogger())
            val process =
                ProcessInfo(
                    id = 7,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
            coEvery { processManager.isArtifactsDirShared(artifactsDir, 7) } returns false

            narrowService.purgeExpired()

            // artifacts_dir stays set so the next sweep retries, and the record purge, which requires
            // it NULL, never returns the row.
            assertTrue(outside.toFile().exists(), "an out-of-root workspace must not be deleted")
            coVerify(exactly = 0) { processManager.clearArtifactsDir(7) }
            coVerify(exactly = 0) { processManager.removeProcess(7) }
            outside.toFile().deleteRecursively()
            root.toFile().deleteRecursively()
        }

    @Test
    fun `purgeExpired handles null artifactsDir without throwing`() =
        runTest {
            val process =
                ProcessInfo(
                    id = 5,
                    status = ProcessStatus.KILLED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = null,
                )

            // A row with no directory is invisible to the workspace query (artifacts_dir
            // IS NOT NULL) and is picked up by the record query alone.
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            coVerify { processManager.removeProcess(5) }
        }

    @Test
    fun `purgeExpired deletes the workspace but keeps the record when its window is longer`() =
        runTest {
            // The reason the split exists: /processes/{id} is pasted into tickets and merge
            // requests, and those comments outlive any sensible artifact retention.
            val tmpDir = Files.createTempDirectory("homer-test")
            val artifactsDir = tmpDir.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("cmd_0.out").toFile().createNewFile()

            val process =
                ProcessInfo(
                    id = 9,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            // Directory due, record not: only the workspace query returns it.
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            assertFalse(tmpDir.toFile().exists(), "the workspace should be gone")
            coVerify { processManager.clearArtifactsDir(9) }
            coVerify(exactly = 0) { processManager.removeProcess(9) }
            coVerify(exactly = 0) { questionsService.removeForProcess(9) }
        }

    @Test
    fun `workspace sweep prunes to retained globs and marks the row instead of clearing artifactsDir`() =
        runTest {
            val projectRoot = Files.createTempDirectory("homer-test")
            val workDir = projectRoot.resolve("workdir")
            workDir.toFile().mkdirs()
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("decision.json").toFile().createNewFile()
            artifactsDir.resolve("cmd_0.out").toFile().createNewFile()

            val process =
                ProcessInfo(
                    id = 21,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("decision.json"),
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            assertTrue(artifactsDir.resolve("decision.json").toFile().exists(), "retained artifact should survive")
            assertFalse(artifactsDir.resolve("cmd_0.out").toFile().exists(), "non-retained file should be gone")
            assertFalse(workDir.toFile().exists(), "workdir should be gone")
            coVerify { processManager.markWorkspacePurged(21, false) }
            coVerify(exactly = 0) { processManager.clearArtifactsDir(21) }
        }

    @Test
    fun `workspace sweep falls back to full delete when no retained file matches`() =
        runTest {
            val projectRoot = Files.createTempDirectory("homer-test")
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("cmd_0.out").toFile().createNewFile()

            val process =
                ProcessInfo(
                    id = 22,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("absent.json"),
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            assertFalse(projectRoot.toFile().exists(), "projectRoot should be deleted when nothing matched")
            coVerify { processManager.clearArtifactsDir(22) }
            coVerify(exactly = 0) { processManager.markWorkspacePurged(any(), any()) }
        }

    @Test
    fun `retention is skipped with a warning for a shared workspace`() =
        runTest {
            val projectRoot = Files.createTempDirectory("homer-test")
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("decision.json").toFile().createNewFile()

            val process =
                ProcessInfo(
                    id = 23,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("decision.json"),
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
            coEvery { processManager.isArtifactsDirShared(artifactsDir, 23) } returns true

            service.purgeExpired()

            assertTrue(artifactsDir.resolve("decision.json").toFile().exists(), "shared workspace dir must NOT be touched")
            coVerify { processManager.clearArtifactsDir(23) }
            coVerify(exactly = 0) { processManager.markWorkspacePurged(any(), any()) }
            projectRoot.toFile().deleteRecursively()
        }

    @Test
    fun `cap overflow marks the row truncated`() =
        runTest {
            val projectRoot = Files.createTempDirectory("homer-test")
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            Files.write(artifactsDir.resolve("a.json"), ByteArray(10))
            Files.write(artifactsDir.resolve("b.json"), ByteArray(10))

            val tinyService =
                WorkspacePurgeService(
                    processManager = processManager,
                    questionsService = questionsService,
                    workspaceRoot = Path.of(System.getProperty("java.io.tmpdir")),
                    maxRetainedArtifactBytes = 10L,
                    logger = TestFixtures.mockLogger(),
                )
            val process =
                ProcessInfo(
                    id = 24,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("a.json", "b.json"),
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            tinyService.purgeExpired()

            coVerify { processManager.markWorkspacePurged(24, true) }
        }

    @Test
    fun `everything-truncated prune still records retainedTruncated`() =
        runTest {
            // keptFiles == 0 yet the prune was truncated: the flag must be set, not left NULL as on the
            // "nothing matched" path.
            val projectRoot = Files.createTempDirectory("homer-test")
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            Files.write(artifactsDir.resolve("a.json"), ByteArray(10))

            val tinyService =
                WorkspacePurgeService(
                    processManager = processManager,
                    questionsService = questionsService,
                    workspaceRoot = Path.of(System.getProperty("java.io.tmpdir")),
                    maxRetainedArtifactBytes = 1L,
                    logger = TestFixtures.mockLogger(),
                )
            val process =
                ProcessInfo(
                    id = 26,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("a.json"),
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            tinyService.purgeExpired()

            assertFalse(projectRoot.toFile().exists(), "projectRoot should be deleted when nothing fit under the cap")
            coVerify { processManager.clearArtifactsDir(26, retainedTruncated = true) }
            coVerify(exactly = 0) { processManager.markWorkspacePurged(any(), any()) }
        }

    @Test
    fun `record sweep deletes retained leftovers before removing the row`() =
        runTest {
            val projectRoot = Files.createTempDirectory("homer-test")
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("decision.json").toFile().createNewFile()

            val process =
                ProcessInfo(
                    id = 25,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("decision.json"),
                )
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            assertFalse(projectRoot.toFile().exists(), "leftover retained dir should be gone")
            coVerify { processManager.removeProcess(25) }
            coVerify { questionsService.removeForProcess(25) }
        }

    @Test
    fun `record sweep keeps the row when the leftover delete fails`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val outside = Files.createTempDirectory("homer-outside")
            val artifactsDir = outside.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("decision.json").toFile().createNewFile()

            val narrowService =
                WorkspacePurgeService(
                    processManager,
                    questionsService,
                    root,
                    16L * 1024 * 1024,
                    TestFixtures.mockLogger(),
                )
            val process =
                ProcessInfo(
                    id = 26,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("decision.json"),
                )
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)

            narrowService.purgeExpired()

            coVerify(exactly = 0) { processManager.removeProcess(26) }
            outside.toFile().deleteRecursively()
            root.toFile().deleteRecursively()
        }

    @Test
    fun `a run left UNKNOWN by a restart is swept on its agent's schedule, counted from the restart`() =
        runTest {
            // Real SQLite end to end: the status and purge_at filters live in the repository
            // queries, so a mocked ProcessManager could not show an UNKNOWN row being picked up.
            val root = Files.createTempDirectory("homer-root")
            val db = PersistenceTestSupport.tempDatabase()
            val repository = ProcessRepository(db, ProcessJobRegistry())
            val realQuestions = QuestionsService(QuestionsRepository(db), TestFixtures.mockLogger(), ProcessEventBroadcaster())
            val realManager =
                ProcessManager(
                    repository,
                    ProcessJobRegistry(),
                    TestFixtures.mockLogger(),
                    config = ProcessManagerConfig(workspaceRoot = root),
                )
            val purge = WorkspacePurgeService(realManager, realQuestions, root, 16L * 1024 * 1024, TestFixtures.mockLogger())
            val base = AgentFixtures.simpleAgent(name = "keeper")
            val keeper =
                base.copy(
                    workspace =
                        base.workspace.copy(
                            purgeAfter = "1d",
                            retain = Retain(recordFor = "7d", artifacts = listOf("decision.json")),
                        ),
                )
            val agentsService = mockk<AgentsService> { every { agents } returns mapOf("keeper" to keeper) }
            val day = 86_400L

            fun interruptedRunDir(id: Int) =
                root.resolve("$id").resolve("artifacts").also {
                    it.toFile().mkdirs()
                    it.resolve("decision.json").toFile().createNewFile()
                    it.resolve("cmd_0.out").toFile().createNewFile()
                }

            // keeper: purgeAfter 1d; "default-agent" is not loaded, so Workspace() defaults (5d) apply.
            val due = repository.obtainProcessId(NewRunRecord("keeper"), 100).processId
            val dueDir = interruptedRunDir(due)
            realManager.setArtifactsDir(due, dueDir)
            repository.transitionStatus(due, ProcessStatus.WORKING, 1, null)
            val notDue = repository.obtainProcessId(NewRunRecord("default-agent"), 100).processId
            val notDueDir = interruptedRunDir(notDue)
            realManager.setArtifactsDir(notDue, notDueDir)
            repository.transitionStatus(notDue, ProcessStatus.WORKING, 1, null)

            // The restart happened two days ago: keeper's 1d workspace window has passed,
            // its 7d record window and the default 5d window have not.
            val hookService = TestFixtures.mockHookService()
            StartupReconciliation(
                InterruptedRunReconciler(
                    processRepository = repository,
                    questionsService = realQuestions,
                    runMessagesService = mockk<RunMessageExpiry>(relaxed = true),
                    hookService = hookService,
                    agentsService = agentsService,
                    logger = TestFixtures.mockLogger(),
                ),
                mockk(relaxed = true),
                mockk(relaxed = true),
                hookService,
                ReconciliationConfig { now - 2 * day },
            ).reconcile()

            purge.purgeExpired()

            assertTrue(dueDir.resolve("decision.json").toFile().exists(), "retained artifact must survive the workspace sweep")
            assertFalse(dueDir.resolve("cmd_0.out").toFile().exists(), "non-retained file must be swept")
            assertNotNull(realManager.getProcessInfo(due), "record window (7d) has not passed")
            assertTrue(notDueDir.resolve("cmd_0.out").toFile().exists(), "default 5d window has not passed")
            assertEquals(notDueDir, realManager.getProcessInfo(notDue)?.artifactsDir)

            // Time passes beyond keeper's record window.
            repository.setPurgeAt(due, purgeAt = now - day, recordPurgeAt = now - 1, retainArtifacts = listOf("decision.json"))
            purge.purgeExpired()

            assertNull(realManager.getProcessInfo(due), "record must be purged once its window passes")
            assertFalse(root.resolve("$due").toFile().exists(), "retained leftovers die with the record")
            assertNotNull(realManager.getProcessInfo(notDue))
            root.toFile().deleteRecursively()
        }

    @Test
    fun `purgeExpired deletes a workspace at its purge time and keeps one an hour short of it`() =
        runTest {
            // Real SQLite end to end: which side of `purge_at <= now` a row falls on is decided by
            // the repository's SQL, so a mocked ProcessManager could not show the boundary.
            val root = Files.createTempDirectory("homer-root")
            val db = PersistenceTestSupport.tempDatabase()
            val repository = ProcessRepository(db, ProcessJobRegistry())
            val realQuestions = QuestionsService(QuestionsRepository(db), TestFixtures.mockLogger(), ProcessEventBroadcaster())
            val realManager =
                ProcessManager(
                    repository,
                    ProcessJobRegistry(),
                    TestFixtures.mockLogger(),
                    config = ProcessManagerConfig(workspaceRoot = root),
                )
            val purge = WorkspacePurgeService(realManager, realQuestions, root, 16L * 1024 * 1024, logger)

            // purgeExpired reads the wall clock, so the stamps are relative to now, never absolute.
            suspend fun finishedRun(purgeAt: Long): Path {
                val id = repository.obtainProcessId(NewRunRecord("test"), 100).processId
                val dir = root.resolve("$id").resolve("artifacts")
                dir.toFile().mkdirs()
                realManager.setArtifactsDir(id, dir)
                repository.transitionStatus(id, ProcessStatus.FINISHED, 1, null)
                repository.setPurgeAt(id, purgeAt = purgeAt)
                return dir
            }

            val dueDir = finishedRun(now - 1)
            val notYetDueDir = finishedRun(now + 3600)

            purge.purgeExpired()

            assertFalse(dueDir.toFile().exists(), "a workspace past its purge time must be deleted")
            assertTrue(notYetDueDir.toFile().exists(), "a workspace short of its purge time must be kept")
            root.toFile().deleteRecursively()
        }

    @Test
    fun `purgeExpired leaves a live run's workspace in place and sweeps its terminal siblings`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val db = PersistenceTestSupport.tempDatabase()
            val repository = ProcessRepository(db, ProcessJobRegistry())
            val realQuestions = QuestionsService(QuestionsRepository(db), TestFixtures.mockLogger(), ProcessEventBroadcaster())
            val realManager =
                ProcessManager(
                    repository,
                    ProcessJobRegistry(),
                    TestFixtures.mockLogger(),
                    config = ProcessManagerConfig(workspaceRoot = root),
                )
            val purge = WorkspacePurgeService(realManager, realQuestions, root, 16L * 1024 * 1024, logger)

            suspend fun runOf(status: ProcessStatus): Pair<Int, Path> {
                val id = repository.obtainProcessId(NewRunRecord("test"), 100).processId
                val dir = root.resolve("$id").resolve("artifacts")
                dir.toFile().mkdirs()
                realManager.setArtifactsDir(id, dir)
                repository.transitionStatus(id, status, 1, null)
                repository.setPurgeAt(id, purgeAt = now - 1)
                return id to dir
            }

            // A run still in flight is never purged, however long past its purge time it is.
            val (created, createdDir) = runOf(ProcessStatus.CREATED)
            val (working, workingDir) = runOf(ProcessStatus.WORKING)
            // Every terminal status, so a status dropped from the swept set fails here.
            val (finished, finishedDir) = runOf(ProcessStatus.FINISHED)
            val (failed, failedDir) = runOf(ProcessStatus.FAILED)
            val (killed, killedDir) = runOf(ProcessStatus.KILLED)
            val (unknown, unknownDir) = runOf(ProcessStatus.UNKNOWN)

            purge.purgeExpired()

            assertTrue(createdDir.toFile().exists(), "a CREATED run's workspace must never be purged")
            assertTrue(workingDir.toFile().exists(), "a WORKING run's workspace must never be purged")
            assertNotNull(realManager.getProcessInfo(created)?.artifactsDir, "a live run keeps its artifacts_dir")
            assertNotNull(realManager.getProcessInfo(working)?.artifactsDir, "a live run keeps its artifacts_dir")
            assertFalse(finishedDir.toFile().exists(), "a FINISHED run's due workspace is swept")
            assertFalse(failedDir.toFile().exists(), "FAILED is a swept terminal status")
            assertFalse(killedDir.toFile().exists(), "KILLED is a swept terminal status")
            assertFalse(unknownDir.toFile().exists(), "UNKNOWN is a swept terminal status")
            assertNull(realManager.getProcessInfo(finished), "a FINISHED run's due record is swept")
            assertNull(realManager.getProcessInfo(failed), "a FAILED run's due record is swept")
            assertNull(realManager.getProcessInfo(killed), "a KILLED run's due record is swept")
            assertNull(realManager.getProcessInfo(unknown), "an UNKNOWN run's due record is swept")
            root.toFile().deleteRecursively()
        }

    @Test
    fun `start sweeps once per minute, not before and again on every later tick`() =
        runTest {
            service.start(backgroundScope)

            advanceTimeBy(59_999L)
            runCurrent()
            coVerify(exactly = 0) { processManager.getWorkspacePurgeableProcesses(any(), any()) }

            advanceTimeBy(1L)
            runCurrent()
            coVerify(exactly = 1) { processManager.getWorkspacePurgeableProcesses(any(), any()) }

            advanceTimeBy(60_000L)
            runCurrent()
            coVerify(exactly = 2) { processManager.getWorkspacePurgeableProcesses(any(), any()) }
        }

    @Test
    fun `start returns the launched job and stop cancels it`() =
        runTest {
            val job = service.start(backgroundScope)

            assertTrue(job.isActive)
            service.stop()
            assertTrue(job.isCancelled)
        }

    @Test
    fun `a sweep that retained files logs the retained count`() =
        runTest {
            val projectRoot = Files.createTempDirectory("homer-test")
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()
            artifactsDir.resolve("decision.json").toFile().createNewFile()

            val process =
                ProcessInfo(
                    id = 31,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                    retainArtifacts = listOf("decision.json"),
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            verify(exactly = 1) { logger.info(match<String> { it.contains("retained") }, any(), any(), any()) }
            projectRoot.toFile().deleteRecursively()
        }

    @Test
    fun `a sweep that retained nothing logs the plain line`() =
        runTest {
            val projectRoot = Files.createTempDirectory("homer-test")
            val artifactsDir = projectRoot.resolve("artifacts")
            artifactsDir.toFile().mkdirs()

            val process =
                ProcessInfo(
                    id = 32,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            service.purgeExpired()

            // Zero retained files is not a retained count: the branch must not be taken for it.
            verify(exactly = 0) { logger.info(match<String> { it.contains("retained") }, any(), any(), any()) }
            verify(exactly = 1) { logger.info(match<String> { it.contains("Purged workspace") }, any(), any()) }
            projectRoot.toFile().deleteRecursively()
        }

    private fun serviceWithRoot(root: Path): WorkspacePurgeService =
        WorkspacePurgeService(processManager, questionsService, root, 16L * 1024 * 1024, logger)

    private fun nestedRun(
        root: Path,
        id: Int,
        parent: String = "TICKET-1",
    ): Pair<Path, ProcessInfo> {
        val artifactsDir = root.resolve("$parent/$id/artifacts")
        Files.createDirectories(artifactsDir)
        val process =
            ProcessInfo(
                id = id,
                status = ProcessStatus.FINISHED,
                agentName = "test",
                purgeAt = now - 1,
                artifactsDir = artifactsDir,
            )
        return artifactsDir to process
    }

    @Test
    fun `workspace sweep removes an empty parent folder of a nested workspace`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val (_, process) = nestedRun(root, 40)
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            serviceWithRoot(root).purgeExpired()

            assertFalse(Files.exists(root.resolve("TICKET-1")), "empty parent folder should be removed")
            assertTrue(Files.exists(root), "workspace root survives")
            root.toFile().deleteRecursively()
        }

    @Test
    fun `record sweep removes an empty parent folder of a nested workspace`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val (_, process) = nestedRun(root, 41)
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)

            serviceWithRoot(root).purgeExpired()

            assertFalse(Files.exists(root.resolve("TICKET-1")), "empty parent folder should be removed")
            assertTrue(Files.exists(root), "workspace root survives")
            root.toFile().deleteRecursively()
        }

    @Test
    fun `a parent holding a sibling run folder is kept`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val (_, process) = nestedRun(root, 42)
            val sibling = Files.createDirectories(root.resolve("TICKET-1/43/artifacts"))
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            serviceWithRoot(root).purgeExpired()

            assertFalse(Files.exists(root.resolve("TICKET-1/42")), "purged run is removed")
            assertTrue(Files.exists(sibling), "sibling run folder is untouched")
            root.toFile().deleteRecursively()
        }

    @Test
    fun `a parent re-populated during cleanup survives and the purge still succeeds`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val (_, process) = nestedRun(root, 44)
            val parent = root.resolve("TICKET-1")
            mockkObject(PathSafety)
            try {
                every { PathSafety.deleteEmptyAncestorsContained(any(), any(), any()) } answers {
                    Files.createDirectories(parent.resolve("new-run"))
                    callOriginal()
                }
                coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

                serviceWithRoot(root).purgeExpired()
            } finally {
                unmockkObject(PathSafety)
            }

            assertFalse(Files.exists(parent.resolve("44")), "old run is removed")
            assertTrue(Files.exists(parent.resolve("new-run")), "new run's folder survives")
            coVerify { processManager.clearArtifactsDir(44) }
            root.toFile().deleteRecursively()
        }

    @Test
    fun `a failing parent removal is logged and the purge still succeeds`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val (_, process) = nestedRun(root, 43)
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-x------"))
            try {
                serviceWithRoot(root).purgeExpired()
            } finally {
                Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
            }

            assertFalse(Files.exists(root.resolve("TICKET-1/43")), "purged run is removed")
            assertTrue(Files.exists(root.resolve("TICKET-1")), "the parent that could not be removed survives")
            coVerify { processManager.clearArtifactsDir(43) }
            verify(exactly = 1) {
                logger.warn(match<String> { "empty parent" in it }, "TICKET-1", "AccessDeniedException")
            }
            root.toFile().deleteRecursively()
        }

    @Test
    fun `a flat workspace path removes nothing above the run directory`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val artifactsDir = root.resolve("45/artifacts")
            Files.createDirectories(artifactsDir)
            val process =
                ProcessInfo(
                    id = 45,
                    status = ProcessStatus.FINISHED,
                    agentName = "test",
                    purgeAt = now - 1,
                    artifactsDir = artifactsDir,
                )
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)

            serviceWithRoot(root).purgeExpired()

            assertFalse(Files.exists(root.resolve("45")), "projectRoot is removed")
            assertTrue(Files.exists(root), "workspace root is untouched")
            root.toFile().deleteRecursively()
        }

    @Test
    fun `a shared fixed workspace gets no ancestor cleanup`() =
        runTest {
            val root = Files.createTempDirectory("homer-root")
            val (artifactsDir, process) = nestedRun(root, 46, parent = "TICKET-1/shared")
            coEvery { processManager.isArtifactsDirShared(artifactsDir, 46) } returns true
            coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
            coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns listOf(process)

            serviceWithRoot(root).purgeExpired()

            assertTrue(Files.exists(artifactsDir), "shared workspace is kept")
            assertTrue(Files.exists(root.resolve("TICKET-1/shared")), "no ancestor cleanup on a shared workspace")
            root.toFile().deleteRecursively()
        }
}
