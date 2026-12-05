package homer.app.routes

import homer.app.models.RunMessagesListResponse
import homer.app.models.SendRunMessageRequest
import homer.app.toResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/** Operator inbox of a run: `POST` and `GET /status/{processId}/messages`. See ADR-0097. */
internal fun Route.runMessageRoutes(deps: RunMessageDeps) {
    with(deps) {
        post("/status/{processId}/messages") {
            val processId = call.processIdParameter("processId")
            val principal = call.principalName()
            // Authorize before the body is read or the service is called (ADR-0047 rule 3): a denial is the unknown-id 404.
            authorizedProcess(processManager, authorizer, principal, processId, ProcessAccess.CONTROL)
                ?: return@post call.respondProcessNotFound()
            val request = call.receiveOr400<SendRunMessageRequest>("Invalid JSON body: expected { text }")
            call.respond(HttpStatusCode.Accepted, runMessagesService.send(processId, principal, request.text).toResponse())
        }

        get("/status/{processId}/messages") {
            val processId = call.processIdParameter("processId")
            authorizedProcess(processManager, authorizer, call.principalName(), processId, ProcessAccess.SEE)
                ?: return@get call.respondProcessNotFound()
            call.respond(RunMessagesListResponse(runMessagesService.list(processId).map { it.toResponse() }))
        }
    }
}
