package homer.app.infra

import homer.app.models.truncateFailureReason

/** What a failure carrying no message is reported as, so a sink never renders `null`. */
const val UNKNOWN_FAILURE_MESSAGE = "Unknown error"

/** What a failure is reported as when the redactor itself fails; nothing of the message is known to be safe. */
const val WITHHELD_FAILURE_MESSAGE = "failure message withheld"

/**
 * Screens [message] for the sinks that carry a failure: the run's needles first, then the storage
 * bound, so no span status, log line or stored step error quotes a secret. See ADR-0047 rule 7.
 */
fun SecretRedactor.screenFailure(message: String?): String {
    if (message == null) return UNKNOWN_FAILURE_MESSAGE
    return try {
        truncateFailureReason(redact(message))
    } catch (_: Exception) {
        // Fail closed: a redactor that threw has screened nothing, so none of the message is served.
        WITHHELD_FAILURE_MESSAGE
    }
}
