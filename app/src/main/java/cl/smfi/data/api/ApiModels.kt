package cl.smfi.data.api

import kotlinx.serialization.Serializable

@Serializable
data class LoginRequest(
    val username: String = "",
    val password: String = "",
    val rememberMe: Boolean = false,
    val deviceId: String = "",
    val appVersion: String = "",
)

@Serializable
data class SernaPassLoginRequest(
    val username: String = "",
    val code: String = "",
    val rememberMe: Boolean = false,
    val deviceId: String = "",
    val appVersion: String = "",
)

@Serializable
data class UserResponse(
    val id: Long,
    val username: String,
    val fullName: String,
    val role: String,
    val enabled: Boolean,
)

@Serializable
data class SessionResponse(
    val token: String,
    val expiresAt: String,
    val absoluteExpiresAt: String,
    val rememberMe: Boolean,
    val user: UserResponse,
)

@Serializable
data class RenewResponse(
    val expiresAt: String,
    val absoluteExpiresAt: String,
    val renewed: Boolean,
)

@Serializable
data class SernaPassRequest(
    val password: String = "",
    val code: String = "",
    val confirmation: String = "",
)

@Serializable
data class SernaPassDisableRequest(
    val password: String = "",
)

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
data class InspectionEvidenceRequest(
    val fileName: String = "",
    val contentType: String = "",
    val contentBase64: String = "",
    val capturedAt: String? = null,
)

@Serializable
data class ArchiveInspectionRequest(
    val reason: String = "",
    val confirm: Boolean = false,
)

@Serializable
data class InspectionSpeciesResponse(
    val speciesId: Long,
    val commonName: String? = null,
    val scientificName: String? = null,
)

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
)

@Serializable
data class InspectionListResponse(
    val items: List<InspectionSummaryResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
)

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
data class FolioTypeResponse(
    val documentType: String,
    val prefix: String,
)

@Serializable
data class SyncBatchRequest(
    val deviceId: String,
    val appVersion: String,
    val operations: List<SyncOperation>,
)

@Serializable
data class SyncOperation(
    val operationId: String,
    val documentId: String,
    val entityType: String,
    val action: SyncAction,
    val localId: String,
    val baseVersion: Int? = null,
    val payload: String,
    val checksum: String,
    val createdAt: String,
)

@Serializable
enum class SyncAction { CREATE, UPDATE, DELETE, CLOSE }

@Serializable
data class SyncBatchResponse(
    val results: List<SyncOperationResult>,
    val serverTime: String,
)

@Serializable
data class SyncOperationResult(
    val operationId: String,
    val status: SyncStatus,
    val serverVersion: Int? = null,
    val code: String? = null,
    val message: String? = null,
    val documentId: String? = null,
    val folio: String? = null,
    val folioStatus: String? = null,
)

@Serializable
enum class SyncStatus { APPLIED, ALREADY_APPLIED, CONFLICT, REJECTED }

@Serializable
data class EvidenceChunkRequest(
    val documentId: String,
    val evidenceId: String,
    val chunkIndex: Int,
    val totalChunks: Int,
    val chunkSha256: String,
    val contentBase64: String,
    val contentType: String,
    val fileName: String,
    val fileSha256: String,
    val capturedAt: String? = null,
    val deviceId: String? = null,
    val entityType: String? = null,
    val reason: String? = null,
)

@Serializable
data class EvidenceChunkResponse(
    val documentId: String,
    val evidenceId: String,
    val chunkIndex: Int,
    val received: Boolean,
    val replay: Boolean,
    val receivedChunks: Int,
    val totalChunks: Int,
    val complete: Boolean,
    val serverEvidenceId: Long? = null,
    val serverVersion: Int? = null,
)

@Serializable
data class EvidenceStatusResponse(
    val documentId: String,
    val evidenceId: String,
    val totalChunks: Int,
    val received: List<Int>,
    val missing: List<Int>,
    val complete: Boolean,
    val serverEvidenceId: Long? = null,
    val serverVersion: Int? = null,
)

@Serializable
data class CatalogStampResponse(
    val name: String,
    val version: Int,
    val updatedAt: String,
)

@Serializable
data class CatalogListResponse(
    val catalogs: List<CatalogStampResponse>,
    val conservationCategories: List<String>,
    val families: List<String>,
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
data class SpeciesHistoryResponse(
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
)

@Serializable
data class SpeciesListResponse(
    val items: List<SpeciesResponse>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val catalogVersion: Int,
)

@Serializable
data class CatalogDownloadResponse(
    val name: String,
    val version: Int,
    val updatedAt: String,
    val full: Boolean,
    val species: List<SpeciesResponse> = emptyList(),
    val bans: List<ClosureResponse> = emptyList(),
    val areas: List<ClosureAreaResponse> = emptyList(),
)

@Serializable
data class ClosureResponse(
    val id: Long,
    val speciesId: Long,
    val speciesCommonName: String,
    val speciesScientificName: String,
    val startsAt: String,
    val endsAt: String,
    val areas: List<ClosureAreaResponse>,
    val comment: String? = null,
    val status: String,
    val version: Int,
    val createdBy: String,
    val createdAt: String,
    val updatedBy: String? = null,
    val updatedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val history: List<ClosureHistoryResponse> = emptyList(),
    val pending: PendingClosureResponse? = null,
    val catalogVersion: Int? = null,
)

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
data class ClosureAreaResponse(
    val code: String,
    val name: String,
    val level: String,
    val parentCode: String? = null,
)

@Serializable
data class ClosureHistoryResponse(
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
    val critical: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class ErrorResponse(
    val code: String,
    val message: String,
    val details: Map<String, String> = emptyMap(),
)

@Serializable
data class OkResponse(
    val message: String,
)
