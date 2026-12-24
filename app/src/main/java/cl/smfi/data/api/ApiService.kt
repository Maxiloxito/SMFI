package cl.smfi.data.api

import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

interface InspectionApi {
    suspend fun getMetadata(token: String): InspectionMetadataResponse
    suspend fun createInspection(token: String, request: InspectionRequest): InspectionResponse
    suspend fun addEvidence(token: String, inspectionId: Long, request: InspectionEvidenceRequest): InspectionEvidenceResponse
    suspend fun getEvidenceBytes(token: String, inspectionId: Long, evidenceId: Long): HttpResponse
    suspend fun finalizeInspection(token: String, inspectionId: Long): InspectionResponse
    suspend fun searchInspections(
        token: String,
        documentType: String?,
        status: String?,
        from: String?,
        to: String?,
        lugar: String?,
        unit: String?,
        speciesId: Long?,
        q: String?,
        sort: String,
        direction: String,
        page: Int,
        pageSize: Int,
    ): InspectionListResponse
    suspend fun getInspection(token: String, inspectionId: Long): InspectionResponse
    suspend fun getInspectionByDocument(token: String, documentId: String): InspectionResponse =
        error("Consulta por documento no disponible")
    suspend fun updateInspection(token: String, inspectionId: Long, request: InspectionRequest): InspectionResponse
    suspend fun reviewInspection(token: String, inspectionId: Long): InspectionResponse
    suspend fun archiveInspection(token: String, inspectionId: Long, request: ArchiveInspectionRequest): InspectionResponse
}

interface CatalogApi {
    suspend fun listCatalogs(token: String): CatalogListResponse
    suspend fun downloadCatalog(token: String, name: String, since: String?): CatalogDownloadResponse
    suspend fun downloadCatalog(token: String, name: String, since: String?, force: Boolean, sinceVersion: Int?): CatalogDownloadResponse =
        downloadCatalog(token, name, since)
    suspend fun mutate(token: String, request: CatalogMutationRequest): CatalogMutationReceipt =
        error("El cliente de catálogos no admite mutaciones.")
}

interface SyncApi {
    suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse
    suspend fun reconcileFolio(token: String, request: FolioReconcileRequest): FolioReconcileResponse
    suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse
    suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse
    suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String, entityType: String): EvidenceStatusResponse =
        getEvidenceStatus(token, documentId, evidenceId)
}

@Serializable
data class FolioReconcileRequest(
    val documentType: String,
    val documentId: String,
    val deviceId: String,
    val localFolio: String,
)

@Serializable
data class FolioReconcileResponse(val documentId: String, val definitiveFolio: String, val serverVersion: Int?)

interface AuditApi {
    suspend fun query(
        token: String,
        from: String?,
        to: String?,
        userId: String?,
        action: String?,
        module: String?,
        result: String?,
        objectRef: String?,
        ascending: Boolean,
        page: Int,
        snapshot: Long?,
    ): AuditPageResponse
    suspend fun getEvent(token: String, eventId: Long): AuditEventResponse
    suspend fun submitOfflineEvents(token: String, deviceId: String, appVersion: String, events: List<OfflineAuditEvent>): OfflineAuditEventsResponse
}

@Serializable
data class CreateUserRequest(
    val username: String = "",
    val fullName: String = "",
    val password: String = "",
    val role: String = "",
)

@Serializable
data class AuditPageResponse(
    val items: List<AuditEventResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val snapshot: Long,
)

@Serializable
data class AuditEventResponse(
    val id: Long,
    val userId: String,
    val role: String,
    val action: String,
    val module: String,
    val objectRef: String?,
    val result: String,
    val origin: String,
    val deviceId: String,
    val appVersion: String,
    val timestamp: String,
    val hash: String? = null,
    val prevHash: String? = null,
    val detailsJson: String? = null,
    val clientEventId: String? = null,
    val consolidated: Boolean = false,
    val previousHashMatches: Boolean? = null,
    val locallyAcknowledged: Boolean = false,
)

@Serializable
data class OfflineAuditEvent(
    val eventId: String,
    val action: String,
    val module: String,
    val objectRef: String? = null,
    val result: String? = "SUCCESS",
    val occurredAt: String,
    val detailsJson: String? = null,
    val origin: String? = null,
)

@Serializable
data class OfflineAuditEventsRequest(
    val deviceId: String,
    val appVersion: String,
    val events: List<OfflineAuditEvent>,
)

@Serializable
data class OfflineAuditEventResult(
    val eventId: String,
    val status: OfflineAuditEventStatus,
    val auditEventId: Long,
)

@Serializable
enum class OfflineAuditEventStatus { APPLIED, CONSOLIDATED }

@Serializable
data class OfflineAuditEventsResponse(
    val results: List<OfflineAuditEventResult>,
    val serverTime: String,
)
