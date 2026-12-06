package homer.app.services

import homer.app.EnvConstants
import homer.app.config.ContinuationTuning
import homer.app.exceptions.ContinuationNotFoundException
import homer.app.exceptions.ContinuationNotPendingException
import homer.app.exceptions.TooManyPendingContinuationsException
import homer.app.infra.coRunCatching
import homer.app.models.ProcessStatus
import homer.app.models.RecordPageRequest
import homer.app.models.ResultEnvParam
import homer.app.services.persistence.ContinuationRepository
import homer.app.services.persistence.RecordPage
import org.slf4j.Logger

/** Status names used as the `continuations.status` column value. */
enum class ContinuationStatus { PENDING, DISPATCHING, DISPATCHED, FAILED, CANCELLED, EXPIRED }

/**
 * Continuation shape, the `continuations.kind` column: [SINGLE] resumes the target when its one watched
 * process ends, [JOIN] once after the last of N watched processes ends. See ADR-0026.
 */
enum class ContinuationKind { SINGLE, JOIN }

/**
 * One watched sub-process of a [ContinuationKind.JOIN] continuation: the process to
 * wait on, the LangGraph interrupt id its result is keyed under in the resume map, and
 * the per-sub result transformer (null = pass the raw result). See ADR-0026.
 */
data class JoinWatch(
    val watchedProcessId: Int,
    val interruptId: String,
    val resultTransformer: ResultEnvParam? = null,
)

/**
 * A completion continuation: the target to start, with the watched result under [resumeParam], once the
 * watched process ends. A JOIN's [watchedProcessId] is the sentinel `0`; [watches] holds its set.
 * See ADR-0023, ADR-0026.
 */
data class Continuation(
    val id: Int,
    val watchedProcessId: Int,
    val status: ContinuationStatus,
    val targetAgentName: String,
    val params: Map<String, String>,
    val resumeParam: String = EnvConstants.LG_RESUME,
    val resultTransformer: ResultEnvParam? = null,
    val originProcessId: Int,
    val originAgentName: String,
    val expiresAt: Long?,
    val createdAt: Long,
    val firedAt: Long? = null,
    val firedProcessId: Int? = null,
    val error: String? = null,
    // Target agent's `secret: true` envNames at registration; see Dispatch.secretInputKeys.
    val secretInputKeys: Set<String>? = null,
    // Target agent's `secret: true` paramNames at registration; see Dispatch.secretParamNames.
    val secretParamNames: Set<String>? = null,
    val kind: ContinuationKind = ContinuationKind.SINGLE,
    val watches: List<JoinWatch> = emptyList(),
    // The origin process's owner, copied in at registration (live, since the origin
    // may have finished by fire time) so the fired run inherits it. See ADR-0038.
    val owner: String? = null,
    // Fire attempts already spent on this continuation. Non-zero only for one that
    // failed transiently and was released back to PENDING for a later retry.
    val fireAttempts: Int = 0,
)

/**
 * Transform cap (4 MiB): the largest artifact a server-side JsonPath/regex transform will parse
 * (`GET /api/v1/callback/results/{token}` answers 413 above it). Shared with [ContinuationFireService]
 * so no `resultRef` is ever minted for a transformed result that the fetch could not serve.
 */
internal const val RESULT_TRANSFORM_MAX_BYTES = 4L * 1024 * 1024

/**
 * Completion continuations: the repository-facing owner of the row primitives (ADR-0023) — the
 * registration gates and the ADR-0052 snapshot are [ContinuationRegistrationGate], the fire itself
 * [ContinuationFireService], and the start path [ContinuationStartService]. ADR-0023, ADR-0026.
 */
internal class ContinuationService(
    private val repository: ContinuationRepository,
    private val gate: ContinuationRegistrationGate,
    private val fires: ContinuationFireService,
    private val processManager: ProcessManager,
    private val logger: Logger,
    private val tuning: ContinuationTuning = ContinuationTuning(),
) {
    /**
     * Checks everything [create] does before its insert, throwing what [create] would. A caller starting a
     * sub first must call it, so a 4xx leaves no untracked run. See ADR-0023, ADR-0026, ADR-0039.
     */
    suspend fun validate(
        originProcessId: Int,
        target: String,
        resumeParam: String,
        params: Map<String, String>,
        ttlSec: Int?,
    ): Unit = gate.validate(processManager.getProcessInfo(originProcessId), originProcessId, target, resumeParam, params, ttlSec)

    suspend fun create(
        originProcessId: Int,
        watchedProcessId: Int,
        target: String,
        params: Map<String, String>,
        resumeParam: String,
        resultTransformer: ResultEnvParam?,
        ttlSec: Int?,
    ): Int {
        val continuation =
            gate
                .pendingContinuation(processManager.getProcessInfo(originProcessId), originProcessId, target, params, resumeParam, ttlSec)
                .copy(watchedProcessId = watchedProcessId, resultTransformer = resultTransformer)
        val id =
            repository.create(continuation, tuning.dispatch.maxPending)
                ?: throw TooManyPendingContinuationsException(tuning.dispatch.maxPending)
        logger.info(
            "Process {} registered continuation {} watching process {} -> agent '{}'",
            originProcessId,
            id,
            watchedProcessId,
            target,
        )
        // The watched run may have ended before this insert, unseen by its terminal hook: fire it here.
        // The claim CAS keeps it exactly-once. See ADR-0023.
        val watchedStatus = processManager.getProcessStatus(watchedProcessId)
        if (watchedStatus in TERMINAL_STATUSES) {
            fires.fire(continuation.copy(id = id), watchedStatus)
        }
        return id
    }

    /** [ContinuationRegistrationGate.validateJoin] over this origin's row; a caller starting subs calls it first. */
    suspend fun validateJoin(
        originProcessId: Int,
        target: String,
        subAgents: List<String>,
        resumeParam: String,
        params: Map<String, String>,
        ttlSec: Int?,
    ): Unit =
        gate.validateJoin(
            processManager.getProcessInfo(originProcessId),
            originProcessId,
            target,
            subAgents,
            resumeParam,
            params,
            ttlSec,
        )

    /**
     * Registers a JOIN over the started subs in [watches], resuming [target] once the last ends. Re-validates
     * only the continuation's own inputs, and fires at once if every sub already ended. See ADR-0026.
     */
    suspend fun createJoin(
        originProcessId: Int,
        watches: List<JoinWatch>,
        target: String,
        params: Map<String, String>,
        resumeParam: String,
        ttlSec: Int?,
    ): Int {
        val continuation =
            gate
                .pendingContinuation(processManager.getProcessInfo(originProcessId), originProcessId, target, params, resumeParam, ttlSec)
                .copy(kind = ContinuationKind.JOIN, watches = watches)
        val id =
            repository.createJoin(continuation, watches, tuning.dispatch.maxPending)
                ?: throw TooManyPendingContinuationsException(tuning.dispatch.maxPending)
        logger.info(
            "Process {} registered join continuation {} watching {} process(es) -> agent '{}'",
            originProcessId,
            id,
            watches.size,
            target,
        )
        // Every sub may have ended before this insert, unseen by their hooks: fire it here. The claim
        // CAS keeps it exactly-once. See ADR-0026.
        val registered = continuation.copy(id = id)
        if (allWatchedTerminal(registered)) {
            fires.fireJoin(registered)
        }
        return id
    }

    /** True when every watched sub of a JOIN continuation has reached a terminal status. */
    private suspend fun allWatchedTerminal(continuation: Continuation): Boolean =
        continuation.watches.all { processManager.getProcessStatus(it.watchedProcessId) in TERMINAL_STATUSES }

    /**
     * The completion trigger: fires every PENDING continuation watching [processId], at any terminal
     * [status], each behind its claim CAS. Never throws, so it cannot corrupt that status. See ADR-0023.
     */
    suspend fun onProcessTerminal(
        processId: Int,
        status: ProcessStatus,
    ) {
        val pending =
            coRunCatching {
                repository.findByWatchedProcessId(processId)
            }.getOrElse { e ->
                logger.error("Continuation lookup for terminal process {} failed: {}", processId, e.message, e)
                emptyList()
            }
        for (continuation in pending) {
            fires.fire(continuation, status)
        }
        // A JOIN fires once all its watched runs are terminal; two subs ending together both see that,
        // and fireJoin's claim CAS keeps it exactly-once. See ADR-0026.
        val joins =
            coRunCatching {
                repository.findJoinsByWatchedProcessId(processId)
            }.getOrElse { e ->
                logger.error("Join lookup for terminal process {} failed: {}", processId, e.message, e)
                return
            }
        for (continuation in joins) {
            if (allWatchedTerminal(continuation)) fires.fireJoin(continuation)
        }
    }

    suspend fun get(id: Int): Continuation? = repository.get(id)

    suspend fun page(
        status: ContinuationStatus?,
        agentName: String?,
        request: RecordPageRequest,
    ): RecordPage<Continuation> = repository.page(status, agentName, request)

    suspend fun cancel(id: Int) {
        val existing = repository.get(id) ?: throw ContinuationNotFoundException(id)
        if (existing.status != ContinuationStatus.PENDING) {
            throw ContinuationNotPendingException(id, existing.status.name)
        }
        repository.cancel(id)
            ?: throw ContinuationNotPendingException(id, repository.get(id)?.status?.name ?: existing.status.name)
    }

    suspend fun sweepExpired() {
        val expired = repository.expirePending(tuning.nowSec())
        if (expired.isNotEmpty()) {
            logger.info("Swept {} expired continuation(s)", expired.size)
        }
    }

    /** Deletes settled continuations older than `settledRetentionSec`, with their watch rows. See ADR-0023. */
    suspend fun pruneSettled() {
        val retention = tuning.dispatch.settledRetentionSec
        val pruned = repository.pruneSettled(tuning.nowSec() - retention)
        if (pruned > 0) {
            logger.info("Pruned {} settled continuation(s) older than {} s", pruned, retention)
        }
    }

    /** Fails continuations left DISPATCHING by a restart (avoids duplicate re-fire). Boot only. */
    suspend fun failOrphanedDispatching() {
        val orphaned = repository.failOrphanedDispatching(tuning.nowSec())
        if (orphaned.isNotEmpty()) {
            logger.warn("Failed {} continuation(s) interrupted mid-dispatch by restart", orphaned.size)
        }
    }

    /**
     * Fires any PENDING continuation whose watched process was already terminal before this boot —
     * the terminal hook never ran (or its commit raced the crash), so resume here. The claim CAS
     * makes this safe to run alongside a concurrent live terminal hook. Boot only.
     */
    suspend fun refirePendingTerminal() {
        for (continuation in repository.list(ContinuationStatus.PENDING)) {
            when (continuation.kind) {
                ContinuationKind.SINGLE -> {
                    val status = processManager.getProcessStatus(continuation.watchedProcessId)
                    if (status in TERMINAL_STATUSES) {
                        logger.info(
                            "Re-firing continuation {} whose watched process {} ended before restart",
                            continuation.id,
                            continuation.watchedProcessId,
                        )
                        fires.fire(continuation, status)
                    }
                }

                ContinuationKind.JOIN -> {
                    if (allWatchedTerminal(continuation)) {
                        logger.info(
                            "Re-firing join continuation {} whose {} watched process(es) all ended before restart",
                            continuation.id,
                            continuation.watches.size,
                        )
                        fires.fireJoin(continuation)
                    }
                }
            }
        }
    }

    /**
     * Re-fires continuations whose transient failure retry is due. Driven by
     * [ContinuationSweepService] on the same interval as the TTL sweep.
     */
    suspend fun sweepRetries() {
        val due =
            coRunCatching {
                repository.findDueRetries(tuning.nowSec())
            }.getOrElse { e ->
                logger.error("Continuation retry lookup failed: {}", e.message, e)
                return
            }
        for (continuation in due) fireIfWatchedTerminal(continuation)
    }

    /** Fires [continuation] once what it watches is terminal: its one process, or every watched one for a JOIN. */
    private suspend fun fireIfWatchedTerminal(continuation: Continuation) {
        when (continuation.kind) {
            ContinuationKind.SINGLE -> {
                val status = processManager.getProcessStatus(continuation.watchedProcessId)
                if (status in TERMINAL_STATUSES) fires.fire(continuation, status)
            }

            ContinuationKind.JOIN -> {
                if (allWatchedTerminal(continuation)) fires.fireJoin(continuation)
            }
        }
    }

    private companion object {
        val TERMINAL_STATUSES =
            setOf(
                ProcessStatus.FINISHED,
                ProcessStatus.FAILED,
                ProcessStatus.KILLED,
                ProcessStatus.UNKNOWN,
            )
    }
}
