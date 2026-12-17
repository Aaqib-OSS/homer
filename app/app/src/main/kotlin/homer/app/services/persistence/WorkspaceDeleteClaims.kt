package homer.app.services.persistence

import java.nio.file.Path

/**
 * The claim protocol an eviction's workspace delete runs on: the claim itself, its settle, and the
 * reads the retry sweep and its bound need. A narrow port, so a deleter depends on the claim alone
 * rather than on all of retention. See ADR-0048 (2026-11-24 amendment), ADR-0083.
 */
interface WorkspaceDeleteClaims {
    /**
     * Claims [artifactsDir] for deletion by [evictedProcessId] in one write transaction, so a run registering that path
     * cannot slip between the sharing check and the delete (CWE-367); [attemptToken] marks this attempt's claim.
     * [maxPending] bounds the claim table. See ADR-0048 (2026-11-24 amendment).
     */
    suspend fun claimWorkspaceDelete(
        artifactsDir: Path,
        evictedProcessId: Int,
        maxPending: Int,
        attemptToken: String,
    ): WorkspaceDeleteClaim

    /**
     * Settles [attemptToken]'s claim on [artifactsDir]: [deleted] drops it, else it stays for the next
     * sweep. Only the attempt holding the claim settles it.
     */
    suspend fun settleWorkspaceDelete(
        artifactsDir: Path,
        attemptToken: String,
        deleted: Boolean,
    )

    /** The claims no attempt holds, oldest first, at most [limit]: what the sweep retries. */
    suspend fun heldWorkspaceDeletes(limit: Int): List<HeldWorkspaceDelete>

    /** How many claims the claim table holds, in flight or not. */
    suspend fun pendingWorkspaceDeleteCount(): Int
}
