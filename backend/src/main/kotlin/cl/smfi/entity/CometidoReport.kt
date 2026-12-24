package cl.smfi.entity

import kotlinx.serialization.Serializable

@Serializable
data class CometidoReport(
    val id: Long = 0,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val documentType: String = "COMETIDO",
    val status: String,
    val cometidoType: String,
    val eventDate: String,
    val startTime: String,
    val endTime: String,
    val viaticType: String? = null,
    val overtimeType: String? = null,
    val overtimeQty: Int? = null,
    val observations: String? = null,
    val signatureResponsible: String? = null,
    val signatureVobo: String? = null,
    val signatureRefusal: Boolean = false,
    val version: Int = 1,
    val reviewPending: Boolean = false,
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
    val activities: String? = null,
    val signatureResponsibleAt: String? = null,
    val signatureVoboAt: String? = null,
    val signatureRefusalAt: String? = null,
)

@Serializable
data class CometidoParticipant(
    val id: Long = 0,
    val cometidoId: Long,
    val programInstitution: String,
    val rut: String? = null,
    val fullName: String? = null,
    val displayOrder: Int = 0,
)

@Serializable
data class CometidoVehicle(
    val id: Long = 0,
    val cometidoId: Long,
    val plate: String,
    val kmStart: Long,
    val kmEnd: Long,
    val observations: String? = null,
    val displayOrder: Int = 0,
)

@Serializable
data class CometidoEvidence(
    val id: Long = 0,
    val cometidoId: Long,
    val fileName: String? = null,
    val contentType: String? = null,
    val sizeBytes: Int = 0,
    val sha256: String? = null,
    val capturedAt: String? = null,
    val addedBy: String? = null,
    val addedAt: String? = null,
)

@Serializable
data class CometidoHistory(
    val id: Long = 0,
    val cometidoId: Long,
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
data class CometidoSummary(
    val id: Long,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val documentType: String,
    val status: String,
    val cometidoType: String,
    val eventDate: String,
    val startTime: String,
    val endTime: String,
    val version: Int,
    val reviewPending: Boolean,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String? = null,
)

@Serializable
data class CometidoDetail(
    val cometido: CometidoReport,
    val participants: List<CometidoParticipant>,
    val vehicles: List<CometidoVehicle>,
    val evidence: List<CometidoEvidence>,
    val history: List<CometidoHistory>,
)
