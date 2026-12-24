package cl.smfi.data.repository

import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.InspectionResponse
import cl.smfi.data.api.InspectionSummaryResponse
import cl.smfi.data.db.InspectionDraftEntity
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Serializable
data class InspectionFilters(
    val q: String? = null,
    val documentType: String? = null,
    val status: String? = null,
    val from: String? = null,
    val to: String? = null,
    val lugar: String? = null,
    val unit: String? = null,
    val speciesId: Long? = null,
    val sort: String = "lastModified",
    val direction: String = "desc",
) {
    fun normalized() = copy(
        q = q.searchText(240), lugar = lugar.searchText(120), unit = unit.searchText(120),
        from = from.trimmed()?.let(::inspectionDate), to = to.trimmed()?.let(::inspectionDate),
    ).also { require(it.from == null || it.to == null || it.from <= it.to) { "Revisa el rango de fechas." } }
}

data class InspectionInboxItem(
    val documentId: String,
    val folio: String,
    val documentType: String,
    val status: String,
    val lugar: String,
    val unit: String,
    val eventDate: String,
    val observations: String? = null,
    val speciesIds: List<Long> = emptyList(),
    val createdAt: String,
    val updatedAt: String,
    val serverId: Long? = null,
    val draftId: Long? = null,
    val local: Boolean = false,
    val reviewPending: Boolean = false,
    val error: String? = null,
    val missing: List<String>? = null,
)

internal val inspectionRequiredFields = listOf(
    "comuna" to "Comuna", "lugar" to "Lugar", "placeType" to "Tipo de lugar", "eventDate" to "Fecha", "eventTime" to "Hora",
    "rut" to "RUT", "unit" to "Unidad", "adminMeasure" to "Medida", "speciesIds" to "Especies", "tool" to "Herramienta",
    "inspectors" to "Fiscalizadores",
)

internal fun InspectionRequest.missingFields(): List<Pair<String, String>> = inspectionRequiredFields.filter { (key, _) ->
    when (key) {
        "comuna" -> comuna.isBlank()
        "lugar" -> lugar.isBlank()
        "placeType" -> placeType.isBlank()
        "eventDate" -> eventDate.isBlank()
        "eventTime" -> eventTime.isBlank()
        "rut" -> rut.isBlank()
        "unit" -> unit.isBlank()
        "adminMeasure" -> adminMeasure.isBlank()
        "speciesIds" -> speciesIds.isEmpty()
        "tool" -> tool.isBlank()
        else -> inspectors.isEmpty()
    }
}

internal fun InspectionResponse.toInboxItem() = InspectionInboxItem(
    documentId, folio, documentType, status, lugar, unit, eventDate, observations, species.map { it.speciesId },
    createdAt, updatedAt ?: createdAt, serverId = id, reviewPending = reviewPending,
)

internal fun InspectionSummaryResponse.toInboxItem() = snapshot?.toInboxItem() ?: InspectionInboxItem(
    documentId, folio, documentType, status, lugar, unit, eventDate,
    createdAt = createdAt, updatedAt = updatedAt ?: createdAt, serverId = id, reviewPending = reviewPending,
)

internal fun InspectionDraftEntity.toInboxItem(request: InspectionRequest, server: InspectionInboxItem?, pending: Boolean = false) = InspectionInboxItem(
    documentId, folio, documentType, if (status == "CERRADA" && pending) "LISTO_PARA_SINCRONIZAR" else status,
    request.lugar, request.unit, request.eventDate,
    request.observations, request.speciesIds, createdAt, updatedAt, serverId = server?.serverId, draftId = id,
    local = pending || status !in setOf("SINCRONIZADO", "CERRADA") || serverVersion == null || lastSyncError != null,
    reviewPending = server?.reviewPending == true, error = lastSyncError,
    missing = if (documentType == "INSPECCION") request.missingFields().map { it.second } else null,
)

internal fun inspectionInbox(
    remote: List<InspectionInboxItem>,
    local: List<InspectionInboxItem>,
    filters: InspectionFilters,
    serverFiltered: Boolean = false,
): List<InspectionInboxItem> {
    val localIds = local.mapTo(hashSetOf()) { it.documentId }
    val visible = remote.filter { it.documentId !in localIds && (serverFiltered || it.matches(filters)) } +
        local.filter { it.matches(filters) }
    val comparator = when (filters.sort) {
        "createdAt" -> compareBy<InspectionInboxItem> { instant(it.createdAt) }
        "eventDate" -> compareBy { dateOrNull(it.eventDate) }
        "status" -> compareBy { it.status }
        "lugar" -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.lugar }
        "documentType" -> compareBy { it.documentType }
        else -> compareBy { instant(it.updatedAt) }
    }
    return visible.sortedWith((if (filters.direction == "desc") comparator.reversed() else comparator)
        .thenBy { it.serverId ?: Long.MAX_VALUE }.thenBy { it.documentId })
}

private fun InspectionInboxItem.matches(filters: InspectionFilters): Boolean {
    val date = dateOrNull(eventDate)
    val listStatus = when (status) {
        "CERRADA" -> "SINCRONIZADO"
        "EN_PROGRESO" -> "EN_CURSO"
        "LISTO" -> "LISTO_PARA_SINCRONIZAR"
        else -> status
    }
    return (filters.documentType == null || filters.documentType == documentType) &&
        (filters.status == null || filters.status == listStatus) &&
        (filters.from == null || date != null && date >= filters.from) &&
        (filters.to == null || date != null && date <= filters.to) &&
        (filters.speciesId == null || filters.speciesId in speciesIds) &&
        (filters.lugar == null || lugar.contains(filters.lugar, ignoreCase = true)) &&
        (filters.unit == null || unit.contains(filters.unit, ignoreCase = true)) &&
        (filters.q == null || listOf(folio, documentId, serverId?.toString(), lugar, observations).any {
            it?.contains(filters.q, ignoreCase = true) == true
        })
}

private fun String?.trimmed() = this?.trim()?.takeIf { it.isNotEmpty() }
private fun String?.searchText(max: Int) = this?.filterNot { it.isISOControl() }?.take(max).trimmed()
private fun instant(value: String) = runCatching { Instant.parse(value) }.getOrDefault(Instant.MIN)
private fun dateOrNull(value: String) = runCatching { inspectionDate(value) }.getOrNull()
internal fun inspectionDate(value: String): String =
    (runCatching { LocalDate.parse(value) }.getOrNull()
        ?: LocalDate.parse(value, DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT)))
        .toString()
