package homer.agentdebug.commands

import homer.app.models.AppConfig
import homer.app.services.AgentLoadConfig
import homer.app.services.AgentsService
import org.slf4j.Logger

/** The agents under [AppConfig.agentsSearchPath], loaded with every runner alias and [AppConfig.agentSysEnvNames]. */
internal fun AppConfig.loadAgents(logger: Logger): AgentsService =
    AgentsService(
        agentsSearchPath,
        logger,
        config = AgentLoadConfig(runnerAliases = setOf("local") + runners.keys, agentSysEnvNames = agentSysEnvNames),
    )
