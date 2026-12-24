package cl.smfi.sync

import cl.smfi.auth.AuthContext
import cl.smfi.error.forbidden
import cl.smfi.repository.query
import cl.smfi.security.Tokens
import javax.sql.DataSource

internal fun requireDocumentOwner(dataSource: DataSource, caller: AuthContext, documentId: String) {
    val origin = documentOrigins(dataSource, listOf(documentId)).firstOrNull() ?: return
    if (origin.userId != caller.user.id) {
        throw forbidden("SYNC_ACCOUNT_MISMATCH", "El documento pertenece a otra cuenta.")
    }
    if (origin.deviceKey != Tokens.sha256(caller.session.deviceId)) {
        throw forbidden("SYNC_DEVICE_MISMATCH", "El documento pertenece a otro dispositivo.")
    }
}

internal fun foreignDocuments(dataSource: DataSource, caller: AuthContext, documentIds: List<String>): Set<String> {
    val deviceKey = Tokens.sha256(caller.session.deviceId)
    return documentOrigins(dataSource, documentIds).filter { it.userId != caller.user.id || it.deviceKey != deviceKey }
        .mapTo(mutableSetOf()) { it.documentId }
}

private data class DocumentOrigin(val documentId: String, val userId: Long, val deviceKey: String)

private fun documentOrigins(dataSource: DataSource, documentIds: List<String>): List<DocumentOrigin> {
    if (documentIds.isEmpty()) return emptyList()
    val placeholders = documentIds.joinToString(",") { "?" }
    return dataSource.query(
        "SELECT document_id, user_id, device_key FROM sync_applied_operations " +
            "WHERE document_id IN ($placeholders) AND server_version = 1 ORDER BY applied_at, operation_id",
        documentIds,
    ) { DocumentOrigin(it.getString("document_id"), it.getLong("user_id"), it.getString("device_key")) }
        .distinctBy { it.documentId }
}
