package homer.app.routes

import homer.app.exceptions.QueryParamValidationException
import homer.app.infra.ArtifactTooLargeException
import homer.app.models.ErrorResponse
import homer.app.models.ProcessInfo
import homer.app.services.Authorizer
import homer.app.services.ProcessManager
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import kotlinx.coroutines.CancellationException

/**
 * The request body as [T]; when it does not decode, throws a [QueryParamValidationException]
 * that StatusPages answers `400 {msg: errorMsg}`. Any failure but a cancellation counts, as
 * in the inline try/catch this replaced.
 */
internal suspend inline fun <reified T : Any> ApplicationCall.receiveOr400(errorMsg: String): T =
    try {
        receive<T>()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw QueryParamValidationException(errorMsg)
    }

/** The path parameter [name] the matched route declares; routing matches no request without it. */
internal fun ApplicationCall.pathParameter(name: String): String =
    checkNotNull(parameters[name]) { "route declares no {$name} path parameter" }

/** The one `400` body a non-integer process-id parameter answers, echoing nothing (ADR-0002). */
internal const val INVALID_PROCESS_ID = "Invalid process ID"

/** The one `404` body a missing or denied process answers, so the two are indistinguishable (ADR-0039, ADR-0047 rule 3). */
internal const val PROCESS_NOT_FOUND = "Process not found"

/** The grant [authorizedProcess] checks for the caller; each call site picks its own at compile time (ADR-0037). */
internal enum class ProcessAccess { SEE, CONTROL, RETRY }

/** The process id the path parameter [name] holds; a non-integer value is a `400` (ADR-0002). */
internal fun ApplicationCall.processIdParameter(name: String): Int =
    pathParameter(name).toIntOrNull() ?: throw QueryParamValidationException(INVALID_PROCESS_ID)

/**
 * The process [id] when it exists and [principal] holds [access] on it, else null — a missing and a
 * denied run read the same (ADR-0039, ADR-0047 rule 3).
 */
internal suspend fun authorizedProcess(
    processManager: ProcessManager,
    authorizer: Authorizer,
    principal: String?,
    id: Int,
    access: ProcessAccess,
): ProcessInfo? {
    val info = processManager.getProcessInfo(id) ?: return null
    val granted =
        when (access) {
            ProcessAccess.SEE -> authorizer.canSee(principal, info.owner, info.agentName)
            ProcessAccess.CONTROL -> authorizer.canControl(principal, info.owner, info.agentName)
            ProcessAccess.RETRY -> authorizer.canRetry(principal, info.owner, info.agentName)
        }
    return info.takeIf { granted }
}

/** [authorizedProcess], answering the one [PROCESS_NOT_FOUND] `404` when it is null (ADR-0047 rule 3). */
internal suspend fun authorizedProcessOr404(
    call: ApplicationCall,
    processManager: ProcessManager,
    authorizer: Authorizer,
    id: Int,
    access: ProcessAccess,
): ProcessInfo? {
    val info = authorizedProcess(processManager, authorizer, call.principalName(), id, access)
    if (info == null) call.respond(HttpStatusCode.NotFound, ErrorResponse(msg = PROCESS_NOT_FOUND))
    return info
}

/** Answers a failed `checkArtifactSize`: 413 naming both sizes when too large, else 500. */
internal suspend fun respondArtifactSizeFailure(
    call: ApplicationCall,
    failure: Throwable,
) {
    val ex = failure as? ArtifactTooLargeException
    if (ex != null) {
        call.respond(
            HttpStatusCode.PayloadTooLarge,
            ErrorResponse(msg = "Artifact exceeds server.maxArtifactBytes (${ex.size} > ${ex.maxBytes})"),
        )
    } else {
        call.respond(
            HttpStatusCode.InternalServerError,
            ErrorResponse(msg = failure.message ?: "Artifact size check failed"),
        )
    }
}
