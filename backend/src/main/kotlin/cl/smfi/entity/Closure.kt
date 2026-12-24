package cl.smfi.entity

enum class ClosureStatus { ACTIVA, PROGRAMADA, EXPIRADA, ARCHIVADA }

data class TerritorialArea(val code: String, val name: String, val level: String, val parentCode: String? = null)

data class PendingClosure(
    val startsAt: String,
    val endsAt: String,
    val comment: String? = null,
    val version: Int,
    val inForce: Boolean = false,
    val areas: List<TerritorialArea> = emptyList(),
)

data class ClosurePeriod(
    val id: Long = 0,
    val speciesId: Long,
    val speciesCommonName: String = "",
    val speciesScientificName: String = "",
    val status: ClosureStatus,
    val startsAt: String,
    val endsAt: String,
    val comment: String? = null,
    val version: Int = 1,
    val archived: Boolean = false,
    val createdBy: String = "",
    val createdAt: String,
    val updatedBy: String? = null,
    val updatedAt: String? = null,
    val archivedBy: String? = null,
    val archivedAt: String? = null,
    val archiveReason: String? = null,
    val areas: List<TerritorialArea> = emptyList(),
    val pending: PendingClosure? = null,
)

data class ClosureHistory(
    val id: Long = 0,
    val closureId: Long,
    val version: Int,
    val action: String,
    val changedBy: String,
    val changedAt: String,
    val changes: String,
    val previousSnapshot: String,
)

data class ClosureConflict(
    val id: Long,
    val status: String,
    val startsAt: String,
    val endsAt: String,
    val areas: String,
)
