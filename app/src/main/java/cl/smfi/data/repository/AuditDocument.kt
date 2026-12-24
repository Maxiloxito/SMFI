package cl.smfi.data.repository

import cl.smfi.AppContainer
import cl.smfi.data.api.AuditEventResponse
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.FIELD_OCR
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.InspectionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class AuditDocumentRef(val type: String, val uuid: String? = null, val folio: String? = null, val serverId: Long? = null)

private val auditUuid = Regex("(?i)\\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\b")
private val auditFolio = Regex("(?i)\\b(INS|CMT|CDE|CAP|CPS|CIT)-[0-9]+\\b")
private val auditInspectionId = Regex("(?i)^(?:inspecci[oó]n\\s+)?([0-9]+)(?:\\s|$)")

internal fun AuditEventResponse.metadata(): JsonObject? = detailsJson?.let {
    runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
}

internal fun AuditEventResponse.linkedInspection(): AuditDocumentRef? =
    (metadata()?.get("linkDocumentId") as? JsonPrimitive)?.content?.takeIf(auditUuid::matches)
        ?.let { AuditDocumentRef("INSPECCION", uuid = it.lowercase()) }

internal fun AuditEventResponse.documentRef(): AuditDocumentRef? {
    if (action in setOf("INSPECTION_SEARCHED", "SYNC_BATCH_APPLIED", "INSPECTION_SYNC_STARTED", "INSPECTION_SYNC_FINISHED")) return null
    val reference = objectRef.orEmpty()
    val directId = (metadata()?.get("documentId") as? JsonPrimitive)?.content?.takeIf(auditUuid::matches)
    val uuid = (directId ?: auditUuid.find(reference)?.value)?.lowercase()
    val folio = auditFolio.find(reference)?.value?.uppercase()
    val types = setOf("INSPECCION", FIELD_COMETIDO, FIELD_LANDING, FIELD_CAPTURE, FIELD_CITATION, FIELD_OCR)
    val explicit = ((metadata()?.get("documentType") ?: metadata()?.get("type")) as? JsonPrimitive)?.content
        ?.let { if (it == "DESEMBARQUE") FIELD_LANDING else it }?.takeIf { it in types }
    val type = explicit ?: when (module) {
        "INSPECCIONES", "INSPECCION" -> "INSPECCION"
        FIELD_COMETIDO, FIELD_LANDING, FIELD_CAPTURE, FIELD_CITATION, FIELD_OCR -> module
        "FOLIOS", "SINCRONIZACION", "EXPORTACIONES" -> when (folio?.substringBefore('-')) {
            "CMT" -> FIELD_COMETIDO
            "CDE" -> FIELD_LANDING
            "CAP", "CPS" -> FIELD_CAPTURE
            "CIT" -> FIELD_CITATION
            "INS" -> "INSPECCION"
            else -> if (module == "SINCRONIZACION" || module == "FOLIOS") "INSPECCION" else null
        }
        else -> null
    } ?: return null
    val serverId = auditInspectionId.find(reference)?.groupValues?.get(1)?.toLongOrNull()
        ?.takeIf { type == "INSPECCION" && it > 0 }
    if (uuid == null && folio == null && serverId == null) return null
    return AuditDocumentRef(type, uuid, folio, serverId)
}

internal data class AuditInspectionDocument(
    val item: InspectionInboxItem,
    val request: InspectionRequest,
    val server: InspectionResponse? = null,
)

internal suspend fun auditInspectionDocument(
    container: AppContainer, session: LocalSession, ref: AuditDocumentRef, online: Boolean,
): AuditInspectionDocument {
    val current = AuditTrail(container).active(session)
    val repository = container.inspectionRepository
    val known = if (ref.uuid != null) null else repository.inbox(current.userId, current.deviceId,
        InspectionFilters(q = ref.folio), onlineItems = null).firstOrNull { it.matches(ref) }
    val id = ref.uuid ?: known?.documentId
    val draft = id?.let { repository.findDraftByDocumentId(it, current.userId) }
        ?.takeIf { it.deviceId == current.deviceId && it.documentType == "INSPECCION" }
    val cached = id?.let { repository.cachedInspection(current.userId, it) }
    val remote = if (online && (draft == null || draft.serverVersion != null)) {
        try {
            when {
                ref.serverId != null -> container.inspectionApi.getInspection(current.token, ref.serverId)
                id != null -> container.inspectionApi.getInspectionByDocument(current.token, id)
                ref.folio != null -> {
                    val result = repository.inboxPage(current.userId, current.token, InspectionFilters(q = ref.folio), 1)
                    result.items.firstOrNull { it.folio == ref.folio }
                        ?.let { container.inspectionApi.getInspectionByDocument(current.token, it.documentId) }
                }
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    } else null
    AuditTrail(container).active(session)
    val official = remote ?: cached
    return when {
        remote != null -> AuditInspectionDocument(remote.toInboxItem(), remote.toRequest(), remote)
        draft != null && (official == null || draft.serverVersion == null || draft.status !in setOf("SINCRONIZADO", "CERRADA")) -> {
            val request = Json { ignoreUnknownKeys = true }.decodeFromString<InspectionRequest>(draft.payloadJson)
            AuditInspectionDocument(draft.toInboxItem(request, official?.toInboxItem(), pending = true), request, official)
        }
        official != null -> AuditInspectionDocument(official.toInboxItem(), official.toRequest(), official)
        else -> error("El documento no está disponible para esta sesión.")
    }
}

private fun InspectionInboxItem.matches(ref: AuditDocumentRef) =
    (ref.serverId != null && serverId == ref.serverId) || (ref.folio != null && folio == ref.folio)
