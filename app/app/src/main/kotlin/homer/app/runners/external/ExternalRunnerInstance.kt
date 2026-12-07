package homer.app.runners.external

import homer.app.models.RunnerFilter
import homer.app.runners.queue.ClaimConsumerInfo
import java.util.concurrent.atomic.AtomicInteger

/**
 * An instance's declared registration: the server-assigned identity ([id], [registeredAt]) and the fields the
 * registering runner declared. A parameter object, so it is exempt from the constructor-width cap (ADR-0082).
 */
data class ExternalRunnerRegistration(
    val id: String,
    val name: String,
    val declaredName: String?,
    val tags: Set<String>,
    val declaredConcurrency: Int,
    val version: String?,
    val registeredAt: Long,
)

/**
 * One registered pull-mode instance: a claim-queue consumer whose permits are its declared `concurrency` (ADR-0066).
 * [matches] also refuses while saturated or draining, so the queue's `take` never hands it a request it cannot serve.
 */
class ExternalRunnerInstance(
    override val alias: String,
    private val registration: ExternalRunnerRegistration,
) : ClaimConsumerInfo {
    val id: String get() = registration.id
    val name: String get() = registration.name
    override val tags: Set<String> get() = registration.tags
    val declaredConcurrency: Int get() = registration.declaredConcurrency
    val version: String? get() = registration.version
    val registeredAt: Long get() = registration.registeredAt

    /** The name the request declared, null when it sent none ([name] then falls back to an id prefix). */
    val declaredName: String? get() = registration.declaredName

    override val concurrency: Int get() = declaredConcurrency

    /**
     * The affinity identity: the declared name qualified with the domain alias, so a preference never names another
     * domain's instance. Null for a nameless instance, whose id prefix is not stable across reconnects (ADR-0099).
     */
    override val affinityInstance: String? get() = declaredName?.let { "$alias:$it" }

    private val activeSessions = AtomicInteger(0)
    private val openPolls = AtomicInteger(0)

    override val inUse: Int get() = activeSessions.get()

    @Volatile
    var lastSeenAt: Long = registration.registeredAt

    @Volatile
    override var draining: Boolean = false

    /**
     * At most `concurrency` claim polls may be open at once, counting live sessions
     * too — an open poll can turn into one more session, so a poll and a session
     * both hold a share of the same budget (ADR-0047 rule 4, CWE-770).
     */
    fun tryAcquirePoll(): Boolean {
        while (true) {
            val current = openPolls.get()
            if (current + activeSessions.get() >= declaredConcurrency) return false
            if (openPolls.compareAndSet(current, current + 1)) return true
        }
    }

    fun releasePoll() {
        openPolls.decrementAndGet()
    }

    fun openPolls(): Int = openPolls.get()

    fun sessionOpened() {
        activeSessions.incrementAndGet()
    }

    fun sessionClosed() {
        activeSessions.decrementAndGet()
    }

    override fun matches(filter: RunnerFilter): Boolean = !draining && activeSessions.get() < declaredConcurrency && matchesFilter(filter)
}
