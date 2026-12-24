package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.catalog.SpeciesDetail
import cl.smfi.catalog.SpeciesInput
import cl.smfi.catalog.SpeciesPage
import cl.smfi.catalog.SpeciesService
import cl.smfi.entity.SpeciesHistory
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.repository.SpeciesQuery
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class SpeciesRequest(
    val commonName: String = "",
    val scientificName: String = "",
    val conservationCategory: String = "",
    val family: String? = null,
    val notes: String? = null,
    val confirm: Boolean = false,
)

@Serializable
data class ArchiveSpeciesRequest(val reason: String = "", val confirm: Boolean = false)

@Serializable
data class SpeciesHistoryResponse(
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
)

@Serializable
data class SpeciesResponse(
    val id: Long,
    val commonName: String,
    val scientificName: String,
    val conservationCategory: String,
    val family: String? = null,
    val notes: String? = null,
    val status: String,
    val vedaStatus: String,
    val version: Int,
    val createdBy: String,
    val createdAt: String,
    val updatedBy: String? = null,
    val updatedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val history: List<SpeciesHistoryResponse> = emptyList(),
)

@Serializable
data class SpeciesListResponse(
    val items: List<SpeciesResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val catalogVersion: Int,
)

fun Route.speciesRoutes(auth: AuthService, service: SpeciesService) {
    route("/api/v1/species") {

        post {
            val context = call.authContext(auth)
            val body = call.receive<SpeciesRequest>()
            call.respond(HttpStatusCode.Created, service.create(context, body.toInput()).toResponse())
        }

        get {
            val context = call.authContext(auth)
            val params = call.request.queryParameters
            val query = SpeciesQuery(
                commonName = params["commonName"]?.takeIf { it.isNotBlank() },
                scientificName = params["scientificName"]?.takeIf { it.isNotBlank() },
                family = params["family"]?.takeIf { it.isNotBlank() },
                category = params["category"]?.takeIf { it.isNotBlank() },
                vedaStatus = params["vedaStatus"]?.takeIf { it.isNotBlank() },
                includeArchived = params["includeArchived"] == "true",
                sort = params["sort"] ?: "commonName",
                direction = params["direction"] ?: "asc",
                page = params["page"]?.toIntOrNull() ?: 1,
                pageSize = params["pageSize"]?.toIntOrNull() ?: 20,
            )
            call.respond(HttpStatusCode.OK, service.search(context, query).toResponse())
        }

        get("/{id}") {
            val context = call.authContext(auth)
            call.respond(HttpStatusCode.OK, service.detail(context, call.speciesId()).toResponse())
        }

        put("/{id}") {
            val context = call.authContext(auth)
            val body = call.receive<SpeciesRequest>()
            val updated = service.update(context, call.speciesId(), body.toInput(), body.confirm)
            call.respond(HttpStatusCode.OK, updated.toResponse())
        }

        post("/{id}/archive") {
            val context = call.authContext(auth)
            val body = call.receive<ArchiveSpeciesRequest>()
            val archived = service.archive(context, call.speciesId(), body.reason, body.confirm)
            call.respond(HttpStatusCode.OK, archived.toResponse())
        }
    }
}

private fun io.ktor.server.application.ApplicationCall.speciesId(): Long =
    parameters["id"]?.toLongOrNull()
        ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "Identificador de especie inválido.")

internal fun SpeciesRequest.toInput(): SpeciesInput =
    SpeciesInput(commonName, scientificName, conservationCategory, family, notes)

private fun SpeciesDetail.toResponse(): SpeciesResponse =
    species.toResponse().copy(history = history.map { it.toResponse() })

private fun SpeciesPage.toResponse(): SpeciesListResponse =
    SpeciesListResponse(items.map { it.toResponse() }, total, page, pageSize, catalogVersion)

fun cl.smfi.entity.Species.toResponse(): SpeciesResponse = SpeciesResponse(
    id = id,
    commonName = commonName,
    scientificName = scientificName,
    conservationCategory = conservationCategory,
    family = family,
    notes = notes,
    status = status.name,
    vedaStatus = vedaStatus,
    version = version,
    createdBy = createdBy,
    createdAt = createdAt,
    updatedBy = updatedBy,
    updatedAt = updatedAt,
    archivedBy = archivedBy,
    archivedAt = archivedAt,
    archiveReason = archiveReason,
)

private fun SpeciesHistory.toResponse(): SpeciesHistoryResponse =
    SpeciesHistoryResponse(version, action, changedBy, changedAt, changes, previousSnapshot)
