package homer.app.routes

import homer.app.HomerHeaders
import homer.app.exceptions.QueryParamValidationException
import homer.app.infra.AgentInputResolver
import homer.app.infra.AgentInputResolver.InputResolutionRequest
import homer.app.infra.ReservedEnvNames
import homer.app.models.Agent
import homer.app.models.DebugAgentRequest
import homer.app.models.DebugStartRequest
import homer.app.models.ExecuteResponse
import homer.app.models.ProcessInfo
import homer.app.models.ReplayMode
import homer.app.models.ReplayStartRequest
import homer.app.models.RunStartRequest
import homer.app.services.AgentRunStarter
import homer.app.services.Authorizer
import homer.app.services.ProcessManager
import homer.app.services.visibleRootProcessId
import io.ktor.http.HttpStatusCode
import io.ktor.http.ParametersBuilder
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond

internal suspend fun handleAgentExecution(
    call: ApplicationCall,
    agent: Agent,
    agentInputResolver: AgentInputResolver,
    agentRunStarter: AgentRunStarter,
    // Validated against the caller's visibility by resolveParentHeaderLinks, the root being the parent's own;
    // a link is metadata only and never joins the chain or lock scope below. ADR-0058.
    links: FlowLinks = FlowLinks(),
) {
    // External callers always start a fresh chain with no inherited lock keys; the route trusts no
    // chain or lock headers (ADR-0030).
    val processId =
        agentRunStarter.start(
            RunStartRequest(
                agent = agent,
                invocationChain = emptyList(),
                source = "http",
                owner = call.principalName(),
                parentProcessId = links.parentProcessId,
                rootProcessId = links.rootProcessId,
                resolveInputs = { agentInputResolver.resolve(call, agent) },
            ),
        )

    call.respond(ExecuteResponse(processId = processId))
}

/** [AgentInputResolver.resolve] over a live call; the body is read only if an input needs it. */
internal suspend fun AgentInputResolver.resolve(
    call: ApplicationCall,
    agent: Agent,
): Map<String, String> =
    resolve(
        method = call.request.httpMethod,
        headers = call.request.headers,
        readBody = { call.receiveText() },
        request =
            InputResolutionRequest.fromHeaders(
                agent = agent,
                queryParameters = call.request.queryParameters,
                headers = call.request.headers,
                enforceRequired = true,
            ),
    )

/**
 * Reads the optional `X-Homer-Parent-Process-Id` header and resolves the parent row. A missing and an invisible
 * parent answer the same 422, so ids cannot be probed (ADR-0058); a non-integer value is a 400.
 */
internal suspend fun resolveParentProcessHeader(
    call: ApplicationCall,
    processManager: ProcessManager,
    authorizer: Authorizer,
): ProcessInfo? {
    val raw =
        call.request.headers[HomerHeaders.PARENT_PROCESS_ID]
            ?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
    val parentId =
        raw.toIntOrNull()?.takeIf { it > 0 }
            ?: throw QueryParamValidationException(
                "Invalid ${HomerHeaders.PARENT_PROCESS_ID} header. Must be a positive integer",
                HttpStatusCode.BadRequest,
            )
    val parent = processManager.getProcessInfo(parentId)
    if (parent == null || !authorizer.canSee(call.principalName(), parent.owner, parent.agentName)) {
        throw QueryParamValidationException("Parent process $parentId not found", HttpStatusCode.UnprocessableEntity)
    }
    return parent
}

/**
 * The parent id and flow root of an external run, both derived from the one visibility-checked parent row
 * [resolveParentProcessHeader] fetched, so they cannot disagree (ADR-0058).
 */
internal suspend fun resolveParentHeaderLinks(
    call: ApplicationCall,
    processManager: ProcessManager,
    authorizer: Authorizer,
): FlowLinks {
    val parent = resolveParentProcessHeader(call, processManager, authorizer) ?: return FlowLinks()
    // The parent is visible by construction, its root may not be: a hidden root is dropped, never replaced
    // by the parent id, so the run is stored rootless rather than mis-rooted (CWE-200, ADR-0058).
    val rootId =
        if (parent.rootProcessId == null) {
            parent.id
        } else {
            processManager.visibleRootProcessId(call.principalName(), authorizer, parent.rootProcessId)
        }
    return FlowLinks(parentProcessId = parent.id, rootProcessId = rootId)
}

internal suspend fun DirectStartDeps.handleAgentDebug(
    call: ApplicationCall,
    agent: Agent,
) {
    val req =
        call.receiveOr400<DebugAgentRequest>(
            "Invalid JSON body: expected { commandIndex, env, queryParams, body, headers }",
        )
    if (req.commandIndex < 0 || req.commandIndex >= agent.commands.size) {
        throw QueryParamValidationException("commandIndex out of range: ${req.commandIndex} (0..${agent.commands.size - 1})")
    }
    val reservedOverrides = req.env.keys.filter { ReservedEnvNames.isReserved(it) }
    if (reservedOverrides.isNotEmpty()) {
        throw QueryParamValidationException(
            "env overrides reserved names (Homer / host-controlled): " +
                reservedOverrides.joinToString(", "),
        )
    }
    // The request's env is merged before the start, so the inputs, the cooldown key and the run itself see it.
    val mergedEnvAgent = agent.copy(env = agent.env + req.env)
    val processId =
        agentRunStarter.startDebug(
            DebugStartRequest(
                agent = mergedEnvAgent,
                commandIndex = req.commandIndex,
                owner = call.principalName(),
                resolveInputs = { resolveDebugParams(agentInputResolver, mergedEnvAgent, req) },
            ),
        )

    call.respond(ExecuteResponse(processId = processId))
}

/**
 * The debug request's inputs, resolved through the same extraction and validation as a live run, from this
 * request rather than storage, so no historical value could have been secret under an older definition (ADR-0052).
 */
private fun resolveDebugParams(
    agentInputResolver: AgentInputResolver,
    agent: Agent,
    req: DebugAgentRequest,
): Map<String, String> {
    val builder = ParametersBuilder()
    req.queryParams.forEach { (k, v) -> builder.append(k, v) }
    return agentInputResolver.resolveDebug(
        request =
            InputResolutionRequest.fromHeaderMap(
                agent = agent,
                queryParameters = builder.build(),
                headers = req.headers,
                enforceRequired = false,
            ),
        bodyJson = req.body,
    )
}

internal suspend fun RunRouteDeps.handleRetry(
    call: ApplicationCall,
    sourceProcess: ProcessInfo,
    agent: Agent,
) {
    // The replaying caller may see the source run but not its flow root; the root is carried
    // only when they can (CWE-200, ADR-0058). Decided inside the gate, at dequeue (ADR-0092).
    val processId =
        directStart.agentRunStarter.startReplay(
            ReplayStartRequest(
                agent = agent,
                sourceProcess = sourceProcess,
                mode = ReplayMode.Retry,
                owner = call.principalName(),
                resolveRootProcessId = {
                    processManager.visibleRootProcessId(call.principalName(), authorizer, sourceProcess.rootProcessId)
                },
                // Re-validate the stored inputs against the CURRENT agent definition (a fresh request
                // would); retry must not replay values the current input policy rejects.
                resolveInputs = { directStart.agentInputResolver.resolveRetryParams(agent, sourceProcess.inputParams) },
            ),
        )

    call.respond(ExecuteResponse(processId = processId))
}

internal suspend fun RunRouteDeps.handleResume(
    call: ApplicationCall,
    sourceProcess: ProcessInfo,
    agent: Agent,
    threadId: String,
) {
    // Same root-visibility gate as retry: the resuming caller may see the source
    // run without seeing its flow root; decided at dequeue, inside the gate. ADR-0058, ADR-0092.
    val processId =
        directStart.agentRunStarter.startReplay(
            ReplayStartRequest(
                agent = agent,
                sourceProcess = sourceProcess,
                mode = ReplayMode.Resume(threadId),
                owner = call.principalName(),
                resolveRootProcessId = {
                    processManager.visibleRootProcessId(call.principalName(), authorizer, sourceProcess.rootProcessId)
                },
                // Re-validated like retry; the resume's own thread and recover markers are the mode's.
                resolveInputs = { directStart.agentInputResolver.resolveRetryParams(agent, sourceProcess.inputParams) },
            ),
        )

    call.respond(ExecuteResponse(processId = processId))
}
