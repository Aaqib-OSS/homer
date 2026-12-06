package homer.app.fixtures

import org.junit.jupiter.api.Assumptions
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * Host-capability probes the transfer tests share with `:app`'s `TestFixtures`, which delegates
 * here so the two ends cannot drift (ADR-0119).
 */
object TransferFixtures {
    /**
     * Creates a FIFO at [fifo], or skips the test where `mkfifo` is unavailable (non-POSIX
     * hosts). Never reads it: a blocking open is exactly what the guards under test prevent.
     */
    fun mkfifoOrSkip(fifo: Path) {
        val made = runCatching { ProcessBuilder("mkfifo", fifo.toString()).start().waitFor() == 0 }.getOrDefault(false)
        Assumptions.assumeTrue(made && Files.exists(fifo), "mkfifo unavailable; skipping FIFO case")
    }

    /**
     * Returns true only when chmod-style POSIX read-only bits actually prevent writes
     * for the running process. False on non-POSIX filesystems and when running as root,
     * which bypasses mode bits (common in CI containers).
     */
    fun posixPermissionsEnforced(): Boolean {
        val tmp =
            try {
                Files.createTempDirectory("posix-perm-check")
            } catch (_: Exception) {
                return false
            }
        return try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("r-xr-xr-x"))
            !Files.isWritable(tmp)
        } catch (_: UnsupportedOperationException) {
            false
        } finally {
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rwxr-xr-x"))
            } catch (_: Exception) {
                // a failed cleanup does not fail the test
            }
            try {
                Files.deleteIfExists(tmp)
            } catch (_: Exception) {
                // a failed cleanup does not fail the test
            }
        }
    }
}
