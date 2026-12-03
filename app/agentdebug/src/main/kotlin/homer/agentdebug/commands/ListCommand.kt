package homer.agentdebug.commands

import homer.app.models.Agent
import homer.app.models.AppConfig
import org.slf4j.LoggerFactory

class ListCommand(
    private val appConfig: AppConfig,
) {
    private val logger = LoggerFactory.getLogger("agentdebug")

    fun run() {
        val agentsService = appConfig.loadAgents(logger)
        val agents = agentsService.agents
        println("Available agents (${agents.size}):")
        agents.values.sortedBy { it.name }.forEach { agent ->
            val cmdCount = agent.commands.size
            val cronPart = cronPart(agent)
            val namePart = agent.name.padEnd(20)
            val descPart = agent.description?.let { "- $it " } ?: ""
            println("  $namePart $descPart($cmdCount command${if (cmdCount != 1) "s" else ""}$cronPart)")
        }
    }

    /** [agent]'s cron summary, marking a schedule that is off, so `list` matches the server's state. */
    private fun cronPart(agent: Agent): String {
        val cron = agent.cron ?: return ""
        val off = if (cron.scheduled) "" else ", schedule off"
        return ", cron: ${cron.expression}$off"
    }
}
