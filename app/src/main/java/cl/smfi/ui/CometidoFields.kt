package cl.smfi.ui

import androidx.compose.foundation.layout.Column
import cl.smfi.data.export.exportValue
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.data.repository.cometidoOptions
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val viaticOptions = linkedMapOf("" to "Sin viático", "MEDIO_DIA" to "Medio día", "UN_DIA" to "Un día")
private val overtimeOptions = linkedMapOf("" to "Sin horas extra", "PORC_25" to "25 %", "PORC_50" to "50 %")

@Composable
internal fun CometidoFields(
    payload: JsonObject,
    onChange: (JsonObject) -> Unit,
    editable: Boolean = true,
    versioned: Boolean = false,
) {
    if (editable) {
        ReportChoice("Tipo de Cometido", payload.field("cometidoType"), cometidoOptions) {
            onChange(payload.withText("cometidoType", it))
        }
    } else {
        val type = payload.field("cometidoType")
        CometidoReadField("Tipo de Cometido", cometidoOptions[type] ?: type)
    }
    if (versioned || !editable) CometidoReadField("Fecha", exportValue("eventDate", payload.field("eventDate")))
    else ReportField("Fecha", payload.field("eventDate")) { onChange(payload.withText("eventDate", it)) }

    CometidoTextField("Hora inicio", "startTime", payload, editable, onChange)
    CometidoTextField("Hora término", "endTime", payload, editable, onChange)
    CometidoTextField("Actividades", "activities", payload, editable, onChange)

    Text("Participantes", style = MaterialTheme.typography.titleMedium)
    CometidoRows(
        payload.rows("participants"), "participante", editable,
        listOf("programInstitution" to "Programa o institución", "rut" to "RUT", "fullName" to "Nombre (opcional)"),
    ) { onChange(JsonObject(payload + ("participants" to JsonArray(it)))) }

    Text("Vehículos", style = MaterialTheme.typography.titleMedium)
    CometidoRows(
        payload.rows("vehicles"), "vehículo", editable,
        listOf("plate" to "Patente", "kmStart" to "Km inicio", "kmEnd" to "Km término", "observations" to "Observaciones del vehículo"),
    ) { onChange(JsonObject(payload + ("vehicles" to JsonArray(it)))) }

    val overtime = payload.field("overtimeType")
    val viatic = payload.field("viaticType")
    if (editable) {
        ReportChoice("Viático", viatic, viaticOptions) { onChange(payload.withText("viaticType", it)) }
        ReportChoice("Horas extra", overtime, overtimeOptions) { value ->
            val next = if (value.isEmpty()) JsonObject(payload - "overtimeQty") else payload
            onChange(next.withText("overtimeType", value))
        }
    } else {
        CometidoReadField("Viático", viaticOptions[viatic] ?: viatic)
        CometidoReadField("Horas extra", overtimeOptions[overtime] ?: overtime)
    }
    if (overtime.isNotBlank()) CometidoTextField("Cantidad de horas extra", "overtimeQty", payload, editable, onChange)

    CometidoTextField("Observaciones", "observations", payload, editable, onChange)
}

@Composable
private fun CometidoRows(
    rows: List<JsonObject>,
    name: String,
    editable: Boolean,
    fields: List<Pair<String, String>>,
    onChange: (List<JsonObject>) -> Unit,
) {
    rows.forEachIndexed { index, row ->
        Column(Modifier.padding(bottom = 8.dp)) {
            Text("${name.replaceFirstChar { it.uppercase() }} ${index + 1}", style = MaterialTheme.typography.labelLarge)
            fields.forEach { (key, label) ->
                CometidoTextField(label, key, row, editable) { updated ->
                    onChange(rows.mapIndexed { position, item -> if (position == index) updated else item })
                }
            }
            if (editable) TextButton(onClick = { onChange(rows.filterIndexed { position, _ -> position != index }) }) {
                Text("Quitar $name ${index + 1}")
            }
        }
    }
    if (editable) OutlinedButton(
        onClick = { onChange(rows + JsonObject(emptyMap())) },
        enabled = rows.size < 50,
    ) { Text("Agregar $name") }
}

@Composable
private fun CometidoTextField(label: String, key: String, data: JsonObject, editable: Boolean, onChange: (JsonObject) -> Unit) {
    val value = data.field(key)
    if (editable) ReportField(label, value) { onChange(data.withText(key, it)) }
    else CometidoReadField(label, value)
}

@Composable
private fun CometidoReadField(label: String, value: String) {
    if (value.isNotBlank()) DetailRow(label, value)
}

private fun JsonObject.withText(key: String, value: String) = JsonObject(this + (key to JsonPrimitive(value)))
