package homer.app.runners.external

import homer.app.exceptions.RunnerRegistrationRejectedException
import homer.app.exceptions.TooManyRunnerInstancesException
import homer.app.models.RunnerConfig
import homer.app.models.RunnerFilter
import homer.app.models.RunnerTagValidation
import homer.app.runners.Runner
import homer.app.runners.RunnerSession
import homer.app.runners.RunnerSessionParams
import homer.app.runners.queue.ClaimRequest
import homer.app.runners.queue.RunnerClaimQueue
import homer.app.runners.queue.deliveredFor
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * One `!<external>` alias (ADR-0066): its token, live instance registry and heartbeat sweep. A [Runner] only for the
 * facets `QueuedRunner` reads; sessions come from [deliverClaim] when an instance's long-poll takes a request.
 */
class ExternalRunnerDomain(
    override val alias: String,
    val config: RunnerConfig.External,
    private val queue: RunnerClaimQueue,
    override val sysEnvBackedEnvNames: Set<String> = emptySet(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) : Runner {
    override val isRemote: Boolean = true
    override val runnerEnv: Map<String, String> = config.env

    private val instances = ConcurrentHashMap<String, ExternalRunnerInstance>()
    private val sessions = ConcurrentHashMap<String, ExternalRunnerSession>()
    private val registerLock = Any()

    override suspend fun openSession(params: RunnerSessionParams): RunnerSession =
        error("External runner '$alias' sessions are created by deliverClaim, never by openSession")

    fun register(request: RegisterInstanceRequest): ExternalRunnerInstance {
        val tags =
            try {
                RunnerTagValidation.validate("runner '$alias' registration", request.tags)
            } catch (e: IllegalArgumentException) {
                throw RunnerRegistrationRejectedException(alias, e.message ?: "invalid tags", e)
            }
        config.allowedTags?.let { allowed ->
            val outside = tags - allowed.toSet()
            if (outside.isNotEmpty()) {
                throw RunnerRegistrationRejectedException(alias, "tags ${outside.sorted()} are not in allowedTags ${allowed.sorted()}")
            }
        }
        if (request.concurrency < 1 || request.concurrency > config.maxConcurrencyPerInstance) {
            throw RunnerRegistrationRejectedException(
                alias,
                "concurrency must be in 1..${config.maxConcurrencyPerInstance}; got ${request.concurrency}",
            )
        }
        val name = validatedName(request.name)
        val version = validatedVersion(request.version)
        val id = RunnerProtocol.newId()
        val instance =
            ExternalRunnerInstance(
                alias = alias,
                registration =
                    ExternalRunnerRegistration(
                        id = id,
                        name = name ?: id.take(8),
                        declaredName = name,
                        tags = tags,
                        declaredConcurrency = request.concurrency,
                        version = version,
                        registeredAt = nowMs(),
                    ),
            )
        synchronized(registerLock) {
            if (instances.size >= config.maxInstances) throw TooManyRunnerInstancesException(alias, config.maxInstances)
            // One live instance per declared name (ADR-0099); a draining one releases it, so its restarted runner re-registers (ADR-0066).
            // Checked under the insert's lock, or two simultaneous registrations would both pass.
            if (name != null && instances.values.any { !it.draining && it.declaredName == name }) {
                throw RunnerRegistrationRejectedException(alias, "instance name '$name' is already used by a live instance")
            }
            instances[id] = instance
        }
        queue.registerConsumer(instance)
        logger.info(
            "Runner '{}': instance '{}' registered with tags {} concurrency {} version {}",
            alias,
            instance.name,
            tags.sorted(),
            request.concurrency,
            instance.version,
        )
        return instance
    }

    /** The instance name [requested], null when absent or blank; rejected unless it has a tag's shape. */
    private fun validatedName(requested: String?): String? {
        // Names are logged and the route does not validate them: the tag shape keeps them safe to log verbatim (ADR-0047 rule 2, CWE-117).
        val name = requested?.takeIf { it.isNotBlank() }
        if (name != null && !RunnerTagValidation.PATTERN.matches(name)) {
            throw RunnerRegistrationRejectedException(alias, "name must match ${RunnerTagValidation.PATTERN}")
        }
        return name
    }

    /**
     * The version [requested], null when absent or blank (optional per ADR-0066); rejected unless it has a tag's shape,
     * which keeps runner-written text safe to log and show to admins. The rejection never echoes the raw value.
     */
    private fun validatedVersion(requested: String?): String? {
        val version = requested?.takeIf { it.isNotBlank() }
        if (version != null && !RunnerTagValidation.PATTERN.matches(version)) {
            throw RunnerRegistrationRejectedException(alias, "version must match ${RunnerTagValidation.PATTERN}")
        }
        return version
    }

    fun instance(id: String): ExternalRunnerInstance? = instances[id]

    fun instances(): List<ExternalRunnerInstance> = instances.values.toList()

    fun now(): Long = nowMs()

    /** Creates the session a successful claim hands to the waiting run. */
    fun openSession(
        instance: ExternalRunnerInstance,
        params: RunnerSessionParams,
    ): ExternalRunnerSession {
        val session =
            ExternalRunnerSession(RunnerProtocol.newId(), instance, this, params) { closedSession ->
                closedSession.instance.sessionClosed()
                releaseIfIdle(closedSession.instance)
            }
        instance.sessionOpened()
        sessions[session.id] = session
        return session
    }

    /**
     * Hands the claimed [request] to [instance]: completes it with a session opened here, or returns null when the run
     * stopped waiting. A failure before it is answered fails the request rather than leaving the run parked for its TTL.
     */
    @Suppress("SuspendFunSwallowedCancellation") // fails the claim under NonCancellable and rethrows
    suspend fun deliverClaim(
        instance: ExternalRunnerInstance,
        request: ClaimRequest,
    ): ClaimResponse? {
        // A claimed request is off the queue, so nothing else will ever answer it: until `delivered`, a failure here
        // must fail it.
        var delivered = false
        var session: ExternalRunnerSession? = null
        try {
            session = openSession(instance, request.params)
            if (!request.complete(session.deliveredFor(request.filter, runnerEnv))) {
                delivered = true
                // The run stopped waiting between our claim and now: as if nothing matched.
                session.close()
                return null
            }
            delivered = true
            touch(instance)
            logger.info("Runner '{}': instance '{}' claimed process {}", alias, instance.name, request.params.processId)
            return ClaimResponse(
                sessionId = session.id,
                processId = request.params.processId,
                agentName = request.params.agentName,
                tags = (request.filter as? RunnerFilter.Tags)?.tags?.sorted() ?: emptyList(),
            )
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                if (!delivered) {
                    session?.close()
                    request.fail(
                        ExternalRunnerException("Runner instance '${instance.name}' disconnected before the claim completed"),
                    )
                }
            }
            throw e
        }
    }

    fun session(id: String): ExternalRunnerSession? = sessions[id]

    fun sessions(): List<ExternalRunnerSession> = sessions.values.toList()

    /** Stops offering claims; the instance stays addressable while it has sessions in flight. */
    suspend fun deregister(id: String): Boolean {
        val instance = instances[id] ?: return false
        instance.draining = true
        queue.unregisterConsumer(instance)
        releaseIfIdle(instance)
        logger.info("Runner '{}': instance '{}' deregistered ({} session(s) still open)", alias, instance.name, instance.inUse)
        return true
    }

    /** Forgets a draining instance once its last session closed. */
    fun releaseIfIdle(instance: ExternalRunnerInstance) {
        if (instance.draining && instance.inUse == 0) instances.remove(instance.id)
    }

    fun touch(instance: ExternalRunnerInstance) {
        instance.lastSeenAt = nowMs()
    }

    fun couldServe(tags: Set<String>): Boolean = config.allowedTags?.let { it.toSet().containsAll(tags) } ?: true

    fun instanceTagSets(): Collection<Set<String>> = instances.values.filter { !it.draining }.map { it.tags }

    /** Drops every instance silent for longer than `heartbeatTimeoutSec`, failing each of its sessions. */
    suspend fun sweepExpired(): List<ExternalRunnerInstance> {
        val deadline = nowMs() - config.heartbeatTimeoutSec * 1000
        val expired = instances.values.filter { it.lastSeenAt < deadline }
        expired.forEach { instance ->
            instances.remove(instance.id)
            queue.unregisterConsumer(instance)
            logger.warn(
                "Runner '{}': instance '{}' missed its heartbeat ({} s); dropping it and failing {} run(s)",
                alias,
                instance.name,
                config.heartbeatTimeoutSec,
                instance.inUse,
            )
            sessions.values.filter { it.instance === instance }.forEach { session ->
                session.fail(
                    ExternalRunnerException("Runner instance '${instance.name}' missed its heartbeat (${config.heartbeatTimeoutSec} s)"),
                )
                // Forgotten now, not deferred like a closed session below: `fail` posts no Close
                // op, and the instance that would have polled for one was just dropped.
                sessions.remove(session.id)
            }
        }
        // A closed session stays addressable so the instance's `next` poll can still receive its
        // Close op; forget it once the instance had heartbeatTimeoutSec to collect it.
        sessions.values.filter { s -> s.closedAt?.let { it < deadline } == true }.forEach { sessions.remove(it.id) }
        return expired
    }

    companion object {
        private val logger = LoggerFactory.getLogger(ExternalRunnerDomain::class.java)
    }
}
