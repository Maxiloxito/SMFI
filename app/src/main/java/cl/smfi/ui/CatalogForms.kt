package cl.smfi.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cl.smfi.data.api.ClosureAreaResponse
import cl.smfi.data.repository.CatalogFilters
import cl.smfi.data.repository.CatalogKind
import cl.smfi.data.repository.CatalogRecord
import cl.smfi.data.repository.asWindow
import cl.smfi.data.repository.canonicalCatalogName
import cl.smfi.data.repository.catalogBinomialError
import cl.smfi.data.repository.catalogClosureStatuses
import cl.smfi.data.repository.catalogDateText
import cl.smfi.data.repository.catalogInstant
import cl.smfi.data.repository.catalogStatusLabel
import cl.smfi.data.repository.matchesQuick
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class CatalogEdit(
    val kind: CatalogKind,
    val base: CatalogRecord? = null,
    val commonName: String = "",
    val scientificName: String = "",
    val category: String = "",
    val family: String = "",
    val notes: String = "",
    val speciesId: Long? = null,
    val startsAt: String = "",
    val endsAt: String = "",
    val areaCodes: Set<String> = emptySet(),
) {
    val title: String get() = if (base == null) "Registrar ${kind.singular}" else "Editar ${kind.singular} #${base.id}"

    fun validationError(areas: Map<String, String>): String? = if (kind == CatalogKind.SPECIES) {
        when {
            commonName.isBlank() -> "El nombre común es obligatorio."
            canonicalCatalogName(commonName).length > 120 -> "El nombre común admite hasta 120 caracteres."
            canonicalCatalogName(scientificName).length > 160 -> "El nombre científico admite hasta 160 caracteres."
            category.isBlank() -> "Selecciona la categoría de conservación."
            notes.trim().length > 1000 -> "Las observaciones admiten hasta 1000 caracteres."
            else -> catalogBinomialError(scientificName)
        }
    } else {
        val start = catalogInstant(startsAt)
        val end = catalogInstant(endsAt, endOfDay = true)
        when {
            speciesId == null -> "Selecciona una especie del catálogo."
            start == null || end == null -> "Ingresa las fechas como DD/MM/AAAA, con hora opcional HH:MM."
            end < start -> "La fecha de término debe ser igual o posterior al inicio."
            areaCodes.isEmpty() -> "Selecciona al menos un área territorial."
            !areas.keys.containsAll(areaCodes) -> "Selecciona solo áreas del maestro territorial."
            notes.trim().length > 500 -> "El comentario admite hasta 500 caracteres."
            else -> null
        }
    }

    fun payload(): JsonObject = buildJsonObject {
        put("confirm", true)
        if (kind == CatalogKind.SPECIES) {
            put("commonName", canonicalCatalogName(commonName))
            put("scientificName", canonicalCatalogName(scientificName))
            put("conservationCategory", category)
            if (family.isNotBlank()) put("family", family)
            if (notes.isNotBlank()) put("notes", notes.trim())
        } else {
            put("speciesId", checkNotNull(speciesId))
            put("startsAt", checkNotNull(catalogInstant(startsAt)).toString())
            put("endsAt", checkNotNull(catalogInstant(endsAt, endOfDay = true)).toString())
            put("areaCodes", JsonArray(areaCodes.sorted().map(::JsonPrimitive)))
            if (notes.isNotBlank()) put("comment", notes.trim())
        }
    }

    fun summary(areas: Map<String, String>): List<String> {
        fun values(edit: CatalogEdit): Map<String, String> = if (kind == CatalogKind.SPECIES) {
            mapOf("Nombre común" to canonicalCatalogName(edit.commonName), "Nombre científico" to canonicalCatalogName(edit.scientificName),
                "Categoría" to edit.category, "Familia" to edit.family, "Observaciones" to edit.notes.trim())
        } else {
            mapOf("Especie" to edit.commonName.ifBlank { "ID ${edit.speciesId ?: "—"}" },
                "Inicio" to catalogDateText(edit.startsAt),
                "Término" to catalogDateText(edit.endsAt, endOfDay = true),
                "Áreas" to edit.areaCodes.sorted().joinToString(", ") { areas[it] ?: it },
                "Observaciones" to edit.notes.trim())
        }
        val after = values(this)
        val before = base?.let(::from)?.let(::values)
        if (before == null) return after.filterValues { it.isNotBlank() }.map { "${it.key} · ${it.value}" }
        return after.mapNotNull { (label, value) ->
            val original = before[label].orEmpty()
            if (original == value) null else "$label · ${original.ifBlank { "—" }} → ${value.ifBlank { "—" }}"
        }
    }

    companion object {
        fun from(record: CatalogRecord): CatalogEdit {
            val pending = record.pending
            val window = pending?.asWindow(record.window?.areas.orEmpty()) ?: record.window
            return CatalogEdit(
                record.kind, record, record.commonName, record.scientificName, record.category, record.family,
                if (pending == null) record.notes else pending.comment.orEmpty(), record.speciesId,
                catalogDateText(window?.startsAt.orEmpty()), catalogDateText(window?.endsAt.orEmpty(), endOfDay = true),
                window?.areas?.map(ClosureAreaResponse::code)?.toSet().orEmpty(),
            )
        }
    }
}

internal val currentCatalogCategories = listOf(
    "Extinta", "Extinta en Estado Silvestre", "En Peligro Crítico", "En Peligro", "Vulnerable",
    "Casi Amenazada", "Preocupación Menor", "Datos Insuficientes", "No Evaluada",
)
internal val currentCatalogFamilies = listOf(
    "Atherinopsidae", "Cancridae", "Carangidae", "Centrolophidae", "Clupeidae", "Coryphaenidae", "Engraulidae",
    "Gadidae", "Haemulidae", "Haliotidae", "Loliginidae", "Merlucciidae", "Mugilidae", "Ophidiidae",
    "Paralichthyidae", "Pectinidae", "Percichthyidae", "Salmonidae", "Sciaenidae", "Scombridae", "Serranidae",
)

@Composable
internal fun CatalogFilterFields(
    kind: CatalogKind,
    filters: CatalogFilters,
    categories: List<String>,
    families: List<String>,
    areas: Map<String, String>,
    species: List<CatalogRecord>,
    onChange: (CatalogFilters) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FieldSectionTitle("Filtros de ${kind.title.lowercase()}")
        if (kind == CatalogKind.SPECIES) {
            ReportField("Nombre común", filters.commonName) { onChange(filters.copy(commonName = it)) }
            ReportField("Nombre científico", filters.scientificName) { onChange(filters.copy(scientificName = it)) }
            ReportChoice("Categoría", filters.category, catalogOptions(categories, "Todas")) { onChange(filters.copy(category = it)) }
            ReportChoice("Familia", filters.family, catalogOptions(families, "Todas")) { onChange(filters.copy(family = it)) }
            CatalogCheck("Incluir especies archivadas", filters.includeArchived) { onChange(filters.copy(includeArchived = it)) }
        } else {
            CatalogSpeciesInput(filters.speciesText, filters.speciesId, species,
                onText = { onChange(filters.copy(speciesText = it, speciesId = null)) },
                onPick = { onChange(filters.copy(speciesText = it.commonName, speciesId = it.id)) })
            ReportField("Desde (DD/MM/AAAA)", filters.from) { onChange(filters.copy(from = it)) }
            ReportField("Hasta (DD/MM/AAAA)", filters.to) { onChange(filters.copy(to = it)) }
            CatalogAreaPicker(filters.areaCodes, areas) { onChange(filters.copy(areaCodes = it)) }
            CatalogCheck("Mostrar todas las activas", filters.allActive) {
                onChange(filters.copy(allActive = it, status = if (it) "" else filters.status))
            }
        }
        ReportChoice("Estado de veda", filters.effectiveStatus(), mapOf("" to "Todos") +
            catalogClosureStatuses.associateWith(::catalogStatusLabel)) {
            onChange(filters.copy(status = it, allActive = false))
        }
        ReportChoice("Ordenar por", filters.effectiveSort(kind), kind.sorts) { onChange(filters.copy(sort = it)) }
        ReportChoice("Dirección", if (filters.descending) "desc" else "asc",
            mapOf("asc" to "Ascendente", "desc" to "Descendente")) { onChange(filters.copy(descending = it == "desc")) }
    }
}

@Composable
internal fun CatalogEditFields(
    edit: CatalogEdit,
    categories: List<String>,
    families: List<String>,
    areas: Map<String, String>,
    species: List<CatalogRecord>,
    onChange: (CatalogEdit) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FieldSectionTitle(if (edit.kind == CatalogKind.SPECIES) "Datos de la especie" else "Datos de la veda")
        if (edit.kind == CatalogKind.SPECIES) {
            ReportField("Nombre común", edit.commonName) { onChange(edit.copy(commonName = it)) }
            ReportField("Nombre científico (Género especie)", edit.scientificName) { onChange(edit.copy(scientificName = it)) }
            ReportChoice("Categoría de conservación", edit.category, catalogOptions(categories)) { onChange(edit.copy(category = it)) }
            ReportChoice("Familia", edit.family, catalogOptions(families, "Sin familia")) { onChange(edit.copy(family = it)) }
        } else {
            if (edit.base == null) {
                CatalogSpeciesInput(edit.commonName, edit.speciesId, species.filterNot { it.archived },
                    onText = { onChange(edit.copy(commonName = it, speciesId = null)) },
                    onPick = { onChange(edit.copy(commonName = it.commonName, scientificName = it.scientificName, speciesId = it.id)) })
            } else Text("${edit.commonName} · ${edit.scientificName}")
            ReportField("Inicio (DD/MM/AAAA)", edit.startsAt) { onChange(edit.copy(startsAt = it)) }
            ReportField("Término (DD/MM/AAAA)", edit.endsAt) { onChange(edit.copy(endsAt = it)) }
            CatalogAreaPicker(edit.areaCodes, areas) { onChange(edit.copy(areaCodes = it)) }
        }
        ReportField("Observaciones", edit.notes) { onChange(edit.copy(notes = it)) }
    }
}

@Composable
private fun CatalogSpeciesInput(
    text: String,
    selected: Long?,
    species: List<CatalogRecord>,
    onText: (String) -> Unit,
    onPick: (CatalogRecord) -> Unit,
) {
    ReportField("Especie (nombre común o científico)", text, onText)
    if (selected == null) {
        val suggested = species.asSequence().filter { it.matchesQuick(text) }.take(6).toList()
        suggested.forEach {
            TextButton(onClick = { onPick(it) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("${it.commonName} · ${it.scientificName}")
            }
        }
    }
}

@Composable
private fun CatalogAreaPicker(selected: Set<String>, areas: Map<String, String>, onChange: (Set<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(
        onClick = { open = true }, enabled = areas.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
    ) {
        Text(when {
            selected.isNotEmpty() -> selected.joinToString(", ") { areas[it] ?: it }
            areas.isEmpty() -> "Maestro territorial sin datos"
            else -> "Seleccionar áreas"
        })
    }
    if (!open) return
    var query by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = { open = false }, title = { Text("Áreas territoriales") },
        text = {
            Column {
                ReportField("Buscar área", query) { query = it }
                Column(Modifier.heightIn(max = 330.dp).verticalScroll(rememberScrollState())) {
                    areas.filter { (code, name) -> name.contains(query, true) || code.contains(query, true) }.forEach { (code, name) ->
                        CatalogCheck("$name · $code", code in selected) { add ->
                            onChange(if (add) selected + code else selected - code)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Listo") } },
    )
}

@Composable
internal fun CatalogCheck(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(label)
    }
}

private fun catalogOptions(values: List<String>, blank: String? = null): Map<String, String> =
    (blank?.let { mapOf("" to it) } ?: emptyMap()) + values.associateWith { it }
