package cl.smfi.data.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

const val FIELD_COMETIDO = "COMETIDO"
const val FIELD_LANDING = "CONTROL_DESEMBARQUE"
const val FIELD_CAPTURE = "CAPTURA"
const val FIELD_CITATION = "CITACION"
const val FIELD_OCR = "TRANSCRIPCION"

@Serializable
data class FieldReport(
    val documentType: String,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val status: String,
    val version: Int,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String,
    val payload: JsonObject,
    val evidence: List<JsonObject> = emptyList(),
    val history: List<JsonObject> = emptyList(),
    val pending: Boolean = false,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val lastError: String? = null,
    val closed: Boolean = status == "SINCRONIZADO" || documentType == FIELD_CITATION && status in citationClosedStates,
    val closedAt: String? = null,
    val canRepair: Boolean = false,
    val reviewPending: Boolean = false,
    val notificationStatus: String? = null,
    val archiveDevice: String? = null,
)

internal val citationClosedStates = setOf("PENDIENTE", "CUMPLIDA", "ARCHIVADA", "ANULADA")
internal val fieldTerminalStates = setOf("ANULADO", "ARCHIVADO", "ANULADA", "ARCHIVADA")
internal fun isFieldReport(type: String) = type in setOf(FIELD_COMETIDO, FIELD_LANDING, FIELD_CAPTURE, FIELD_CITATION, FIELD_OCR)
internal fun JsonObject.field(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.rows(key: String): List<JsonObject> =
    (get(key) as? kotlinx.serialization.json.JsonArray)?.map { it as JsonObject }.orEmpty()

internal fun fieldFolioPrefix(type: String): String = when (type) {
    FIELD_COMETIDO -> "CMT"
    FIELD_LANDING -> "CDE"
    FIELD_CAPTURE -> "CAP"
    FIELD_CITATION -> "CIT"
    FIELD_OCR -> "OCR"
    else -> "INS"
}

internal fun fieldEvidenceLimit(type: String) = when (type) {
    FIELD_COMETIDO -> 10
    FIELD_LANDING -> 15
    else -> 5
}
