package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.notFound
import cl.smfi.ocr.InstitutionalOcr
import cl.smfi.ocr.OcrRecognitionRequest
import cl.smfi.ocr.OcrService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val ocrJson = Json { ignoreUnknownKeys = true }

fun Route.ocrRoutes(auth: AuthService, reports: OcrService, remote: InstitutionalOcr) {
    route("/api/v1/ocr") {
        get("/capabilities") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(remote.capabilities(call.authContext(auth)))
        }
        post("/recognize") {
            val caller = call.authContext(auth)
            val local = call.request.local
            val forwardedProto = call.request.headers.getAll("X-Forwarded-Proto")
            remote.authorizeRequest(caller, local.scheme, local.remoteAddress, forwardedProto)
            val body = call.readJsonBody(700 * 1024, "La imagen supera el tamaño máximo.")
            val request = try {
                ocrJson.decodeFromString<OcrRecognitionRequest>(body)
            } catch (_: SerializationException) {
                throw badRequest(ErrorCode.VALIDATION_ERROR, "La solicitud de transcripción no es válida.")
            }
            val result = withContext(Dispatchers.IO) { remote.recognize(caller, request) }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(result)
        }
        get("/link") {
            val caller = call.authContext(auth)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(reports.lookupLink(caller, call.request.queryParameters["reference"].orEmpty()))
        }
        get("/{documentId}") {
            val caller = call.authContext(auth)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(reports.detail(caller, call.parameters["documentId"].orEmpty()))
        }
        get("/{documentId}/evidence/{id}") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: throw notFound(ErrorCode.EVIDENCE_NOT_FOUND, "La imagen no existe.")
            val (type, bytes) = reports.evidenceBytes(caller, call.parameters["documentId"].orEmpty(), id)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondBytes(bytes, ContentType.parse(type))
        }
    }
}
