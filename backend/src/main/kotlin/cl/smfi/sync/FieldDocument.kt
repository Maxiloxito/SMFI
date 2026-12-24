package cl.smfi.sync

import cl.smfi.auth.AuthContext
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.conflict
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.query
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection

internal val fieldDocumentJson = Json { ignoreUnknownKeys = true }

data class FieldDocumentReceipt(val documentId: String, val folio: String, val folioStatus: String, val version: Int)

internal class FieldDocumentConflict(val version: Int) : RuntimeException("El documento tiene una versión diferente.")

@Serializable
internal data class ArchiveFieldDocument(val reason: String, val archive: Boolean = false)

internal fun requireChangeReason(value: String?): String = value?.trim()?.takeIf { it.length in 1..500 }
    ?: throw badRequest(ErrorCode.VALIDATION_ERROR, "Indique un motivo de 1 a 500 caracteres.", mapOf("field" to "reason"))

internal fun requireVersion(operation: SyncOperation, version: Int, status: String) {
    if (operation.baseVersion != version) throw FieldDocumentConflict(version)
    if (status in setOf("ANULADO", "ARCHIVADO", "ANULADA", "ARCHIVADA")) {
        throw conflict("DOCUMENT_ARCHIVED", "El documento está en solo lectura.")
    }
}

internal fun requireAvailableDocumentId(connection: Connection, documentId: String) {
    if (connection.query(
        "SELECT document_id FROM inspections WHERE document_id = ? " +
            "UNION ALL SELECT document_id FROM cometido_reports WHERE document_id = ? " +
            "UNION ALL SELECT document_id FROM landing_controls WHERE document_id = ? " +
            "UNION ALL SELECT document_id FROM capture_records WHERE document_id = ? " +
            "UNION ALL SELECT document_id FROM citations WHERE document_id = ? " +
            "UNION ALL SELECT document_id FROM ocr_documents WHERE document_id = ?",
        List(6) { documentId },
    ) { it.getString(1) }.isNotEmpty()) {
        throw conflict("DOCUMENT_DUPLICATE", "Ya existe un documento con ese identificador.")
    }
}

internal fun documentDiff(before: JsonObject, after: JsonObject): JsonObject = buildJsonObject {
    (before.keys + after.keys).filter { before[it] != after[it] }.forEach { key ->
        put(key, buildJsonObject {
            before[key]?.let { put("before", it) }
            after[key]?.let { put("after", it) }
        })
    }
}

internal fun AuditRepository.enqueueFieldDocument(
    connection: Connection,
    caller: AuthContext,
    type: String,
    documentId: String,
    action: String,
    timestamp: String,
) = enqueue(
    connection, userId = caller.user.username, role = caller.user.role.name,
    action = action, module = type, objectRef = documentId, origin = "OFFLINE",
    deviceId = caller.session.deviceId, appVersion = caller.session.appVersion, timestamp = timestamp,
)
