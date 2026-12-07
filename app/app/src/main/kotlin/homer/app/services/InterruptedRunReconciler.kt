package homer.app.services

import homer.app.executors.RunMessageExpiry
import homer.app.infra.PurgeSchedule
import homer.app.services.persistence.ProcessRepository
import homer.app.services.persistence.RecordedHooks
import homer.app.services.persistence.resetInFlightWorkspaceDeletes
import org.slf4j.Logger

/**
 * The restart-interrupted half of boot reconciliation: `CREATED`/`WORKING` runs become `UNKNOWN`, their OPEN questions
 * expire, their QUEUED messages become UNDELIVERED (ADR-0097), every `UNKNOWN` row still missing purge times is stamped
 * from its agent's current `workspace`, and an in-flight evicted-workspace delete claim is released. ADR-0020, ADR-0048.
 */
internal class InterruptedRunReconciler(
    private val processRepository: ProcessRepository,
    private val questionsService: QuestionsService,
    private val runMessagesService: RunMessageExpiry,
    private val hookService: HookService,
    private val agentsService: AgentsService,
    private val logger: Logger,
) {
    /** Sweeps the interrupted state for [now] (epoch seconds) and returns the hooks the UNKNOWN writes recorded. */
    suspend fun reconcile(now: Long): RecordedHooks {
        // No delete attempt is running in a process that just started, so a claim still marked in flight is
        // one the crash interrupted: releasing it hands the directory to the purge sweep (ADR-0048).
        processRepository.resetInFlightWorkspaceDeletes()
        // UNKNOWN records hooks through ProcessManager's per-transition lookup, so a hook
        // declared for UNKNOWN fires for a restart-interrupted run too. See ADR-0107.
        val interrupted = processRepository.markInterruptedAsUnknown(now, hookService.recording())
        if (interrupted.processIds.isNotEmpty()) {
            logger.info(
                "Reconciled {} interrupted process(es) to UNKNOWN after restart: {}",
                interrupted.processIds.size,
                interrupted.processIds,
            )
            for (processId in interrupted.processIds) {
                questionsService.expireForProcess(processId)
                runMessagesService.closeForProcess(processId)
            }
        }
        // Backstop for a run whose inbox close failed, or whose server stopped before it ran.
        runMessagesService.closeForEndedRuns()
        val agents = agentsService.agents
        val stamped =
            processRepository.stampUnknownPurgeTimes(now) { agentName ->
                agents[agentName]?.let { PurgeSchedule.of(it.workspace) } ?: PurgeSchedule.DEFAULT
            }
        if (stamped > 0) logger.info("Scheduled the purge of {} UNKNOWN process(es)", stamped)
        return interrupted.hooks
    }
}
