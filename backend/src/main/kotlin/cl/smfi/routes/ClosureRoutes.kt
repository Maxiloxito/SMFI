package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.catalog.ClosureDetail
import cl.smfi.catalog.ClosureInput
import cl.smfi.catalog.ClosurePage
import cl.smfi.catalog.ClosureService
import cl.smfi.entity.ClosureHistory
import cl.smfi.entity.ClosurePeriod
import cl.smfi.entity.TerritorialArea
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.repository.ClosureQuery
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
data class ClosureRequest(
    val speciesId: Long = 0,
    val startsAt: String = "",
    val endsAt: String = "",
    val areaCodes: List<String> = emptyList(),
    val comment: String? = null,
    val confirm: Boolean = false,
)

@Serializable
data class ArchiveClosureRequest(val reason: String = "", val confirm: Boolean = false)

@Serializable
data class ClosureAreaResponse(val code: String, val name: String, val level: String, val parentCode: String? = null)

@Serializable
data class PendingClosureResponse(
    val startsAt: String,
    val endsAt: String,
    val comment: String? = null,
    val version: Int,
    val inForce: Boolean,
    val areas: List<ClosureAreaResponse> = emptyList(),
)

@Serializable
data class ClosureHistoryResponse(
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
)

@Serializable
data class ClosureResponse(
    val id: Long,
    val speciesId: Long,
    val speciesCommonName: String,
    val speciesScientificName: String,
    val status: String,
    val startsAt: String,
    val endsAt: String,
    val comment: String? = null,
    val version: Int,
    val archived: Boolean,
    val createdBy: String,
    val createdAt: String,
    val updatedBy: String? = null,
    val updatedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val areas: List<ClosureAreaResponse> = emptyList(),
    val pending: PendingClosureResponse? = null,
    val history: List<ClosureHistoryResponse> = emptyList(),
    val catalogVersion: Int? = null,
)

@Serializable
data class ClosureListResponse(
    val items: List<ClosureResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val catalogVersion: Int,
)

fun Route.closureRoutes(auth: AuthService, service: ClosureService) {
    route("/api/v1/bans") {

        post {
            val context = call.authContext(auth)
            val body = call.receive<ClosureRequest>()
            call.respond(HttpStatusCode.Created, service.create(context, body.toInput(), body.confirm).toResponse())
        }

        get {
            val context = call.authContext(auth)
            val params = call.request.queryParameters
            val query = ClosureQuery(
                speciesId = params["speciesId"]?.toLongOrNull(),
                speciesText = params["speciesText"]?.takeIf { it.isNotBlank() },
                from = params["from"]?.takeIf { it.isNotBlank() },
                to = params["to"]?.takeIf { it.isNotBlank() },
                areaCodes = params.getAll("area").orEmpty().flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() },
                status = params["status"]?.takeIf { it.isNotBlank() },
                allActive = params["allActive"] == "true",
                sort = params["sort"] ?: "startsAt",
                direction = params["direction"] ?: "asc",
                page = params["page"]?.toIntOrNull() ?: 1,
                pageSize = params["pageSize"]?.toIntOrNull() ?: 20,
            )
            call.respond(HttpStatusCode.OK, service.search(context, query).toResponse())
        }

        get("/{id}") {
            val context = call.authContext(auth)
            call.respond(HttpStatusCode.OK, service.detail(context, call.closureId()).toResponse())
        }

        put("/{id}") {
            val context = call.authContext(auth)
            val body = call.receive<ClosureRequest>()
            val updated = service.update(context, call.closureId(), body.toInput(), body.confirm)
            call.respond(HttpStatusCode.OK, updated.toResponse())
        }

        post("/{id}/archive") {
            val context = call.authContext(auth)
            val body = call.receive<ArchiveClosureRequest>()
            val archived = service.archive(context, call.closureId(), body.reason, body.confirm)
            call.respond(HttpStatusCode.OK, archived.toResponse())
        }
    }
}

private fun io.ktor.server.application.ApplicationCall.closureId(): Long =
    parameters["id"]?.toLongOrNull()
        ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "Identificador de veda inválido.")

internal fun ClosureRequest.toInput(): ClosureInput = ClosureInput(speciesId, startsAt, endsAt, areaCodes, comment)

private fun ClosureDetail.toResponse(): ClosureResponse =
    closure.toResponse().copy(history = history.map { it.toResponse() }, catalogVersion = catalogVersion)

private fun ClosurePage.toResponse(): ClosureListResponse =
    ClosureListResponse(items.map { it.toResponse() }, total, page, pageSize, catalogVersion)

fun ClosurePeriod.toResponse(): ClosureResponse = ClosureResponse(
    id = id,
    speciesId = speciesId,
    speciesCommonName = speciesCommonName,
    speciesScientificName = speciesScientificName,
    status = status.name,
    startsAt = startsAt,
    endsAt = endsAt,
    comment = comment,
    version = version,
    archived = archived,
    createdBy = createdBy,
    createdAt = createdAt,
    updatedBy = updatedBy,
    updatedAt = updatedAt,
    archivedBy = archivedBy,
    archivedAt = archivedAt,
    archiveReason = archiveReason,
    areas = areas.map { it.toResponse() },
    pending = pending?.let {
        PendingClosureResponse(it.startsAt, it.endsAt, it.comment, it.version, it.inForce, it.areas.map { area -> area.toResponse() })
    },
)

fun TerritorialArea.toResponse(): ClosureAreaResponse = ClosureAreaResponse(code, name, level, parentCode)

private fun ClosureHistory.toResponse(): ClosureHistoryResponse =
    ClosureHistoryResponse(version, action, changedBy, changedAt, changes, previousSnapshot)
