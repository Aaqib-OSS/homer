package homer.app.services

import homer.app.SpanAttributes
import homer.app.exceptions.InvocationCycleDetectedException
import homer.app.exceptions.InvocationDepthExceededException
import homer.app.executors.ProcessExecutor
import homer.app.executors.ProcessFactory
import homer.app.executors.RunSpec
import homer.app.infra.TelemetryService
import homer.app.infra.langfuseTraceTags
import homer.app.infra.stampLangfuseTrace
import homer.app.infra.startAgentRootSpan
import homer.app.models.Agent
import homer.app.models.Command
import homer.app.models.DebugStartRequest
import homer.app.models.ProcessStatus
import homer.app.models.ReplayStartRequest
import homer.app.models.RunStartRequest
import homer.app.services.persistence.ProcessRecordReads
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.AttributesBuilder
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context

/** Call-independent core of starting a run: span, cycle/depth checks, cost-cap preflight, create → launch. */
internal class AgentRunStarter(
    private val serverId: String,
    private val processExecutor: ProcessExecutor,
    private val processFactory: ProcessFactory,
    private val telemetryService: TelemetryService,
    private val costMeter: CostMeter,
    private val maxInvocationDepth: Int,
    private val cooldownGate: CooldownGate,
    // Admission gate above the claim queue: every start source queues here. See ADR-0092.
    private val maintenanceGate: MaintenanceModeService,
    // Read for the parent row's status: a start whose server-derived parent is still `WORKING`
    // is part of admitted work and does not park at the gate. See ADR-0092.
    private val processReads: ProcessRecordReads,
) {
    /** Starts a run; returns the new process id. Ordering: cycle → depth → cost cap → input resolution. */
    suspend fun start(
        request: RunStartRequest,
        extraAttributes: Attributes = Attributes.empty(),
        // Replay of stored inputs must honour the target's secret flags in force then. See ADR-0052.
        extraSecretInputKeys: Set<String> = emptySet(),
        // Set only where the server derived the parent from a run it knows is live; a
        // caller-supplied parent link leaves it false. See ADR-0092.
        serverDerivedParent: Boolean = false,
    ): Int {
        val admitted = admittedByLiveParent(serverDerivedParent, request.parentProcessId)
        return startUnderRootSpan(request.agent, "agent_request", request.owner, admitted) { span, context ->
            startGated(request, span, context, admitted, extraSecretInputKeys, extraAttributes)
        }
    }

    /**
     * Replays [ReplayStartRequest.sourceProcess]'s stored inputs as a new run — a retry or a resume. A replay is
     * manual recovery, so `afterFailure` never holds it back; `minInterval` still does. See ADR-0051, ADR-0106.
     */
    suspend fun startReplay(request: ReplayStartRequest): Int {
        val agent = request.agent
        val mode = request.mode
        return startUnderRootSpan(agent, mode.spanName, request.owner) { span, context ->
            checkPreflight(agent, emptyList(), withCooldown = false)
            // Resolvers run inside the gate: both values are decided at dequeue, not enqueue (ADR-0092).
            val rootProcessId = request.resolveRootProcessId()
            val params = request.resolveInputs() + mode.extraEnv
            // A replay keeps the SOURCE run's secret flags, unioned with the current ones; this drives the
            // trace tags and the new row's own snapshot (ADR-0052).
            val secretEnvNames = agent.secretEnvNames + request.sourceProcess.secretInputKeys.orEmpty()
            span.stampLangfuseTrace(agent, listOf(mode.tag) + langfuseTraceTags(agent, params, secretEnvNames))
            // Rendered before `create`: an unusable key fails with no row to clean up, and one
            // value goes to both the gate and the row. See ADR-0106.
            val cooldownKey = agent.renderCooldownKey(params, secretEnvNames)
            // `withoutFailureBackoff` is what exempts the replay: only a `minInterval` can refuse it. ADR-0051.
            cooldownGate.check(agent.withoutFailureBackoff(), cooldownKey)

            val result =
                processExecutor.execute(
                    processFactory.create(
                        RunSpec(
                            // Manual recovery is not gated by `afterFailure`; `minInterval` still holds. See ADR-0051.
                            agent = agent.withoutFailureBackoff(),
                            queryParams = params,
                            parentContext = context,
                            owner = request.owner,
                            extraSecretInputKeys = secretEnvNames,
                            // A replay is still part of the flow that caused the source run.
                            parentProcessId = request.sourceProcess.parentProcessId,
                            rootProcessId = rootProcessId,
                            cooldownKey = cooldownKey,
                        ),
                    ),
                    context,
                )

            span.setAllAttributes(
                startedRunAttributes(
                    result.processId,
                    agent.name,
                    mode.tag,
                    request.sourceProcess.parentProcessId,
                    rootProcessId,
                ) {
                    put(mode.ofProcessIdAttribute, request.sourceProcess.id.toLong())
                },
            )
            result.processId
        }
    }

    /** Starts a debug run of one command: manual recovery too, so only a `minInterval` can refuse it. ADR-0051. */
    suspend fun startDebug(request: DebugStartRequest): Int {
        val agent = request.agent
        return startUnderRootSpan(agent, "agent_debug_request", request.owner) { span, context ->
            checkPreflight(agent, emptyList(), withCooldown = false)
            val params = request.resolveInputs()
            span.stampLangfuseTrace(agent, listOf("debug") + langfuseTraceTags(agent, params, agent.secretEnvNames))
            // Rendered from the merged-env agent with its cooldown intact: `withoutFailureBackoff` would drop
            // an afterFailure-only cooldown and render a null key. See ADR-0106.
            val cooldownKey = agent.renderCooldownKey(params)
            cooldownGate.check(agent.withoutFailureBackoff(), cooldownKey)

            val result =
                processExecutor.execute(
                    processFactory.create(
                        RunSpec(
                            // Investigating a failure is manual recovery too; `minInterval` still holds. See ADR-0051.
                            agent = agent.withoutFailureBackoff(),
                            queryParams = params,
                            parentContext = context,
                            commandIndices = listOf(request.commandIndex),
                            owner = request.owner,
                            cooldownKey = cooldownKey,
                        ),
                    ),
                    context,
                )

            span.setAllAttributes(
                startedRunAttributes(result.processId, agent.name, "debug") {
                    put("debug.command_index", request.commandIndex.toLong())
                },
            )
            result.processId
        }
    }

    /**
     * Runs [body] under a fresh root span named [spanName] and the maintenance gate, returning its process id; a
     * failure marks the span ERROR and propagates. The gate runs before the preflight, so a released start
     * re-runs the checks and resolves inputs at dequeue, not enqueue. See ADR-0050, ADR-0092.
     */
    @Suppress("SuspendFunSwallowedCancellation") // records the span error and rethrows
    private suspend fun startUnderRootSpan(
        agent: Agent,
        spanName: String,
        owner: String?,
        admitted: Boolean = false,
        body: suspend (Span, Context) -> Int,
    ): Int {
        val span = telemetryService.tracer.startAgentRootSpan(agent, spanName)

        try {
            val context = Context.current().with(span)
            val processId = maintenanceGate.gated(owner, admitted) { body(span, context) }
            span.setStatus(StatusCode.OK)

            return processId
        } catch (e: Exception) {
            span.setStatus(StatusCode.ERROR, e.message ?: "Unknown error")
            span.recordException(e)
            throw e
        } finally {
            span.end()
        }
    }

    /** Preflight, input resolution, record creation and launch of one admitted start. */
    private suspend fun startGated(
        request: RunStartRequest,
        span: Span,
        context: Context,
        admitted: Boolean,
        extraSecretInputKeys: Set<String>,
        extraAttributes: Attributes,
    ): Int {
        val agent = request.agent
        val source = request.source
        // A keyed cooldown is checked after inputs resolve (its key is a template over them);
        // a keyless one is refused by `checkPreflight`. See ADR-0106.
        val keyedCooldown = agent.cooldown?.key != null
        checkPreflight(agent, request.invocationChain, withCooldown = !keyedCooldown)
        val newChain = request.invocationChain + agent.name
        val queryParamsEnv = request.resolveInputs()
        // Rendered before `create`: an unusable key fails with no row to clean up, and one
        // value goes to both the gate and the row. See ADR-0106.
        val cooldownKey = if (keyedCooldown) agent.renderCooldownKey(queryParamsEnv, extraSecretInputKeys) else null
        if (keyedCooldown) cooldownGate.check(agent, cooldownKey)
        // Current flags for a fresh run, unioned with a replay's snapshot.
        val secretEnvNames = agent.secretEnvNames + extraSecretInputKeys
        val traceTags = listOf(source) + langfuseTraceTags(agent, queryParamsEnv, secretEnvNames)
        span.stampLangfuseTrace(agent, traceTags)

        val result =
            processExecutor.execute(
                processFactory.create(
                    RunSpec(
                        agent = agent,
                        queryParams = queryParamsEnv,
                        parentContext = context,
                        invocationChain = newChain,
                        ancestorLockKeys = request.ancestorLockKeys,
                        owner = request.owner,
                        extraSecretInputKeys = secretEnvNames,
                        parentProcessId = request.parentProcessId,
                        rootProcessId = request.rootProcessId,
                        cooldownKey = cooldownKey,
                    ),
                ),
                context,
            )

        span.setAllAttributes(
            runAttributes(
                result.processId,
                agent,
                source,
                request.parentProcessId,
                request.rootProcessId,
                admitted,
                extraAttributes,
            ),
        )
        return result.processId
    }

    // Reads the parent's own row, never the caller's link; a false flag short-circuits before
    // the read, so naming a parent admits and probes nothing. See ADR-0092, ADR-0102.
    private suspend fun admittedByLiveParent(
        serverDerivedParent: Boolean,
        parentProcessId: Int?,
    ): Boolean =
        serverDerivedParent &&
            parentProcessId != null &&
            (maintenanceGate.isEnabled() || maintenanceGate.isDraining()) &&
            processReads.getProcessStatus(parentProcessId) == ProcessStatus.WORKING

    // Request-boundary refusals in order: cycle, depth, cost cap, cooldown. [withCooldown]
    // false leaves the cooldown check to the caller, once the key is rendered. See ADR-0106.
    private suspend fun checkPreflight(
        agent: Agent,
        invocationChain: List<String>,
        withCooldown: Boolean = true,
    ) {
        if (agent.name in invocationChain) {
            throw InvocationCycleDetectedException(agent.name, invocationChain)
        }
        if (invocationChain.size + 1 > maxInvocationDepth) {
            throw InvocationDepthExceededException(agent.name, maxInvocationDepth, invocationChain)
        }
        // Cost cap is checked at the request boundary so a refusal reaches the caller; agents
        // with no LLM command cannot accrue spend and are skipped. See ADR-0007.
        if (agent.commands.any { it is Command.LlmCommand }) {
            costMeter.checkCaps(agent.name)
        }
        if (withCooldown) cooldownGate.check(agent)
    }

    /** The `agent_request` span's attributes for the started run [processId]. */
    private fun runAttributes(
        processId: Int,
        agent: Agent,
        source: String,
        parentProcessId: Int?,
        rootProcessId: Int?,
        admitted: Boolean,
        extraAttributes: Attributes,
    ): Attributes =
        startedRunAttributes(processId, agent.name, source, parentProcessId, rootProcessId) {
            // Boolean only, never a parent's inputs: true only for a start admitted while the mode was on.
            put("maintenance.bypassed", admitted)
            putAll(extraAttributes)
        }

    /**
     * The root span's attributes of a started run: identity, start mode, the source run's parent and flow root,
     * plus [extra]. One shared shape for every start mode, so a key typo cannot stop matching a trace query.
     */
    private fun startedRunAttributes(
        processId: Int,
        agentName: String,
        source: String,
        parentProcessId: Int? = null,
        rootProcessId: Int? = null,
        extra: AttributesBuilder.() -> Unit,
    ): Attributes =
        Attributes
            .builder()
            .put(SpanAttributes.PROCESS_ID, processId.toLong())
            .put(SpanAttributes.SERVER_ID, serverId)
            .put(SpanAttributes.AGENT_NAME, agentName)
            .put(SpanAttributes.REQUEST_SOURCE, source)
            .apply { parentProcessId?.let { put(SpanAttributes.PARENT_PROCESS_ID, it.toLong()) } }
            .apply { rootProcessId?.let { put(SpanAttributes.ROOT_PROCESS_ID, it.toLong()) } }
            .apply(extra)
            .build()
}

// Flow-root id a write path may carry: [candidate] only when the root row exists and [principal]
// can see it under the read union (ADR-0037); a missing root fails closed (null). ADR-0047 rule 3.
internal suspend fun ProcessManager.visibleRootProcessId(
    principal: String?,
    authorizer: Authorizer,
    candidate: Int?,
): Int? =
    candidate?.let { rootId ->
        getProcessInfo(rootId)
            ?.takeIf { authorizer.canSee(principal, it.owner, it.agentName) }
            ?.id
    }

// The origin's own root when it has one, else the origin itself; a derived root the principal
// cannot see is dropped, never replaced by the origin's id. See ADR-0058, ADR-0047 rule 3.
internal suspend fun ProcessManager.visibleOriginRootProcessId(
    originProcessId: Int,
    principal: String?,
    authorizer: Authorizer,
): Int? {
    if (originProcessId <= 0) return null
    val origin = getProcessInfo(originProcessId) ?: return null
    val derived = origin.rootProcessId ?: return origin.id
    return visibleRootProcessId(principal, authorizer, derived)
}
