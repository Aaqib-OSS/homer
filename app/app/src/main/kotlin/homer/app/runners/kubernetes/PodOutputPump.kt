package homer.app.runners.kubernetes

import homer.app.infra.LineFilteringOutputStream
import homer.app.infra.OutputLineFilter
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import kotlin.io.path.outputStream

/**
 * Copies one exec stream into [target] on a daemon thread. Past [join]'s bound its file and source are closed and an
 * unopened file is never opened, so a late read cannot reach the artifact or overwrite a marker written after the join.
 */
internal class PodOutputPump(
    private val source: InputStream,
    private val target: Path,
    filter: OutputLineFilter?,
    /** The stream [target] holds, as the failure reason names it. */
    val stream: String,
) {
    private val lock = Any()
    private var file: OutputStream? = null
    private var abandoned = false

    /** Set when the pump lost [target] while not abandoned: the step fails on it (ADR-0063). */
    @Volatile
    var failed = false
        private set

    private val thread =
        Thread {
            try {
                val raw =
                    synchronized(lock) {
                        if (abandoned) return@Thread
                        target.outputStream().also { file = it }
                    }
                val out = if (filter != null) LineFilteringOutputStream(raw, filter) else raw
                out.use { source.copyTo(it) }
            } catch (e: Exception) {
                logger.warn("Failed to pump pod output to {}", target, e)
                synchronized(lock) { if (!abandoned) failed = true }
                // Nobody drains the stream any more: close it so the pod command is not left
                // blocked on a full buffer until its timeout.
                runCatching { source.close() }
            }
        }.apply {
            isDaemon = true
            name = "homer-pod-output-pump"
            start()
        }

    fun join(ms: Long) {
        thread.join(ms)
        if (!thread.isAlive) return
        logger.warn("pod output pump for {} still running {} ms after the exec ended", target, ms)
        synchronized(lock) {
            abandoned = true
            runCatching { file?.close() }
        }
        runCatching { source.close() }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PodOutputPump::class.java)
    }
}
