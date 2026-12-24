package cl.smfi.entity

data class Inspection(
    val id: Long = 0,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val documentType: String = "INSPECCION",
    val status: String,
    val comuna: String,
    val rut: String,
    val lugar: String,
    val placeType: String,
    val cr: Boolean = false,
    val pr: Boolean = false,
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
)

data class InspectionSpeciesRef(
    val id: Long = 0,
    val inspectionId: Long,
    val speciesId: Long,
    val commonName: String? = null,
    val scientificName: String? = null,
)

data class InspectionEvidence(
    val id: Long = 0,
    val inspectionId: Long,
    val fileName: String? = null,
    val contentType: String? = null,
    val sizeBytes: Int = 0,
    val sha256: String? = null,
    val capturedAt: String? = null,
    val addedBy: String? = null,
    val addedAt: String? = null,
)

data class InspectionHistory(
    val id: Long = 0,
    val inspectionId: Long,
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
    val critical: Boolean = false,
    val reason: String? = null,
)

data class InspectionSummary(
    val id: Long,
    val documentId: String,
    val folio: String,
    val folioStatus: String,
    val documentType: String,
    val status: String,
    val lugar: String,
    val unit: String,
    val eventDate: String,
    val eventTime: String,
    val version: Int,
    val reviewPending: Boolean,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String? = null,
    val snapshot: InspectionDetail? = null,
)

data class InspectionDetail(
    val inspection: Inspection,
    val species: List<InspectionSpeciesRef>,
    val inspectors: List<String>,
    val evidence: List<InspectionEvidence>,
    val history: List<InspectionHistory>,
)
