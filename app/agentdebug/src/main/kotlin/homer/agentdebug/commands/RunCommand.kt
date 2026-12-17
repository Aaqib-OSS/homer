package homer.agentdebug.commands

import com.github.ajalt.clikt.core.ProgramResult
import homer.agentdebug.ConfigLoader
import homer.agentdebug.execution.DebugAgentRunner
import homer.agentdebug.execution.DebugRunOptions
import homer.app.models.AppConfig
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory

/** What a debug run was asked to do: its env/input files, its flags, and the command index to run. */
data class RunOptions(
    val envFile: String? = null,
    val inputFile: String? = null,
    val dryRun: Boolean = false,
    val keepWorkspace: Boolean = false,
    val cmdIndex: Int? = null,
)

class RunCommand(
    private val appConfig: AppConfig,
    private val agentName: String,
    private val options: RunOptions,
) {
    private val logger = LoggerFactory.getLogger("agentdebug")

    fun run() {
        val agentsService = appConfig.loadAgents(logger)
        val agent =
            agentsService.agents[agentName]
                ?: error("Agent '$agentName' not found. Available: ${agentsService.agents.keys.sorted().joinToString(", ")}")

        val envOverrides = options.envFile?.let { ConfigLoader.loadEnvFile(it) } ?: emptyMap()
        val inputMap = options.inputFile?.let { ConfigLoader.loadEnvFile(it) } ?: emptyMap()

        val failed =
            runBlocking {
                DebugAgentRunner(
                    appConfig = appConfig,
                    agent = agent,
                    options =
                        DebugRunOptions(
                            envOverrides = envOverrides,
                            inputMap = inputMap,
                            dryRun = options.dryRun,
                            keepWorkspace = options.keepWorkspace,
                            cmdIndex = options.cmdIndex,
                        ),
                    logger = logger,
                ).run()
            }
        if (failed) throw ProgramResult(1)
    }
}
