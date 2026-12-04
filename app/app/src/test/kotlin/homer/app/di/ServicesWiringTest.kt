package homer.app.di

import homer.app.fixtures.AgentFixtures
import homer.app.fixtures.TestFixtures
import homer.app.infra.FileOperations
import homer.app.models.AppConfig
import homer.app.services.AgentFilesService
import homer.app.services.AgentsService
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.Koin
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertIs

/**
 * `ServicesWiring` is built only by the real boot. This resolves `AgentFilesService` from its module and
 * proves the read goes through the graph's `FileOperations` port, not a private instance (ADR-0083).
 */
class ServicesWiringTest {
    /** The module under test over the definitions the boot's own graph supplies for this one binding. */
    private fun koin(
        agentsService: AgentsService,
        fileOperations: FileOperations,
    ): Koin =
        koinApplication {
            allowOverride(true)
            modules(
                servicesModule,
                // Last, so this stub of the loaded agents wins over the module's own definition.
                module {
                    factory { (_: String) -> TestFixtures.mockLogger() }
                    single {
                        AppConfig(
                            agentsSearchPath = "unused-in-this-test",
                            workspaceRootPath = "unused-in-this-test",
                            databasePath = "unused-in-this-test",
                        )
                    }
                    single<FileOperations> { fileOperations }
                    single { agentsService }
                },
            )
        }.koin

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
}
