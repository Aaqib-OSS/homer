package homer.app.services

import homer.app.infra.PathSafety
import homer.app.services.persistence.WorkspaceDeleteClaim
import homer.app.services.persistence.WorkspaceDeleteClaims
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import java.nio.file.Path
import java.util.UUID

/**
 * Deletes the workspace of a run evicted at capacity, whose row is already gone. The claim on the directory
 * is durable, so a delete that failed, or a crash interrupted, is retried by every workspace purge sweep.
 * See ADR-0048 (2026-11-24 amendment).
 */
internal class EvictedWorkspaceCleanup(
    private val workspaceRoot: Path,
    private val logger: Logger,
    private val claims: WorkspaceDeleteClaims,
    private val deleteContained: suspend (root: Path, dir: Path) -> Unit = { root, dir ->
        PathSafety.deleteContainedRecursively(root, dir)
    },
) {
    /** Deletes still waiting for a retry, for tests that pin the bound. */
    suspend fun pendingCount(): Int = claims.pendingWorkspaceDeleteCount()

    suspend fun delete(
        evictedId: Int,
        artifactsDir: Path,
    ) {
        when (val attempt = claimAndDelete(evictedId, artifactsDir)) {
            Attempt.Done -> {}

            Attempt.InFlight -> {
                logger.info(
                    "Skipping workspace deletion for evicted process {}: another attempt is already deleting {}",
                    evictedId,
                    artifactsDir.parent,
                )
            }

            Attempt.Shared -> {
                logger.info(
                    "Skipping workspace deletion for evicted process {}: {} is still referenced by another process",
                    evictedId,
                    artifactsDir.parent,
                )
            }

            Attempt.Full -> {
                logger.error(
                    "Workspace of evicted process {} is left on disk: {} deletes already await a retry",
                    evictedId,
                    MAX_PENDING,
                )
            }

            is Attempt.Failed -> {
                logger.warn(
                    "Failed to delete workspace of evicted process {}, retrying on every sweep: {}",
                    evictedId,
                    attempt.failure.message,
                )
            }
        }
    }

    /** Retries every held delete once; one that succeeds, or no longer applies, is dropped. */
    suspend fun retryPending() {
        for (held in claims.heldWorkspaceDeletes(MAX_PENDING)) {
            val attempt = claimAndDelete(held.evictedProcessId, held.artifactsDir)
            if (attempt is Attempt.Failed) {
                logger.debug(
                    "Retried delete of evicted process {}'s workspace failed again: {}",
                    held.evictedProcessId,
                    attempt.failure.message,
                )
            }
        }
    }

    /** What one claim-and-delete did, so the first attempt and a retry can log it differently. */
    private sealed interface Attempt {
        data object Done : Attempt

        data class Failed(
            val failure: Throwable,
        ) : Attempt

        data object InFlight : Attempt

        data object Shared : Attempt

        data object Full : Attempt
    }

    // The claim and the sharing check are one transaction, so a run registering this path is refused for as
    // long as the delete runs; an arriving attempt skips, it never takes the claim over (CWE-367, ADR-0048).
    private suspend fun claimAndDelete(
        evictedId: Int,
        artifactsDir: Path,
    ): Attempt {
        // One token per attempt: settle matches it, so only the attempt holding the claim settles it.
        val attemptToken = UUID.randomUUID().toString()
        // The release below arms before the claim and covers the whole attempt: a claim transaction can commit and
        // still throw (CWE-400); a skipped attempt's token matches no row, so its release settles nothing. ADR-0048.
        var released = false
        try {
            when (claims.claimWorkspaceDelete(artifactsDir, evictedId, MAX_PENDING, attemptToken)) {
                WorkspaceDeleteClaim.SHARED -> return Attempt.Shared
                WorkspaceDeleteClaim.FULL -> return Attempt.Full
                WorkspaceDeleteClaim.IN_FLIGHT -> return Attempt.InFlight
                WorkspaceDeleteClaim.CLAIMED -> Unit
            }
            val attempt = deleteAndSettle(evictedId, artifactsDir, attemptToken)
            released = true
            return attempt
        } finally {
            // An attempt that does not finish never reaches the settle: release its claim, or the in-flight
            // row refuses every run registering the path until the next restart (CWE-400). See ADR-0048.
            if (!released) withContext(NonCancellable) { claims.settleWorkspaceDelete(artifactsDir, attemptToken, false) }
        }
    }

    /** Deletes the directory, then settles the claim. */
    private suspend fun deleteAndSettle(
        evictedId: Int,
        artifactsDir: Path,
        attemptToken: String,
    ): Attempt {
        val failure = deleteFailure(evictedId, artifactsDir)
        claims.settleWorkspaceDelete(artifactsDir, attemptToken, failure == null)
        return if (failure == null) Attempt.Done else Attempt.Failed(failure)
    }

    /** Why the delete must be retried, or null when nothing is left to retry: deleted, or refused by containment. */
    private suspend fun deleteFailure(
        evictedId: Int,
        artifactsDir: Path,
    ): Throwable? {
        val workspaceDir = artifactsDir.parent ?: return null
        val failure =
            try {
                deleteContained(workspaceRoot, workspaceDir)
                null
            } catch (e: SecurityException) {
                // A stored path outside the workspace root fails the same way on every attempt (CWE-22).
                logger.warn("Refused to delete workspace of evicted process {}: {}", evictedId, e.message)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
        if (failure == null) {
            PathSafety.deleteEmptyAncestorsContained(workspaceRoot, workspaceDir) { relativePath, e ->
                logger.warn("Failed to remove empty parent workspace directory {}: {}", relativePath, e::class.simpleName)
            }
        }
        return failure
    }

    companion object {
        /** The bound on held deletes; each costs one delete attempt per sweep. */
        const val MAX_PENDING = 256
    }
}
