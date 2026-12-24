package cl.smfi.data.export

import cl.smfi.data.repository.inspectionDate
import kotlinx.serialization.Serializable
import java.util.Locale

internal enum class PeriodReportType(val code: String, val title: String) {
    INSPECTORS("REPORTE-INSPECCIONES-FISCALIZADOR", "Inspecciones por Fiscalizador"),
    SPECIES("REPORTE-ESPECIES", "Especies más inspeccionadas");

    fun allowed(role: String) = role == "ADMINISTRADOR" || this == INSPECTORS && role == "FISCALIZADOR"
}

internal data class PeriodCriteria(val from: String, val to: String, val inspector: String?, val place: String?) {
    fun labels() = linkedMapOf(
        "Desde" to exportValue("eventDate", from), "Hasta" to exportValue("eventDate", to), "Fiscalizador" to (inspector ?: "Todos"),
    ).apply { place?.let { put("Lugar", it) } }
}

internal fun periodCriteria(from: String, to: String, inspector: String?, place: String?): PeriodCriteria {
    fun parse(value: String, label: String): String = runCatching { inspectionDate(value.trim()) }.getOrElse {
        throw ExportError("Ingresa una fecha de $label válida (DD/MM/AAAA).")
    }
    val start = parse(from, "inicio")
    val end = parse(to, "fin")
    if (start > end) throw ExportError("La fecha de inicio debe ser anterior o igual a la de fin.")
    return PeriodCriteria(start, end, inspector?.trim()?.lowercase(Locale.ROOT)?.ifBlank { null }, place?.trim()?.ifBlank { null })
}

@Serializable
internal data class ReportInspector(val username: String, val fullName: String) {
    val label: String get() = if (fullName.isBlank() || fullName.equals(username, ignoreCase = true)) username else "$fullName ($username)"
}

@Serializable
internal data class PeriodOptions(val inspectors: List<ReportInspector> = emptyList(), val places: List<String> = emptyList())

internal data class PeriodPreview(val report: TabularExport, val partial: Boolean)

internal fun buildPeriodReport(
    type: PeriodReportType,
    criteria: PeriodCriteria,
    official: List<ExportRecord>?,
    local: List<ExportRecord>,
    inspectorNames: Map<String, String> = emptyMap(),
): TabularExport {
    val dated = mergeExportRecords(official, local).mapNotNull { record ->
        val date = runCatching { inspectionDate(record.fields["eventDate"].orEmpty()) }.getOrNull()
        val names = record.inspectorUsernames.map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty).distinct()
        val place = record.fields["lugar"].orEmpty()
        if (date == null || date !in criteria.from..criteria.to || names.isEmpty() || record.archiveMark.isNotEmpty() ||
            (criteria.place != null && !criteria.place.equals(place, ignoreCase = true)) ||
            (criteria.inspector != null && criteria.inspector !in names)
        ) return@mapNotNull null
        Triple(record, date, names)
    }
    val filters = criteria.labels().also {
        if (type == PeriodReportType.SPECIES && criteria.place == null) it["Lugar"] = "Todos"
    }
    val sections = mutableListOf<ExportTable>()
    val bars = mutableListOf<Pair<String, Int>>()
    if (type == PeriodReportType.INSPECTORS) {
        val counts = dated.flatMap { (_, _, names) -> names.filter { criteria.inspector == null || it == criteria.inspector } }
            .groupingBy { it }.eachCount().toSortedMap()
        sections += ExportTable(
            listOf("Fiscalizador", "Total"),
            counts.map { (username, count) -> listOf(inspectorNames[username] ?: username, count.toString()) },
        )
        if (criteria.inspector != null && dated.isNotEmpty()) {
            sections += ExportTable(
                listOf("Fecha", "Lugar", "Folio", "Marca"),
                dated.sortedWith(compareBy({ it.second }, { it.first.documentId })).map { (record, date, _) ->
                    listOf(exportValue("eventDate", date), record.fields["lugar"].orEmpty(), record.folio, record.mark)
                },
                title = "Detalle por inspección",
            )
        }
    } else {
        val labelsById = mutableMapOf<Long, String>()
        val counts = mutableMapOf<Long, Int>()
        dated.forEach { (record, _, _) ->
            record.inspectedSpecies.forEach { (id, label) ->
                val previous = labelsById[id]
                if (previous == null || previous == "#$id" && label != previous) labelsById[id] = label
                counts[id] = counts.getOrDefault(id, 0) + 1
            }
        }
        val ranked = counts.entries.sortedWith(compareByDescending<Map.Entry<Long, Int>> { it.value }
            .thenBy { labelsById[it.key].orEmpty().lowercase(Locale.ROOT) }.thenBy { it.key })
        sections += ExportTable(listOf("Especie", "Total", "%"), ranked.map { (id, count) ->
            listOf(labelsById.getValue(id), count.toString(), String.format(Locale.forLanguageTag("es-CL"), "%.2f", count * 100.0 / dated.size))
        })
        bars += ranked.take(10).map { (id, count) -> labelsById.getValue(id) to count }
    }
    return TabularExport(type.code, type.title, filters, sections, dated.size, bars)
}
