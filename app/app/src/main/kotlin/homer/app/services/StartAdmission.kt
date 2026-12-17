package homer.app.services

import homer.app.models.ProcessStatus
import homer.app.services.persistence.ProcessRecordReads

/**
 * Whether a start runs now: the maintenance gate it queues behind (ADR-0092, ADR-0102) and the
 * server-derived-parent flag that lets a start belonging to live work skip the queue. Split out of
 * `AgentRunStarter` so its own ordering reads as one thing (root CLAUDE.md section 2).
 */
internal class StartAdmission(
    // Admission gate above the claim queue: every start source queues here. See ADR-0092.
    private val maintenanceGate: MaintenanceModeService,
    // Read for the parent row's status: a start whose server-derived parent is still `WORKING`
    // is part of admitted work and does not park at the gate. See ADR-0092.
    private val processReads: ProcessRecordReads,
) {
    /** Parks behind the gate and runs [start] when its turn comes; [admitted] work never queues. */
    suspend fun <T> gated(
        owner: String?,
        admitted: Boolean = false,
        start: suspend () -> T,
    ): T = maintenanceGate.gated(owner, admitted, start)

    // Reads the parent's own row, never the caller's link; a false flag short-circuits before
    // the read, so naming a parent admits and probes nothing. See ADR-0092, ADR-0102.
    suspend fun admittedByLiveParent(
        serverDerivedParent: Boolean,
        parentProcessId: Int?,
    ): Boolean =
        serverDerivedParent &&
            parentProcessId != null &&
            (maintenanceGate.isEnabled() || maintenanceGate.isDraining()) &&
            processReads.getProcessStatus(parentProcessId) == ProcessStatus.WORKING
}
