package homer.app.services

import homer.app.models.Action
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities

/**
 * Builds the `/mcp` endpoint's MCP [Server] afresh per POST, so the tool list follows agent reloads:
 * one tool per opted-in agent (`agent.mcp.enabled`) plus the four run tools. See ADR-0018.
 */
internal class McpToolFactory(
    private val authorizer: Authorizer,
    private val agentTools: McpAgentTools,
    /** The four run-management tools, each gating on the target run's visibility. */
    internal val runTools: McpRunTools,
) {
    /**
     * Builds the Server for one POST: agent tools only for agents [principal] holds a RUN grant on
     * (ADR-0037), and the run tools always, each gating on the target run itself.
     */
    fun buildServer(principal: String?): Server {
        val server =
            Server(
                serverInfo =
                    Implementation(
                        name = "homer",
                        version = System.getenv("HOMER_VERSION") ?: "dev",
                    ),
                options =
                    ServerOptions(
                        capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()),
                    ),
            )
        server.addTools(
            agentTools
                .mcpAgents()
                .filter { authorizer.hasAction(principal, Action.RUN, it.name) }
                .map { agentTools.agentTool(it, principal) },
        )
        server.addTools(runTools.tools(principal))
        return server
    }
}
