package cl.smfi.data.repository

import cl.smfi.data.api.OfflineAuditEvent
import cl.smfi.data.db.AuditLogEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun AuditLogEntity.toOfflineAuditEvent(): OfflineAuditEvent {
    val (action, module) = when (eventType) {
        "LOGIN", "SERNA_PASS_UNLOCK", "SERNA_PASS_UNLOCK_FAILURE" -> "SESSION_STARTED" to "AUTENTICACION"
        "LOGOUT" -> "SESSION_REVOKED" to "AUTENTICACION"
        "CLIENT_SESSION_LOGOUT" -> eventType to "AUTENTICACION"
        "CREATE_INSPECCION" -> "INSPECTION_CREATED" to "INSPECCIONES"
        "UPDATE_INSPECCION" -> "INSPECTION_UPDATED" to "INSPECCIONES"
        "CLOSE_INSPECCION" -> "INSPECTION_CLOSED" to "INSPECCIONES"
        "EVIDENCE_CAPTURED", "EVIDENCE_UPLOADED" -> "INSPECTION_EVIDENCE_ADDED" to "INSPECCIONES"
        "INSPECTION_SEARCHED", "INSPECTION_VIEWED", "INSPECTION_UPDATED", "INSPECTION_CONFLICT_RESOLVED",
        "INSPECTION_SYNC_CORRECTED", "INSPECTION_SYNC_STARTED", "INSPECTION_SYNC_FINISHED" -> eventType to "INSPECCIONES"
        "FIELD_REPORT" -> eventType to entityType
        "CITATION_EXPORT_QUEUED", "CITATION_EXPORT_READY" -> eventType to "CITACION"
        "SPECIES_SEARCHED", "SPECIES_VIEWED" -> eventType to "ESPECIES"
        "CLOSURE_SEARCHED", "CLOSURE_VIEWED" -> eventType to "VEDAS"
        "CLIENT_CATALOG_REFRESH", "CLIENT_CATALOG_REFRESH_FAILURE" -> "CLIENT_CATALOG_REFRESH" to "CATALOGOS"
        "CLIENT_CATALOG_CHANGE", "CLIENT_CATALOG_CHANGE_FAILURE" -> "CLIENT_CATALOG_CHANGE" to entityType
        "FOLIO_ASSIGNED", "FOLIO_RELEASED" -> eventType to "FOLIOS"
        "FOLIO_ASSIGN_UNAVAILABLE" -> "FOLIO_ASSIGNED" to "FOLIOS"
        "EXPORT_CREATED", "EXPORT_FAILURE" -> "DOCUMENTS_EXPORTED" to "EXPORTACIONES"
        "AUDIT_SEARCHED", "AUDIT_SEARCH_FAILURE" -> "CLIENT_AUDIT_SEARCHED" to "AUDITORIA"
        "AUDIT_EVENT_VIEWED", "AUDIT_EVENT_VIEW_FAILURE" -> "CLIENT_AUDIT_EVENT_VIEWED" to "AUDITORIA"
        "AUDIT_EXPORTED", "AUDIT_EXPORT_FAILURE" -> "CLIENT_AUDIT_EXPORTED" to "AUDITORIA"
        "SERNA_PASS_CREATED", "SERNA_PASS_UPDATED", "SERNA_PASS_DISABLED" -> eventType to "SERNA_PASS"
        "BIOMETRIC_UNLOCK", "BIOMETRIC_UNLOCK_FAILURE" -> "BIOMETRIC_UNLOCK" to "AUTENTICACION"
        else -> "INSPECTION_UPDATED" to "INSPECCIONES"
    }
    val details = detailsJson?.trim()?.takeIf { it.length <= 2000 }
    val fields = details?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    val source = (fields?.get("source") as? JsonPrimitive)?.content
    return OfflineAuditEvent(
        eventId = eventId,
        action = action,
        module = when (entityType) {
            "SESION" -> "AUTENTICACION"
            "CATALOGO" -> "ESPECIES"
            else -> module
        },
        objectRef = entityId?.trim()?.takeIf(String::isNotEmpty)?.take(100),
        result = if (eventType.contains("ERROR") || eventType.contains("FAILURE") || eventType == "FOLIO_ASSIGN_UNAVAILABLE") {
            "FAILURE"
        } else "SUCCESS",
        occurredAt = timestamp,
        detailsJson = details?.takeIf { fields != null },
        origin = if ((module == "AUDITORIA" || action == "DOCUMENTS_EXPORTED") && source in setOf("ONLINE", "MIXED")) "ONLINE" else null,
    )
}
