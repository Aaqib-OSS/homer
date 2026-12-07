package homer.app.services

import homer.app.infra.AgentInputResolver
import homer.app.infra.AgentInputResolver.InputResolutionRequest
import homer.app.infra.runTool
import homer.app.models.Agent
import homer.app.models.McpServerConfig
import homer.app.models.Param
import homer.app.models.ParamSource
import homer.app.models.ParamType
import homer.app.models.RunStartRequest
import io.ktor.http.Parameters
import io.ktor.http.ParametersBuilder
import io.modelcontextprotocol.kotlin.sdk.server.RegisteredTool
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.Logger

/**
 * The per-agent MCP tools: one tool per opted-in agent (`agent.mcp.enabled`), with the agent's input
 * schema and the handler that starts its run. The reserved `_wait` argument is injected here, never
 * taken from the agent's own params. See ADR-0018, ADR-0071.
 */
internal class McpAgentTools(
    private val agentsService: AgentsService,
    private val agentInputResolver: AgentInputResolver,
    private val agentRunStarter: AgentRunStarter,
    private val runOutcome: McpRunOutcome,
    private val mcpConfig: McpServerConfig,
    private val logger: Logger,
) {
    /**
     * Agents opted into MCP exposure. Agents whose name fails the MCP
     * tool-name charset or whose params collide with the reserved `_wait`
     * argument are skipped with a WARN.
     */
    internal fun mcpAgents(): List<Agent> =
        agentsService.agents.values
            .filter { it.mcp?.enabled == true }
            .filter { agent ->
                when {
                    !TOOL_NAME_REGEX.matches(agent.name) -> {
                        logger.warn(
                            "Agent '{}' is not exposed over MCP: name does not match {}",
                            agent.name,
                            TOOL_NAME_REGEX.pattern,
                        )
                        false
                    }

                    agent.effectiveInputs.orEmpty().any { it.paramName == WAIT_ARG } -> {
                        logger.warn(
                            "Agent '{}' is not exposed over MCP: param '{}' collides with the reserved MCP argument",
                            agent.name,
                            WAIT_ARG,
                        )
                        false
                    }

                    agent.effectiveInputs.orEmpty().any { it.src == ParamSource.HEADER && it.required } -> {
                        logger.warn(
                            "Agent '{}' is not exposed over MCP: it has a required header input, " +
                                "which an MCP client can never supply",
                            agent.name,
                        )
                        false
                    }

                    else -> {
                        true
                    }
                }
            }

    /**
     * Tool input schema for an agent: QUERY and BODY params plus the `inputSchema` properties, and the
     * reserved `_wait` argument. HEADER params are excluded: they carry auth material. See ADR-0018.
     */
    internal fun toolSchemaFor(agent: Agent): ToolSchema {
        val params = agent.effectiveInputs.orEmpty().filter { it.src != ParamSource.HEADER }
        val schemaProperties = agent.inputSchema?.get("properties") as? JsonObject
        val schemaRequired = agentInputResolver.schemaRequiredFields(agent)
        val properties =
            buildJsonObject {
                params.forEach { param -> put(param.paramName, paramSchema(param)) }
                schemaProperties?.forEach { (name, prop) -> put(name, prop) }
                put(
                    WAIT_ARG,
                    buildJsonObject {
                        put("type", "number")
                        put(
                            "description",
                            "Optional: seconds to wait for the run to finish (0..${mcpConfig.maxWaitSec}). " +
                                "Omit to return immediately with {runId, status}.",
                        )
                    },
                )
            }
        val required =
            (params.filter { it.required }.map { it.paramName } + schemaRequired).distinct()
        return ToolSchema(
            properties = properties,
            required = required.takeIf { it.isNotEmpty() },
        )
    }

    private fun paramSchema(param: Param): JsonObject =
        buildJsonObject {
            when (param.type) {
                ParamType.NUMBER -> {
                    put("type", "number")
                }

                ParamType.STRING, ParamType.ANY -> {
                    put("type", "string")
                }

                ParamType.STR -> {
                    put("type", "string")
                    param.pattern?.let { put("pattern", it) }
                    param.minLength?.let { put("minLength", it) }
                    param.maxLength?.let { put("maxLength", it) }
                    secretGatedValues(param)?.let { vs -> put("enum", JsonArray(vs.map(::JsonPrimitive))) }
                }

                ParamType.INT -> {
                    put("type", "integer")
                    param.min?.let { put("minimum", it.toLong()) }
                    param.max?.let { put("maximum", it.toLong()) }
                    secretGatedValues(param)?.let { vs -> put("enum", JsonArray(vs.map { JsonPrimitive(it.toLong()) })) }
                }

                ParamType.NUM -> {
                    put("type", "number")
                    param.min?.let { put("minimum", it) }
                    param.max?.let { put("maximum", it) }
                    secretGatedValues(param)?.let { vs -> put("enum", JsonArray(vs.map { JsonPrimitive(it.toDouble()) })) }
                }

                ParamType.BOOL -> {
                    put("type", "boolean")
                }
            }
            // A secret input's default and values are dropped: any run-grant holder reads this. See ADR-0071.
            if (!param.secret) param.default?.let { put("default", typedDefault(it, param.type)) }
            put("description", "Agent input (${param.src.name.lowercase()} param)")
        }

    /** The [Param] values served as the tool schema's `enum`: a secret input carries none (ADR-0071). */
    private fun secretGatedValues(param: Param): List<String>? = if (param.secret) null else param.values

    private fun typedDefault(
        default: String,
        type: ParamType,
    ): JsonPrimitive =
        when (type) {
            ParamType.INT -> JsonPrimitive(default.toLong())
            ParamType.NUM -> JsonPrimitive(default.toDouble())
            ParamType.BOOL -> JsonPrimitive(default.lowercase().toBooleanStrict())
            else -> JsonPrimitive(default)
        }

    internal fun agentTool(
        agent: Agent,
        principal: String?,
    ): RegisteredTool =
        RegisteredTool(
            Tool(
                name = agent.name,
                description = agent.description ?: "Homer agent '${agent.name}'",
                inputSchema = toolSchemaFor(agent),
            ),
        ) { request -> callAgentTool(agent, request, principal) }

    internal suspend fun callAgentTool(
        agent: Agent,
        request: CallToolRequest,
        principal: String?,
    ): CallToolResult =
        runTool {
            val args = request.arguments ?: JsonObject(emptyMap())
            val waitSec =
                ((args[WAIT_ARG] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0)
                    .toLong()
                    .coerceIn(0L, mcpConfig.maxWaitSec.toLong())
            val classified = classifyToolArgs(agent, args)

            val processId =
                agentRunStarter.start(
                    RunStartRequest(
                        agent = agent,
                        invocationChain = emptyList(),
                        source = "mcp",
                        owner = principal,
                        resolveInputs = {
                            agentInputResolver.resolveDebug(
                                request =
                                    InputResolutionRequest.fromHeaderMap(
                                        agent = agent,
                                        queryParameters = classified.queryParams,
                                        headers = emptyMap(),
                                        enforceRequired = true,
                                    ),
                                bodyJson = classified.bodyJson,
                            )
                        },
                    ),
                )

            if (waitSec == 0L) return@runTool runOutcome.startedResult(agent, processId)
            runOutcome.finishedResult(agent, processId, waitSec)
        }

    /**
     * The agent inputs carried by an MCP tool call, split into the shapes
     * [AgentInputResolver] expects: HTTP-style query [Parameters] and an
     * optional JSON request body.
     */
    internal class ClassifiedToolArgs(
        val queryParams: Parameters,
        val bodyJson: JsonObject?,
    )

    /**
     * Routes each tool-call argument to where the agent declared it: QUERY params to query [Parameters],
     * the rest to body fields; [WAIT_ARG] is dropped. The body is null unless it has fields or the agent
     * has an `inputSchema`, which expects a body object even when empty.
     */
    internal fun classifyToolArgs(
        agent: Agent,
        args: JsonObject,
    ): ClassifiedToolArgs {
        val queryParamNames =
            agent.effectiveInputs
                .orEmpty()
                .filter { it.src == ParamSource.QUERY }
                .map(Param::paramName)
                .toSet()
        val queryBuilder = ParametersBuilder()
        val bodyFields = mutableMapOf<String, JsonElement>()
        args.forEach { (name, value) ->
            when {
                name == WAIT_ARG -> {}

                name in queryParamNames -> {
                    queryBuilder.append(name, stringify(value))
                }

                else -> {
                    bodyFields[name] = value
                }
            }
        }
        val bodyJson =
            if (bodyFields.isNotEmpty() || agent.inputSchema != null) JsonObject(bodyFields) else null
        return ClassifiedToolArgs(queryBuilder.build(), bodyJson)
    }

    private fun stringify(value: JsonElement): String =
        when (value) {
            is JsonNull -> ""
            is JsonPrimitive -> value.content
            else -> value.toString()
        }

    companion object {
        const val WAIT_ARG = "_wait"
        private val TOOL_NAME_REGEX = Regex("^[a-zA-Z0-9_-]{1,128}$")
    }
}
