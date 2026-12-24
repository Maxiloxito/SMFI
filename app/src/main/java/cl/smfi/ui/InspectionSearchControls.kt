package cl.smfi.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.export.ExportTable
import cl.smfi.data.export.TabularExport
import cl.smfi.data.export.exportValue
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.InspectionInboxItem

private val sorts = linkedMapOf(
    "lastModified" to "Última modificación", "createdAt" to "Fecha de creación", "eventDate" to "Fecha del hecho",
    "status" to "Estado", "lugar" to "Lugar", "documentType" to "Tipo de documento",
)
private val types = listOf("INSPECCION", "CONTROL_DESEMBARQUE", "COMPROBANTE", "COMETIDO", "CAPTURA")
private val statuses = listOf("BORRADOR", "EN_CURSO", "LISTO_PARA_SINCRONIZAR", "SINCRONIZADO", "ANULADO", "ARCHIVADO")

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InspectionSearchControls(
    filters: InspectionFilters,
    species: List<CatalogSpeciesEntity>,
    apply: (InspectionFilters) -> Unit,
    export: (() -> Unit)? = null,
) {
    var q by remember(filters) { mutableStateOf(filters.q.orEmpty()) }
    var panel by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val search = {
        focus.clearFocus()
        apply(filters.copy(q = q))
    }
    FieldPanel {
        OutlinedTextField(
            value = q,
            onValueChange = { q = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Buscar fiscalizaciones") },
            supportingText = { Text("Por folio, ID, lugar u observaciones") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search() }),
        )
        Button(
            onClick = search,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("Buscar") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { panel = "Filtros" },
                modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Filtros") }
            OutlinedButton(
                onClick = { panel = "Ordenar" },
                modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Ordenar") }
            if (export != null) OutlinedButton(
                onClick = export,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Exportar lista") }
        }
        Text("${sorts.getValue(filters.sort)} · ${if (filters.direction == "desc") "Descendente" else "Ascendente"}",
            style = MaterialTheme.typography.bodyMedium)
        if (filters != InspectionFilters()) TextButton(
            onClick = {
                q = ""
                apply(InspectionFilters())
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("Limpiar filtros") }
    }

    panel?.let { title ->
        var input by remember(title) { mutableStateOf(filters.copy(q = q)) }
        AlertDialog(
            onDismissRequest = { panel = null },
            title = { Text(title) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 450.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (title == "Ordenar") {
                        SearchChoice("Criterio", input.sort, sorts, "Última modificación") {
                            input = input.copy(sort = it ?: "lastModified")
                        }
                        SearchChoice("Dirección", input.direction, mapOf("desc" to "Descendente", "asc" to "Ascendente"), "Descendente") {
                            input = input.copy(direction = it ?: "desc")
                        }
                    } else {
                        SearchChoice("Tipo", input.documentType, types.associateWith(::inspectionType), "Todos") {
                            input = input.copy(documentType = it)
                        }
                        SearchChoice("Estado", input.status, statuses.associateWith(::inspectionStatus), "Todos") {
                            input = input.copy(status = it)
                        }
                        SearchField("Fecha desde (DD/MM/AAAA)", input.from.orEmpty()) { input = input.copy(from = it) }
                        SearchField("Fecha hasta (DD/MM/AAAA)", input.to.orEmpty()) { input = input.copy(to = it) }
                        SearchField("Lugar / puerto / oficina", input.lugar.orEmpty()) { input = input.copy(lugar = it) }
                        SearchField("Unidad / embarcación / titular", input.unit.orEmpty()) { input = input.copy(unit = it) }
                        SearchChoice("Especie", input.speciesId?.toString(), species.associate { it.id.toString() to it.commonName }, "Todas") {
                            input = input.copy(speciesId = it?.toLongOrNull())
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { apply(input); panel = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Aplicar") }
            },
            dismissButton = {
                TextButton(onClick = { panel = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancelar") }
            },
        )
    }
}

@Composable
private fun SearchField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        label = { Text(label) }, singleLine = true)
}

@Composable
private fun SearchChoice(label: String, value: String?, choices: Map<String, String>, default: String, onChange: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { open = true },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) {
            Text("$label · ${choices[value] ?: value ?: default}")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (default == "Todos" || default == "Todas") {
                DropdownMenuItem(text = { Text(default) }, onClick = { onChange(null); open = false })
            }
            choices.forEach { (key, title) ->
                DropdownMenuItem(text = { Text(title) }, onClick = { onChange(key); open = false })
            }
        }
    }
}

internal fun inboxExport(filters: InspectionFilters, rows: List<InspectionInboxItem>, species: Map<Long, String>): TabularExport {
    val criteria = buildMap {
        filters.q?.let { put("Búsqueda", it) }
        filters.documentType?.let { put("Tipo", inspectionType(it)) }
        filters.status?.let { put("Estado", inspectionStatus(it)) }
        filters.from?.let { put("Desde", exportValue("eventDate", it)) }
        filters.to?.let { put("Hasta", exportValue("eventDate", it)) }
        filters.lugar?.let { put("Lugar", it) }
        filters.unit?.let { put("Unidad", it) }
        filters.speciesId?.let { put("Especie", species[it] ?: "#$it") }
        put("Orden", "${sorts.getValue(filters.sort)} · ${if (filters.direction == "desc") "Descendente" else "Ascendente"}")
    }
    val columns = listOf("Tipo", "Folio", "Estado", "Lugar", "Unidad", "Fecha del hecho", "Creado", "Últ. mod.", "Origen")
    val table = rows.map {
        listOf(inspectionType(it.documentType), it.folio, inspectionStatus(it.status), it.lugar, it.unit,
            exportValue("eventDate", it.eventDate), exportValue("createdAt", it.createdAt), exportValue("updatedAt", it.updatedAt),
            if (it.local) "En este equipo" else "Servidor")
    }
    return TabularExport("BANDEJA", "Mis fiscalizaciones", criteria, listOf(ExportTable(columns, table)), rows.size)
}
