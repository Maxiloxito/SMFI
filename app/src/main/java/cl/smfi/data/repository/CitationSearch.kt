package cl.smfi.data.repository

import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.field
import kotlinx.serialization.Serializable

@Serializable
internal data class CitationFilters(
    val from: String = "", val to: String = "", val inspector: String = "", val offender: String = "", val law: String = "",
    val folio: String = "", val status: String = "", val sort: String = "issuedDate", val direction: String = "desc",
) {
    fun hasCriteria() = listOf(from, to, inspector, offender, law, folio, status).any(String::isNotBlank)

    fun safeLabels(): Map<String, String> = mapOf(
        "Desde" to from, "Hasta" to to, "Fiscalizador" to inspector, "Infractor" to "Aplicado".takeIf { offender.isNotBlank() }.orEmpty(),
        "Normativa" to law, "Folio" to folio, "Estado" to status, "Orden" to citationSortOptions[sort].orEmpty(),
        "Dirección" to if (direction == "asc") "Ascendente" else "Descendente",
    ).filterValues(String::isNotBlank)
}

internal fun mergeCitationResults(remote: List<FieldReport>, local: List<FieldReport>, filters: CitationFilters): List<FieldReport> {
    val current = remote.associateBy { it.documentId }.toMutableMap()
    local.forEach { report ->
        if (report.pending || (current[report.documentId]?.version ?: -1) <= report.version) current[report.documentId] = report
    }
    fun date(value: String) = runCatching { inspectionDate(value) }.getOrDefault(value.trim())
    val from = date(filters.from)
    val to = date(filters.to)
    val rut = citationRut(filters.offender)
    val order = compareBy<FieldReport> {
        when (filters.sort) {
            "folio" -> it.folio
            "inspector" -> it.createdBy
            "offender" -> it.payload.citationObject("offender").field("name").lowercase()
            else -> date(it.payload.field("issuedDate"))
        }
    }.let { if (filters.direction == "asc") it else it.reversed() }.thenBy { it.documentId }
    return current.values.filter {
        val status = if (it.status in setOf("LISTO_PARA_SINCRONIZAR", "CERRADA")) {
            if (it.closed) it.payload.field("status").ifBlank { "PENDIENTE" } else "BORRADOR"
        } else it.status
        val person = it.payload.citationObject("offender")
        val date = date(it.payload.field("issuedDate"))
        (if (filters.status.isBlank()) status in citationActiveStates else status == filters.status) &&
            (from.isBlank() || date >= from) && (to.isBlank() || date <= to) &&
            it.folio.contains(filters.folio, true) && it.createdBy.contains(filters.inspector, true) &&
            (filters.law.isBlank() || it.payload.field("law") == filters.law) &&
            (person.field("name").contains(filters.offender, true) || rut != null && citationRut(person.field("rut")) == rut)
    }.sortedWith(order)
}
