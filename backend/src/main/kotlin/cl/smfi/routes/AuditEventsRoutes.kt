package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.sync.AuditEventsContract
import cl.smfi.sync.AuditEventsRequest
import cl.smfi.sync.AuditEventsService
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val eventsJson = Json { ignoreUnknownKeys = true }

fun Route.auditEventRoutes(auth: AuthService, events: AuditEventsService) {
    post(AuditEventsContract.PATH) {
        val context = call.authContext(auth)
        val body = call.readJsonBody(AuditEventsContract.MAX_BODY_BYTES, "El lote de eventos supera el máximo permitido.")
        val request = try {
            eventsJson.decodeFromString<AuditEventsRequest>(body)
        } catch (_: SerializationException) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La petición no es válida: revise el cuerpo y los parámetros.")
        }
        call.respond(events.ingest(context, request))
    }
}
