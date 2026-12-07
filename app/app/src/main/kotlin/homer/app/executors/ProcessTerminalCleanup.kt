package homer.app.executors

import homer.app.infra.screenFailure
import homer.app.models.ProcessStatus
import org.slf4j.Logger

/**
 * What every terminal exit of a run tells its collaborators: open questions expire, queued operator
 * messages close, and the completion continuation fires off the committed final status. Split out of
 * [ProcessExecutor], which keeps the span and the job release. ADR-0023, ADR-0097.
 */
class ProcessTerminalCleanup(
    private val questions: QuestionExpiry,
    private val runMessages: RunMessageExpiry,
    private val statusReads: RunRecords,
    // Fires completion continuations with the committed terminal status; wired lazily in DI to break
    // a cycle, and a failure is caught here, never reaching the status. ADR-0023.
    private val onTerminal: suspend (Int, ProcessStatus) -> Unit = { _, _ -> },
    // The executor's logger, so log categories do not change. ADR-0117.
    private val logger: Logger,
) {
    /** Every exit is terminal: expire open questions, close the inbox, fire continuations. */
    @Suppress("SuspendFunSwallowedCancellation") // runs under NonCancellable; a hook failure must not stop the release
    suspend fun release(
        processId: Int,
        process: Process,
    ) {
        // Every exit is terminal, so open questions can never be answered: expire them and resume
        // their waiters.
        questions.expireForProcess(processId)
        // Messages still queued can never be delivered either. A failure here must not stop the release.
        try {
            runMessages.closeForProcess(processId)
        } catch (e: Exception) {
            // Screened and class-only, like commitFailed: the raw message and stack reach no sink. ADR-0047 rule 7.
            logger.error(
                "Closing the inbox of process {} failed: {} ({})",
                processId,
                process.failureReasonRedactor.screenFailure(e.message),
                e::class.java.simpleName,
            )
        }
        // Fired off the committed final status, re-read for the KILLED-wins value; caught so a hook
        // failure never touches that status. ADR-0023.
        try {
            onTerminal(processId, statusReads.getProcessStatus(processId))
        } catch (e: Exception) {
            logger.error(
                "Continuation hook for process {} failed: {} ({})",
                processId,
                process.failureReasonRedactor.screenFailure(e.message),
                e::class.java.simpleName,
            )
        }
    }
}
