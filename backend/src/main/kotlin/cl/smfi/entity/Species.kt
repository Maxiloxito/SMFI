package cl.smfi.entity

enum class SpeciesStatus { ACTIVA, ARCHIVADA }

data class Species(
    val id: Long = 0,
    val commonName: String,
    val scientificName: String,
    val scientificNameNormalized: String,
    val conservationCategory: String,
    val family: String? = null,
    val notes: String? = null,
    val status: SpeciesStatus = SpeciesStatus.ACTIVA,
    val version: Int = 1,
    val createdBy: String,
    val createdAt: String,
    val updatedBy: String? = null,
    val updatedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val vedaStatus: String = "SIN_VEDA",
)

data class SpeciesHistory(
    val id: Long = 0,
    val speciesId: Long,
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
)

data class SpeciesDependency(val kind: String, val reference: String, val status: String)