package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.citation.CitationFilters
import cl.smfi.citation.CitationService
import cl.smfi.error.notFound
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
private data class CitationIdentityRequest(val password: String)

@Serializable
private data class CitationIdentityResponse(val citationArchiveKey: String)

fun Route.citationRoutes(auth: AuthService, citations: CitationService) {
    route("/api/v1/citations") {
        post("/confirm-identity") {
            val caller = call.authContext(auth)
            val key = auth.confirmCitationIdentity(caller, call.receive<CitationIdentityRequest>().password)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(CitationIdentityResponse(key))
        }
        get {
            val caller = call.authContext(auth)
            val query = call.request.queryParameters
            val filters = CitationFilters(query["from"].orEmpty().trim(), query["to"].orEmpty().trim(), query["inspector"].orEmpty().trim(),
                query["offender"].orEmpty().trim(), query["law"].orEmpty().trim(), query["folio"].orEmpty().trim(),
                query["status"].orEmpty().trim(), query["sort"].orEmpty().trim(), query["direction"].orEmpty().trim())
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(citations.list(caller, filters, (query["page"]?.toIntOrNull() ?: 1).coerceAtLeast(1)))
        }
        post("/search") {
            val caller = call.authContext(auth)
            val query = call.request.queryParameters
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(citations.list(caller, call.receive<CitationFilters>(), (query["page"]?.toIntOrNull() ?: 1).coerceAtLeast(1)))
        }
        get("/{documentId}") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(citations.detail(call.authContext(auth), call.parameters["documentId"].orEmpty()))
        }
        get("/{documentId}/evidence/{id}") {
            val caller = call.authContext(auth)
            val id = call.parameters["id"]?.toLongOrNull() ?: throw notFound("CITATION_EVIDENCE_NOT_FOUND", "La evidencia no existe.")
            val (type, bytes) = citations.evidenceBytes(caller, call.parameters["documentId"].orEmpty(), id)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondBytes(bytes, ContentType.parse(type))
        }
    }
}
