package cl.smfi.ui

import cl.smfi.data.export.exportValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import cl.smfi.data.api.field
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.api.rows
import cl.smfi.data.repository.activationOptions
import cl.smfi.data.repository.landingCalculatesTotal
import cl.smfi.data.repository.landingTotal
import cl.smfi.data.repository.operationOptions
import cl.smfi.data.repository.vesselOptions
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun LandingFields(
    data: JsonObject,
    editable: Boolean,
    correctionsOnly: Boolean,
    species: Map<String, String>,
    areas: Map<String, String>,
    savedSites: List<JsonObject>,
    speciesRows: List<CatalogSpeciesEntity>,
    change: (JsonObject) -> Unit,
) {
    val fullEdit = editable && !correctionsOnly
    ReportChoiceOrValue("Tipo de embarcación", data.field("vesselType"), vesselOptions, fullEdit) { change(data.withField("vesselType", it)) }
    LandingInputs(data, fullEdit, listOf("eventDate" to "Fecha", "entryTime" to "Hora ingreso", "exitTime" to "Hora salida"), change)
    Text("Identificación de la operación", style = MaterialTheme.typography.titleMedium)
    LandingInputs(data, fullEdit, listOf(
        "vesselName" to "Embarcación o nave", "registrationNumber" to "Número de registro (si aplica)",
        "representativeName" to "Armador o representante",
    ), change)
    LandingInputs(data, fullEdit, listOf("landingPlace" to "Lugar de desembarque"), change)
    val sites = savedSites.map { it.field("landingPlace") }.filter(String::isNotBlank).distinct().sorted()
    if (fullEdit && sites.isNotEmpty()) ReportChoice("Lugares registrados", data.field("landingPlace"), sites.associateWith { it }) { site ->
        val matches = savedSites.filter { it.field("landingPlace") == site }
        val area = matches.map { it.field("areaCode") }.filter(String::isNotBlank).distinct().singleOrNull()
        val plant = matches.map { it.field("plant") }.filter(String::isNotBlank).distinct().singleOrNull()
        var selected = data.withField("landingPlace", site)
        if (area != null) selected = selected.withField("areaCode", area)
        if (plant != null) selected = selected.withField("plant", plant)
        change(selected)
    }
    PlaceLocation(data.field("latitude"), data.field("longitude"), fullEdit) { latitude, longitude ->
        change(data.withField("latitude", coordinate(latitude)).withField("longitude", coordinate(longitude)))
    }
    ReportChoiceOrValue("Área del catálogo territorial", data.field("areaCode"), mapOf("" to "Sin área") + areas, fullEdit) {
        change(data.withField("areaCode", it))
    }
    ReportChoiceOrValue("Tipo de operación", data.field("operationType"), operationOptions, fullEdit) { change(data.withField("operationType", it)) }
    ReportChoiceOrValue("Activación", data.field("activationType"), activationOptions, fullEdit) { selection ->
        val next = if (selection.isBlank()) JsonObject(data - listOf("activationNumber", "activationDate", "activationTime")) else data
        change(next.withField("activationType", selection))
    }
    if (data.field("activationType").isNotBlank()) {
        LandingInputs(data, fullEdit, listOf(
            "activationNumber" to "Número de activación", "activationDate" to "Fecha de activación", "activationTime" to "Hora de activación",
        ), change)
    }
    LandingRows(data, "announcedResources", "Recursos anunciados", "recurso", "Especie anunciada", species, speciesRows, fullEdit,
        listOf("tons" to "Toneladas anunciadas"), change)
    Text("Información de descarga", style = MaterialTheme.typography.titleMedium)
    LandingInputs(data, fullEdit, listOf(
        "unloadingStartDate" to "Fecha inicio de descarga", "unloadingStartTime" to "Hora inicio de descarga",
        "unloadingEndDate" to "Fecha término de descarga", "unloadingEndTime" to "Hora término de descarga",
        "curNumber" to "Número CUR", "plant" to "Planta", "totalUnloaded" to "Total descargado (t)",
    ), change)
    val plants = savedSites.filter { it.field("landingPlace") == data.field("landingPlace") }
        .map { it.field("plant") }.filter(String::isNotBlank).distinct().sorted()
    if (fullEdit && plants.isNotEmpty()) ReportChoice("Plantas registradas en este lugar", data.field("plant"), plants.associateWith { it }) {
        change(data.withField("plant", it))
    }
    LandingRows(data, "summary", "Resumen del desembarque", "especie", "Especie del resumen", species, speciesRows, fullEdit, listOf(
        "samples" to "Muestras", "boxes" to "Cajas", "average" to "Promedio o porcentaje",
        "subtotal" to "Subtotal", "factor" to "Factor",
    ), change)
    LandingInputs(data, fullEdit, listOf("colleague" to "Fiscalizador acompañante (opcional)"), change)
    LandingInputs(data, editable, listOf("observations" to "Observaciones"), change)
}

@Composable
private fun LandingRows(data: JsonObject, key: String, title: String, noun: String, speciesLabel: String,
                        species: Map<String, String>, speciesRows: List<CatalogSpeciesEntity>, editable: Boolean,
                        fields: List<Pair<String, String>>, onChange: (JsonObject) -> Unit) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    val rows = data.rows(key)
    fun update(items: List<JsonObject>) = onChange(JsonObject(data + (key to JsonArray(items))))
    rows.forEachIndexed { index, row ->
        Text("${noun.replaceFirstChar { it.uppercase() }} ${index + 1}", style = MaterialTheme.typography.labelLarge)
        val change: (JsonObject) -> Unit = { next ->
            update(rows.mapIndexed { i, current -> if (i == index) next else current })
        }
        SpeciesField(speciesLabel, row.field("speciesId"), speciesRows, editable, species[row.field("speciesId")].orEmpty()) {
            change(row.withField("speciesId", it))
        }
        LandingInputs(row, editable, fields, change)
        if (key == "summary") {
            val automatic = landingCalculatesTotal(row)
            if (editable) ReportChoice("Cálculo del total capturado", automatic.toString(), totalModes) { mode ->
                if (mode.toBoolean() != automatic) {
                    change(JsonObject((row - "totalCaught") + ("calculateTotal" to JsonPrimitive(mode.toBoolean()))))
                }
            }
            if (automatic) {
                val total = landingTotal(row)?.toBigDecimal()?.stripTrailingZeros()?.toPlainString()
                Text(total?.let { "Total capturado · $it t" } ?: "El total se calcula con el subtotal y el factor.")
                LocalReportError.current.firstOrNull { it.field == "Total capturado" }?.let { InspectionMessage(it.message, error = true) }
            } else LandingInputs(row, editable, listOf("totalCaught" to "Total capturado"), change)
        }
        if (editable) TextButton(onClick = { update(rows.filterIndexed { i, _ -> i != index }) }) { Text("Quitar $noun ${index + 1}") }
    }
    if (editable) OutlinedButton(onClick = {
        val row = if (key == "summary") mapOf("calculateTotal" to JsonPrimitive(false)) else emptyMap()
        update(rows + JsonObject(row))
    }, enabled = rows.size < 50) { Text("Agregar $noun") }
}

private val totalModes = linkedMapOf("false" to "Manual", "true" to "Subtotal × factor")

@Composable
private fun LandingInputs(data: JsonObject, editable: Boolean, fields: List<Pair<String, String>>, change: (JsonObject) -> Unit) {
    for ((key, label) in fields) {
        val raw = data.field(key)
        if (editable) ReportField(label, raw) { change(data.withField(key, it)) }
        else if (raw.isNotBlank()) DetailRow(label, exportValue(key, raw))
    }
}

@Composable
private fun ReportChoiceOrValue(label: String, value: String, options: Map<String, String>, editable: Boolean, change: (String) -> Unit) {
    if (editable) ReportChoice(label, value, options, change)
    else if (value.isNotBlank()) DetailRow(label, options[value] ?: value)
}

internal fun JsonObject.withField(key: String, value: String) = JsonObject(this + (key to JsonPrimitive(value)))
