package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.capture.CaptureHistoryFilters
import cl.smfi.capture.CaptureService
import cl.smfi.error.notFound
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import java.util.UUID

fun Route.captureRoutes(auth: AuthService, captures: CaptureService) {
    route("/api/v1/captures") {
        get {
            val query = call.request.queryParameters
            call.respond(captures.list(call.authContext(auth), (query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 100),
                (query["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)))
        }
        get("/vessels") { call.respond(captures.vessels(call.authContext(auth))) }
        get("/regulations") { call.respond(captures.quotaCatalog(call.authContext(auth))) }
        get("/source/{type}/{documentId}") {
            val caller = call.authContext(auth)
            val raw = call.parameters["documentId"].orEmpty()
            val id = runCatching { UUID.fromString(raw).toString() }.getOrNull()?.takeIf { it.equals(raw, true) }
                ?: throw notFound("CAPTURE_SOURCE_MISSING", "El documento de origen no está disponible.")
            call.respond(captures.source(caller, call.parameters["type"].orEmpty(), id))
        }
        get("/history") {
            val query = call.request.queryParameters
            val filters = CaptureHistoryFilters(query["vessel"].orEmpty().trim(), query["from"].orEmpty().trim(), query["to"].orEmpty().trim(),
                query["species"].orEmpty().trim(), query["place"].orEmpty().trim())
            call.respond(captures.history(call.authContext(auth), filters, (query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 100),
                (query["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)))
        }
        get("/{documentId}") {
            call.respond(captures.detail(call.authContext(auth), call.parameters["documentId"].orEmpty())
                ?: throw notFound("CAPTURE_NOT_FOUND", "La captura no existe."))
        }
        get("/{documentId}/evidence/{id}") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: throw notFound("CAPTURE_EVIDENCE_NOT_FOUND", "La evidencia no existe.")
            val (type, bytes) = captures.evidenceBytes(caller, call.parameters["documentId"].orEmpty(), id)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondBytes(bytes, ContentType.parse(type))
        }
    }
}
