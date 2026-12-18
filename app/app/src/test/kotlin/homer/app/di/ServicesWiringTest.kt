package homer.app.di

import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.infra.DefaultTextCompiler
import homer.app.infra.FileOperations
import homer.app.models.AppConfig
import homer.app.models.ProcessInfo
import homer.app.models.ProcessStatus
import homer.app.models.QuestionsConfig
import homer.app.models.Server
import homer.app.services.AgentFilesService
import homer.app.services.AgentsService
import homer.app.services.DispatchGroupService
import homer.app.services.DispatchRecordService
import homer.app.services.DispatchService
import homer.app.services.MaintenanceModeService
import homer.app.services.ProcessManager
import homer.app.services.QuestionsMcpToolFactory
import homer.app.services.QuestionsService
import homer.app.services.RunMessagesService
import homer.app.services.WorkspacePurgeService
import homer.app.services.persistence.ServerMetaRepository
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `ServicesWiring` is built only by the real boot. This resolves its bindings from the module: `AgentFilesService`
 * reads through the graph's `FileOperations` port, and `WorkspacePurgeService` takes its containment root from the
 * graph's `DefaultTextCompiler` and `AppConfig` (ADR-0083).
 */
class ServicesWiringTest {
    private val applications = mutableListOf<KoinApplication>()

    @AfterEach
    fun closeApplications() {
        // `servicesModule` is the boot's own module object: an open application keeps its singletons for the next boot.
        applications.forEach { it.close() }
    }

    /** The module under test over the definitions the boot's own graph supplies for these bindings. */
    private fun koin(
        agentsService: AgentsService = mockk(),
        fileOperations: FileOperations = TestFixtures.mockFileOperations(),
        processManager: ProcessManager = mockk(relaxed = true),
        config: AppConfig =
            AppConfig(
                agentsSearchPath = "unused-in-this-test",
                workspaceRootPath = "unused-in-this-test",
                databasePath = "unused-in-this-test",
            ),
    ): Koin =
        koinApplication {
            allowOverride(true)
            modules(
                servicesModule,
                // Last, so these stubs of the boot's own definitions win over the module's.
                module {
                    factory { (_: String) -> TestFixtures.mockLogger() }
                    single { config }
                    single<FileOperations> { fileOperations }
                    single { agentsService }
                    single { processManager }
                    single { mockk<QuestionsService>(relaxed = true) }
                    single { mockk<DispatchService>(relaxed = true) }
                    single { mockk<DispatchRecordService>(relaxed = true) }
                    single { mockk<DispatchGroupService>(relaxed = true) }
                    single { mockk<RunMessagesService>(relaxed = true) }
                    single { mockk<ServerMetaRepository>(relaxed = true) }
                    single { DefaultTextCompiler() }
                },
            )
        }.also { applications += it }.koin

    @Test
    fun `AgentFilesService reads through the graph's file operations`(
        @TempDir root: Path,
    ) {
        Files.createDirectories(root.resolve("my_agent"))
        Files.write(root.resolve("my_agent/agent.json"), AgentFixtures.validAgentJson().toByteArray())
        val agentsService = AgentsService(root.toString(), TestFixtures.mockLogger())
        val fileOperations = TestFixtures.mockFileOperations()

        val service = koin(agentsService, fileOperations).get<AgentFilesService>()

        val res = service.read(agentsService.agents.keys.first(), "agent.json")

        assertIs<AgentFilesService.FileOpResult.Ok<String>>(res)
        verify {
            fileOperations.readTextBounded(match { it.fileName.toString() == "agent.json" }, any())
        }
    }

    @Test
    fun `WorkspacePurgeService takes its containment root from the graph's compiler and config`(
        @TempDir root: Path,
    ) = runTest {
        val projectRoot = Files.createDirectories(root.resolve("ws/agent"))
        val process =
            ProcessInfo(
                id = 1,
                status = ProcessStatus.FINISHED,
                agentName = "agent",
                artifactsDir = Files.createDirectories(projectRoot.resolve("artifacts")),
            )
        val processManager = mockk<ProcessManager>(relaxed = true)
        coEvery { processManager.getWorkspacePurgeableProcesses(any(), any()) } returns listOf(process)
        coEvery { processManager.getRecordPurgeableProcesses(any(), any()) } returns emptyList()

        koin(
            processManager = processManager,
            config =
                AppConfig(
                    agentsSearchPath = "unused-in-this-test",
                    workspaceRootPath = "{{BASE}}/ws",
                    databasePath = "unused-in-this-test",
                    globalEnv = mapOf("BASE" to root.toString()),
                ),
        ).get<WorkspacePurgeService>()
            .purgeExpired()

        assertFalse(Files.exists(projectRoot), "the purge deletes under the root the wiring resolved")
    }

    @Test
    fun `MaintenanceModeService reads the drain flag from the app's shutdown state`() {
        val draining = homer.app.isDraining
        val previous = draining.get()
        draining.set(true)
        try {
            assertTrue(koin().get<MaintenanceModeService>().isDraining())
        } finally {
            draining.set(previous)
        }
    }

    @Test
    fun `QuestionsMcpToolFactory takes its wait cap from the config`() {
        val config =
            AppConfig(
                agentsSearchPath = "unused-in-this-test",
                workspaceRootPath = "unused-in-this-test",
                databasePath = "unused-in-this-test",
                server = Server(questions = QuestionsConfig(maxWaitSec = 42)),
            )

        val factory = koin(config = config).get<QuestionsMcpToolFactory>()
        val ask = factory.buildServer(processId = 1).tools.getValue("ask_user_and_wait")

        assertContains(ask.tool.description.orEmpty(), "cap: 42")
    }
}
