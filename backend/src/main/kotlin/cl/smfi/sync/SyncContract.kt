package cl.smfi.sync

import kotlinx.serialization.Serializable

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
enum class SyncStatus {
    APPLIED,

    ALREADY_APPLIED,

    CONFLICT,

    REJECTED,
}

object SyncContract {
    const val MAX_BATCH_SIZE = 50
    const val SYNC_PATH = "/api/v1/sync/batch"

    const val MAX_BATCH_BYTES = 4 * 1024 * 1024
    const val MAX_CHUNK_REQUEST_BYTES = 512 * 1024

    const val EVIDENCE_CHUNK_PATH = "/api/v1/sync/evidence/chunk"
    const val EVIDENCE_STATUS_PATH = "/api/v1/sync/evidence/{documentId}/{evidenceId}"
}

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
