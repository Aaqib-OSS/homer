package homer.app.services

import homer.app.exceptions.CooldownActiveException
import homer.app.exceptions.CostCapExceededException
import homer.app.exceptions.HomerException
import homer.app.exceptions.MaxLockWaitersExceededException
import homer.app.exceptions.MaxQueuedRunsExceededException
import homer.app.exceptions.ProcessManagerAtCapacityException
import homer.app.exceptions.ServerDrainingException
import homer.app.models.Agent
import homer.app.models.ProcessStatus
import homer.app.services.persistence.ContinuationRepository
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.Logger
import kotlin.math.min
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Fires a continuation once what it watches is terminal: claims the row (PENDING→DISPATCHING CAS), starts
 * the re-checked target with the resume payload, and settles DISPATCHED, deferred or FAILED. Never throws.
 * See ADR-0023, ADR-0026.
 */
@OptIn(ExperimentalTime::class)
internal class ContinuationFireService(
    private val repository: ContinuationRepository,
    private val derivedRunStarter: DerivedRunStarter,
    private val resultReader: ContinuationResultReader,
    private val processManager: ProcessManager,
    private val logger: Logger,
    private val nowSec: () -> Long = { Clock.System.now().epochSeconds },
) {
    /** Fires a single-watch [continuation] whose watched process ended with [status]. */
    suspend fun fire(
        continuation: Continuation,
        status: ProcessStatus,
    ) {
        if (!repository.claim(continuation.id)) return
        val now = nowSec()
        val agent = dispatchableTarget(continuation, now, "Continuation") ?: return
        startTarget(continuation, agent, now, "Continuation") {
            val extracted =
                resultReader.extractResult(continuation.watchedProcessId, continuation.resultTransformer, continuation.targetAgentName)
            resultReader.buildResumePayload(status, continuation.watchedProcessId, extracted)
        }
    }

    /**
     * The target agent of a claimed [continuation] while it is still loaded, a dispatch
     * target, and reachable from the origin agent; otherwise the continuation is marked
     * FAILED and null is returned. [label] prefixes the log line.
     */
    private suspend fun dispatchableTarget(
        continuation: Continuation,
        now: Long,
        label: String,
    ): Agent? =
        when (
            val check =
                derivedRunStarter.checkTarget(
                    targetAgentName = continuation.targetAgentName,
                    owner = continuation.owner,
                    dispatchingAgent = continuation.originAgentName,
                )
        ) {
            is DerivedTargetCheck.Ready -> {
                check.agent
            }

            DerivedTargetCheck.NotLoaded -> {
                failFire(continuation, "Target agent '${continuation.targetAgentName}' not found", now, label)
            }

            DerivedTargetCheck.NotAuthorized -> {
                failFire(
                    continuation,
                    "agent '${continuation.originAgentName}' is not authorized to dispatch to '${continuation.targetAgentName}'",
                    now,
                    label,
                )
            }

            DerivedTargetCheck.NotOptedIn -> {
                failFire(continuation, "Target agent '${continuation.targetAgentName}' is no longer an allowed dispatch target", now, label)
            }
        }

    /** Marks a claimed [continuation] FAILED with [msg] and logs it under [label]; returns null. */
    private suspend fun failFire(
        continuation: Continuation,
        msg: String,
        now: Long,
        label: String,
    ): Agent? {
        repository.markFailed(continuation.id, msg, now)
        logger.warn("$label {} failed: {}", continuation.id, msg)
        return null
    }

    /**
     * Starts [agent] for a claimed [continuation] with the resume payload [payload] builds
     * under [Continuation.resumeParam], and settles the continuation DISPATCHED, deferred or
     * FAILED. [label] prefixes the log lines and the fallback failure messages.
     */
    private suspend fun startTarget(
        continuation: Continuation,
        agent: Agent,
        now: Long,
        label: String,
        payload: suspend () -> String,
    ) {
        try {
            val processId =
                derivedRunStarter.startInheriting(
                    origin =
                        derivedRunStarter.originRun(
                            id = continuation.originProcessId,
                            agentName = continuation.originAgentName,
                            owner = continuation.owner,
                        ),
                    agent = agent,
                    params = continuation.params,
                    payloadParam = continuation.resumeParam,
                    payload = payload,
                    secretSnapshot =
                        RegistrationSecretSnapshot(
                            envNames = continuation.secretInputKeys.orEmpty(),
                            paramNames = continuation.secretParamNames,
                        ),
                    source = "continuation",
                    label = label,
                )
            repository.markDispatched(continuation.id, processId, now)
            logger.info("$label {} fired -> run {}", continuation.id, processId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HomerException) {
            settleFailedFire(continuation, e, "$label failed", now)
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected ${label.lowercase()} failure"
            repository.markFailed(continuation.id, msg, now)
            logger.warn("$label {} failed to fire (unexpected): {}", continuation.id, msg, e)
        }
    }

    /**
     * Fires a JOIN [continuation] once, claimed like [fire]: the target resumes with one map keyed by
     * interrupt id, each value a single fan-out's payload. Never throws. See ADR-0026.
     */
    suspend fun fireJoin(continuation: Continuation) {
        if (!repository.claim(continuation.id)) return
        val now = nowSec()
        val agent = dispatchableTarget(continuation, now, "Join continuation") ?: return
        startTarget(continuation, agent, now, "Join continuation") {
            val perSub =
                buildMap<String, JsonElement> {
                    for (watch in continuation.watches) {
                        val status = processManager.getProcessStatus(watch.watchedProcessId)
                        val extracted =
                            resultReader.extractResult(watch.watchedProcessId, watch.resultTransformer, continuation.targetAgentName)
                        // Each entry is the same JSON string a single fanout delivers, kept as a string
                        // value so the parent's homer_fanout decodes its own per-branch payload unchanged.
                        put(
                            watch.interruptId,
                            JsonPrimitive(resultReader.buildResumePayload(status, watch.watchedProcessId, extracted)),
                        )
                    }
                }
            Json.encodeToString(JsonObject.serializer(), JsonObject(perSub))
        }
    }

    /**
     * Settles a fire that threw [e]: a transient refusal returns to PENDING for a backed-off retry, bounded
     * by [MAX_FIRE_ATTEMPTS] and the TTL; any other fails at once. See ADR-0023.
     */
    private suspend fun settleFailedFire(
        continuation: Continuation,
        e: HomerException,
        fallbackMessage: String,
        now: Long,
    ) {
        val msg = e.message ?: fallbackMessage
        val attempts = continuation.fireAttempts + 1
        if (!isTransientFireFailure(e) || attempts >= MAX_FIRE_ATTEMPTS) {
            val reason = if (isTransientFireFailure(e)) "$msg (gave up after $attempts attempts)" else msg
            repository.markFailed(continuation.id, reason, now)
            logger.warn("Continuation {} failed to fire: {}", continuation.id, reason)
            return
        }
        val delaySec = retryDelaySec(attempts)
        repository.releaseForRetry(continuation.id, msg, attempts, now + delaySec)
        logger.info(
            "Continuation {} fire deferred (attempt {}/{}, retry in {}s): {}",
            continuation.id,
            attempts,
            MAX_FIRE_ATTEMPTS,
            delaySec,
            msg,
        )
    }

    internal companion object {
        // A transient failure retries on a delay doubling up to an hour, bounded by MAX_FIRE_ATTEMPTS
        // and the TTL; HookFireService shares it. See ADR-0023, ADR-0107.
        const val MAX_FIRE_ATTEMPTS = 8
        const val RETRY_BASE_DELAY_SEC = 60L
        const val RETRY_MAX_DELAY_SEC = 3600L
        const val BACKOFF_SHIFT_CAP = 30

        /**
         * The one retryability policy of [ContinuationFireService] and [HookFireService]: true for a
         * start-time refusal that reflects momentary server or agent state. See ADR-0023, ADR-0107.
         */
        internal fun isTransientFireFailure(e: HomerException): Boolean =
            e is CooldownActiveException ||
                e is CostCapExceededException ||
                e is ProcessManagerAtCapacityException ||
                e is MaxQueuedRunsExceededException ||
                e is MaxLockWaitersExceededException ||
                // A drain refusal is released for the next boot's sweep, so the fire is not lost. ADR-0102.
                e is ServerDrainingException

        /** The doubling back-off delay before a transient fire failure's attempt number [attempts] (1-based). */
        internal fun retryDelaySec(attempts: Int): Long =
            min(RETRY_MAX_DELAY_SEC, RETRY_BASE_DELAY_SEC shl (attempts - 1).coerceAtMost(BACKOFF_SHIFT_CAP))
    }
}
