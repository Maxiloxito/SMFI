package cl.smfi.ui

import cl.smfi.data.export.exportValue
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.data.repository.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun CitationFields(
    data: JsonObject, editable: Boolean, issued: Boolean, inspections: Map<String, String>,
    suggestions: Map<String, JsonObject>, onChange: (JsonObject) -> Unit,
) {
    val draft = editable && !issued
    if (draft && data.field("inspectionId").isBlank()) {
        ReportChoice("Inspección de origen", data.field("inspectionId"), inspections) { onChange(data.withField("inspectionId", it)) }
    } else data.field("inspectionId").takeIf(String::isNotBlank)?.let { Text("Inspección de origen · ${inspections[it] ?: it}") }

    if (draft && suggestions.isNotEmpty()) {
        ReportChoice("Infractor de una citación anterior", "", suggestions.mapValues { it.value.field("name") }) { selected ->
            suggestions[selected]?.let { onChange(JsonObject(data + ("offender" to it))) }
        }
    }
    CitationPerson(data, "offender", "del infractor", editable, onChange, if (draft) suggestions else emptyMap())
    val representative = data["representative"] is JsonObject
    if (representative) CitationPerson(data, "representative", "del representante", draft, onChange)
    if (draft) TextButton(onClick = { onChange(JsonObject(if (representative) data - "representative"
        else data + ("representative" to JsonObject(emptyMap())))) }) {
        Text(if (representative) "Quitar representante" else "Añadir representante")
    }

    CitationProperties(data, listOf("court" to "Juzgado", "issuedDate" to "Fecha de emisión", "officerName" to "Nombre del funcionario denunciante"), draft, onChange)
    CitationProperties(data, listOf("hearingDate" to "Fecha de comparecencia", "hearingTime" to "Hora de comparecencia",
        "eventDate" to "Fecha de infracción", "eventTime" to "Hora de infracción", "place" to "Lugar de infracción",
        "latitude" to "Latitud", "longitude" to "Longitud", "description" to "Descripción de la infracción"), editable, onChange)
    if (editable) PlaceLocation(data.field("latitude"), data.field("longitude"), editable = true) { latitude, longitude ->
        onChange(data.withField("latitude", coordinate(latitude)).withField("longitude", coordinate(longitude)))
    }
    CitationChoice(data, "law", "Normativa", citationLaws, editable, onChange)
    CitationProperties(data, listOf("article" to "Artículo", "literal" to "Literal"), editable, onChange)
    CitationChoice(data, "notificationMethod", "Forma de notificación", citationNotificationMethods, draft, onChange)
    CitationChoice(data, "via", "A través de", citationNotificationRecipients, draft, onChange)
    if (issued && editable) CitationChoice(data, "status", "Estado de la citación", citationActiveStates, true, onChange)
    CitationCheck("Enviar también al infractor", data, "sendOffender", draft, onChange)

    val seizure = data["seizure"] as? JsonObject
    if (seizure != null) {
        HorizontalDivider()
        Text("Incautación")
        CitationProperties(seizure, listOf("items" to "Bienes incautados", "quantity" to "Cantidad incautada",
            "weightKg" to "Peso incautado en kg", "condition" to "Estado de los bienes", "seals" to "Sellos",
            "place" to "Lugar de incautación", "storage" to "Lugar de guarda", "date" to "Fecha de incautación",
            "time" to "Hora de incautación"), draft) { onChange(JsonObject(data + ("seizure" to it))) }
    }
    if (draft) TextButton(onClick = { onChange(JsonObject(if (seizure != null) data - "seizure"
        else data + ("seizure" to JsonObject(emptyMap())))) }) { Text(if (seizure != null) "Quitar incautación" else "Añadir incautación") }

    CitationParticipants(data, "witnesses", "testigo", listOf("name" to "Nombre", "rut" to "RUT", "institution" to "Institución"), draft, onChange)
    CitationParticipants(data, "vehicles", "vehículo", listOf("owner" to "Dueño", "address" to "Domicilio",
        "plate" to "Patente", "engineNumber" to "Número de motor", "model" to "Modelo"), draft, onChange)
}

@Composable
private fun CitationPerson(data: JsonObject, key: String, who: String, editable: Boolean, onChange: (JsonObject) -> Unit,
                           known: Map<String, JsonObject> = emptyMap()) {
    val person = data.citationObject(key)
    CitationProperties(person, listOf("name" to "Nombre $who", "rut" to "RUT $who",
        "address" to "Domicilio $who", "phone" to "Teléfono $who", "email" to "Correo $who"), editable) {
        onChange(JsonObject(data + (key to citationKnownOffender(person, it, known))))
    }
}

@Composable
private fun CitationProperties(data: JsonObject, fields: List<Pair<String, String>>, editable: Boolean, onChange: (JsonObject) -> Unit) {
    fields.forEach { (key, label) ->
        if (editable) ReportField(label, data.field(key)) { onChange(data.withField(key, it)) }
        else data.field(key).takeIf(String::isNotBlank)?.let { DetailRow(label, exportValue(key, it)) }
    }
}

@Composable
private fun CitationChoice(data: JsonObject, key: String, label: String, choices: Map<String, String>, editable: Boolean, onChange: (JsonObject) -> Unit) {
    if (editable) ReportChoice(label, data.field(key), choices) { onChange(data.withField(key, it)) }
    else choices[data.field(key)]?.takeIf(String::isNotBlank)?.let { DetailRow(label, it) }
}

@Composable
private fun CitationCheck(label: String, data: JsonObject, key: String, editable: Boolean, onChange: (JsonObject) -> Unit) {
    val checked = data.field(key) == "true"
    if (editable || checked) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, { onChange(JsonObject(data + (key to JsonPrimitive(it)))) }, enabled = editable)
        Text(label)
    }
}

@Composable
private fun CitationParticipants(data: JsonObject, key: String, name: String, fields: List<Pair<String, String>>,
                                 editable: Boolean, onChange: (JsonObject) -> Unit) {
    val group = data.rows(key)
    fun update(rows: List<JsonObject>) = onChange(JsonObject(data + (key to JsonArray(rows))))
    group.forEachIndexed { index, row ->
        val label = "$name ${index + 1}"
        fun change(value: JsonObject) = update(group.toMutableList().apply { set(index, value) })
        HorizontalDivider()
        Text(label.replaceFirstChar(Char::uppercase))
        CitationProperties(row, fields.map { it.first to "${it.second} del $label" }, editable, ::change)
        val refused = row.field("refused") == "true"
        ReportSignature("Firma del $label", row.field("signature"), editable && !refused) { change(row.withField("signature", it)) }
        CitationCheck("Negativa a firmar", row, "refused", editable && row.field("signature").isBlank(), ::change)
        if (editable) TextButton(onClick = { update(group.filterIndexed { i, _ -> i != index }) }) { Text("Quitar $label") }
    }
    if (editable && group.size < 20) TextButton(onClick = { update(group + JsonObject(emptyMap())) }) { Text("Añadir $name") }
}
