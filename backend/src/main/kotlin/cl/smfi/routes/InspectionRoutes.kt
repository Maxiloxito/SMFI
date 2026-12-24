package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.entity.InspectionDetail
import cl.smfi.entity.InspectionEvidence
import cl.smfi.entity.InspectionHistory
import cl.smfi.entity.InspectionSummary
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.inspection.EvidenceInput
import cl.smfi.inspection.InspectionInput
import cl.smfi.inspection.InspectionMetadata
import cl.smfi.inspection.InspectionPage
import cl.smfi.inspection.InspectionService
import cl.smfi.repository.InspectionQuery
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class InspectionRequest(
    val documentId: String? = null,
    val documentType: String = "INSPECCION",
    val folio: String = "",
    val comuna: String = "",
    val rut: String = "",
    val lugar: String = "",
    val placeType: String = "",
    val cr: Boolean = false,
    val pr: Boolean = false,
    val adminMeasure: String = "",
    val unit: String = "",
    val tool: String = "",
    val eventDate: String = "",
    val eventTime: String = "",
    val observations: String? = null,
    val signature: String? = null,
    val cometidoNumber: String? = null,
    val speciesIds: List<Long> = emptyList(),
    val inspectors: List<String> = emptyList(),
    val expectedVersion: Int? = null,
    val reason: String? = null,
    val latitude: String? = null,
    val longitude: String? = null,
)

@Serializable
data class ArchiveInspectionRequest(val reason: String = "", val confirm: Boolean = false)

@Serializable
data class EvidenceRequest(
    val fileName: String = "",
    val contentType: String = "",
    val contentBase64: String = "",
    val capturedAt: String? = null,
)

@Serializable
data class InspectionSpeciesResponse(val speciesId: Long, val commonName: String? = null, val scientificName: String? = null)

@Serializable
data class InspectionEvidenceResponse(
    val id: Long,
    val fileName: String? = null,
    val contentType: String? = null,
    val sizeBytes: Int,
    val sha256: String? = null,
    val capturedAt: String? = null,
    val addedBy: String? = null,
    val addedAt: String? = null,
)

@Serializable
data class InspectionHistoryResponse(
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
    val critical: Boolean,
    val reason: String? = null,
)

@Serializable
data class InspectionResponse(
    val id: Long,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val documentType: String,
    val status: String,
    val comuna: String,
    val rut: String,
    val lugar: String,
    val placeType: String,
    val cr: Boolean,
    val pr: Boolean,
    val adminMeasure: String,
    val unit: String,
    val tool: String,
    val eventDate: String,
    val eventTime: String,
    val observations: String? = null,
    val signature: String? = null,
    val cometidoNumber: String? = null,
    val latitude: String? = null,
    val longitude: String? = null,
    val version: Int,
    val reviewPending: Boolean,
    val reviewReason: String? = null,
    val reviewedBy: String? = null,
    val reviewedAt: String? = null,
    val createdBy: String,
    val createdAt: String,
    val updatedBy: String? = null,
    val updatedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val species: List<InspectionSpeciesResponse> = emptyList(),
    val inspectors: List<String> = emptyList(),
    val evidence: List<InspectionEvidenceResponse> = emptyList(),
    val history: List<InspectionHistoryResponse> = emptyList(),
    val canSyncEdit: Boolean = false,
)

@Serializable
data class FolioTypeResponse(val documentType: String, val prefix: String)

@Serializable
data class InspectionMetadataResponse(
    val comunas: List<String>,
    val lugares: List<String>,
    val placeTypes: List<String>,
    val adminMeasures: List<String>,
    val statuses: List<String>,
    val documentTypes: List<String>,
    val folioTypes: List<FolioTypeResponse>,
)

@Serializable
data class ReportInspectorResponse(val username: String, val fullName: String)

@Serializable
data class InspectionReportFiltersResponse(val inspectors: List<ReportInspectorResponse>, val places: List<String>)

@Serializable
data class InspectionSummaryResponse(
    val id: Long,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val documentType: String,
    val status: String,
    val title: String,
    val lugar: String,
    val unit: String,
    val eventDate: String,
    val eventTime: String,
    val version: Int,
    val reviewPending: Boolean,
    val origin: String,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String? = null,
    val snapshot: InspectionResponse? = null,
    val canSyncEdit: Boolean,
)

@Serializable
data class InspectionListResponse(
    val items: List<InspectionSummaryResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
)

fun Route.inspectionRoutes(auth: AuthService, service: InspectionService) {
    route("/api/v1/inspections") {

        post {
            val context = call.authContext(auth)
            val body = call.receive<InspectionRequest>()
            call.respond(HttpStatusCode.Created, service.create(context, body.toInput()).toResponse())
        }

        get("/metadata") {
            val context = call.authContext(auth)
            call.respond(HttpStatusCode.OK, service.metadata(context).toResponse())
        }

        get("/report-filters") {
            val context = call.authContext(auth)
            val inspectors = service.reportInspectors(context).map { (username, fullName) ->
                ReportInspectorResponse(username, fullName)
            }
            call.respond(InspectionReportFiltersResponse(inspectors, service.metadata(context).lugares))
        }

        get("/report-records") {
            val context = call.authContext(auth)
            val params = call.request.queryParameters
            call.respond(service.reportPage(context, params["kind"], params["from"], params["to"], params.queryInt("page", 1)).toResponse())
        }

        post("/{id}/evidence") {
            val context = call.authContext(auth)
            val body = call.receive<EvidenceRequest>()
            val stored = service.addEvidence(context, call.inspectionId(), body.toInput())
            call.respond(HttpStatusCode.Created, stored.toResponse())
        }

        get("/{id}/evidence/{evidenceId}") {
            val context = call.authContext(auth)
            val (metadata, bytes) = service.evidenceBytes(context, call.inspectionId(), call.evidenceId())
            call.response.header("X-Content-SHA256", metadata.sha256.orEmpty())
            call.response.header(HttpHeaders.ContentLength, bytes.size.toString())
            call.respondBytes(bytes, ContentType.parse(metadata.contentType ?: "application/octet-stream"))
        }

        post("/{id}/finalize") {
            val context = call.authContext(auth)
            call.respond(HttpStatusCode.OK, service.finalize(context, call.inspectionId()).toResponse())
        }

        get {
            val context = call.authContext(auth)
            val params = call.request.queryParameters
            val query = InspectionQuery(
                documentType = params["documentType"]?.takeIf { it.isNotBlank() },
                status = params["status"]?.takeIf { it.isNotBlank() },
                from = params["from"]?.takeIf { it.isNotBlank() },
                to = params["to"]?.takeIf { it.isNotBlank() },
                lugar = params["lugar"]?.takeIf { it.isNotBlank() },
                unit = params["unit"]?.takeIf { it.isNotBlank() },
                speciesId = params.queryLong("speciesId"),
                q = params["q"]?.takeIf { it.isNotBlank() },
                sort = params["sort"] ?: "lastModified",
                direction = params["direction"] ?: "desc",
                page = params.queryInt("page", 1),
                pageSize = params.queryInt("pageSize", 20),
                includeSnapshot = params["includeSnapshot"].equals("true", ignoreCase = true),
                includeEvidence = params["includeEvidence"].equals("true", ignoreCase = true),
            )
            call.respond(HttpStatusCode.OK, service.search(context, query).toResponse())
        }

        get("/{id}") {
            val context = call.authContext(auth)
            val detail = service.detail(context, call.inspectionId())
            call.respond(HttpStatusCode.OK, detail.toResponse(service.canSyncEdit(context, detail)))
        }

        get("/by-document/{documentId}") {
            val context = call.authContext(auth)
            val detail = service.detailByDocumentId(context, call.parameters["documentId"].orEmpty())
            call.respond(HttpStatusCode.OK, detail.toResponse(service.canSyncEdit(context, detail)))
        }

        put("/{id}") {
            val context = call.authContext(auth)
            val body = call.receive<InspectionRequest>()
            val updated = service.update(context, call.inspectionId(), body.toInput(), body.expectedVersion, body.reason)
            call.respond(HttpStatusCode.OK, updated.toResponse())
        }

        post("/{id}/review") {
            val context = call.authContext(auth)
            call.respond(HttpStatusCode.OK, service.review(context, call.inspectionId()).toResponse())
        }

        post("/{id}/archive") {
            val context = call.authContext(auth)
            val body = call.receive<ArchiveInspectionRequest>()
            call.respond(HttpStatusCode.OK, service.archive(context, call.inspectionId(), body.reason, body.confirm).toResponse())
        }
    }
}

private fun ApplicationCall.inspectionId(): Long =
    parameters["id"]?.toLongOrNull() ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "Identificador de inspección inválido.")

internal fun Parameters.queryLong(name: String): Long? {
    val raw = this[name]?.takeIf { it.isNotBlank() } ?: return null
    return raw.toLongOrNull()
        ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "El filtro $name debe ser un número entero.", mapOf("field" to name))
}

internal fun Parameters.queryInt(name: String, default: Int): Int {
    val raw = this[name]?.takeIf { it.isNotBlank() } ?: return default
    return raw.toIntOrNull()
        ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "El filtro $name debe ser un número entero.", mapOf("field" to name))
}

private fun ApplicationCall.evidenceId(): Long =
    parameters["evidenceId"]?.toLongOrNull() ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "Identificador de evidencia inválido.")

internal fun InspectionRequest.toInput(): InspectionInput = InspectionInput(
    documentId = documentId,
    documentType = documentType,
    folio = folio,
    comuna = comuna,
    rut = rut,
    lugar = lugar,
    placeType = placeType,
    cr = cr,
    pr = pr,
    adminMeasure = adminMeasure,
    unit = unit,
    tool = tool,
    eventDate = eventDate,
    eventTime = eventTime,
    observations = observations,
    signature = signature,
    cometidoNumber = cometidoNumber,
    speciesIds = speciesIds,
    inspectors = inspectors,
    latitude = latitude,
    longitude = longitude,
)

private fun EvidenceRequest.toInput(): EvidenceInput = EvidenceInput(fileName, contentType, contentBase64, capturedAt)

private fun InspectionMetadata.toResponse(): InspectionMetadataResponse = InspectionMetadataResponse(
    comunas = comunas,
    lugares = lugares,
    placeTypes = placeTypes,
    adminMeasures = adminMeasures,
    statuses = statuses,
    documentTypes = documentTypes,
    folioTypes = folioTypes.map { FolioTypeResponse(it.documentType, it.prefix) },
)

private fun InspectionDetail.toResponse(canSyncEdit: Boolean = false): InspectionResponse = InspectionResponse(
    id = inspection.id,
    documentId = inspection.documentId,
    folio = inspection.folio,
    folioStatus = inspection.folioStatus,
    documentType = inspection.documentType,
    status = inspection.status,
    comuna = inspection.comuna,
    rut = inspection.rut,
    lugar = inspection.lugar,
    placeType = inspection.placeType,
    cr = inspection.cr,
    pr = inspection.pr,
    adminMeasure = inspection.adminMeasure,
    unit = inspection.unit,
    tool = inspection.tool,
    eventDate = inspection.eventDate,
    eventTime = inspection.eventTime,
    observations = inspection.observations,
    signature = inspection.signature,
    cometidoNumber = inspection.cometidoNumber,
    latitude = inspection.latitude,
    longitude = inspection.longitude,
    version = inspection.version,
    reviewPending = inspection.reviewPending,
    reviewReason = inspection.reviewReason,
    reviewedBy = inspection.reviewedBy,
    reviewedAt = inspection.reviewedAt,
    createdBy = inspection.createdBy,
    createdAt = inspection.createdAt,
    updatedBy = inspection.updatedBy,
    updatedAt = inspection.updatedAt,
    archivedBy = inspection.archivedBy,
    archivedAt = inspection.archivedAt,
    archiveReason = inspection.archiveReason,
    species = species.map { InspectionSpeciesResponse(it.speciesId, it.commonName, it.scientificName) },
    inspectors = inspectors,
    evidence = evidence.map { it.toResponse() },
    history = history.map { it.toResponse() },
    canSyncEdit = canSyncEdit,
)

private fun InspectionEvidence.toResponse(): InspectionEvidenceResponse =
    InspectionEvidenceResponse(id, fileName, contentType, sizeBytes, sha256, capturedAt, addedBy, addedAt)

private fun InspectionHistory.toResponse(): InspectionHistoryResponse =
    InspectionHistoryResponse(version, action, changedBy, changedAt, changes, previousSnapshot, critical, reason)

private fun InspectionPage.toResponse(): InspectionListResponse =
    InspectionListResponse(items.map { it.toResponse(it.documentId in editableDocuments) }, total, page, pageSize)

private fun InspectionSummary.toResponse(canSyncEdit: Boolean): InspectionSummaryResponse = InspectionSummaryResponse(
    id = id,
    documentId = documentId,
    folio = folio,
    folioStatus = folioStatus,
    documentType = documentType,
    status = status,
    title = "$lugar — $unit",
    lugar = lugar,
    unit = unit,
    eventDate = eventDate,
    eventTime = eventTime,
    version = version,
    reviewPending = reviewPending,
    origin = "SERVIDOR",
    createdBy = createdBy,
    createdAt = createdAt,
    updatedAt = updatedAt,
    snapshot = snapshot?.toResponse(canSyncEdit),
    canSyncEdit = canSyncEdit,
)
