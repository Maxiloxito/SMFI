package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.catalog.CatalogMutationRequest
import cl.smfi.catalog.CatalogMutationService
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

fun Route.catalogMutationRoutes(auth: AuthService, service: CatalogMutationService) {
    post("/api/v1/catalogs/mutations") {
        val context = call.authContext(auth)
        val body = call.readJsonBody(64 * 1024, "La operación de catálogo supera 64 KB.")
        val request = try {
            Json.decodeFromString<CatalogMutationRequest>(body)
        } catch (_: SerializationException) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La petición de catálogo no es válida.")
        }
        call.respond(service.submit(context, request))
    }
}
