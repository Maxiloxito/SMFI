package cl.smfi.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cl.smfi.SmfiApplication
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.data.export.*
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.repository.registrationKey
import cl.smfi.data.repository.vesselNameKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.math.BigDecimal

private data class CaptureCriteria(val vessel: String, val label: String, val from: String, val to: String, val species: String, val place: String) {
    fun labels() = linkedMapOf("Embarcación" to label, "Desde" to from, "Hasta" to to, "Especie" to species, "Lugar" to place)
        .filterValues(String::isNotBlank)

    fun matches(row: JsonObject) = (from.isBlank() || row.field("date") >= from) && (to.isBlank() || row.field("date") <= to) &&
        (row.field("speciesName").contains(species, true) || row.field("scientificName").contains(species, true)) &&
        row.field("place").contains(place, true)
}

@Composable
internal fun CaptureHistoryScreen(session: LocalSession, online: Boolean, onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as SmfiApplication
    val repository = app.container.fieldReports
    val sync by app.container.syncRepository.syncState.collectAsState()
    val scope = rememberCoroutineScope()
    val exporter = remember(app) { ExportRepository(app) }
    var vessels by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var vessel by remember { mutableStateOf("") }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var species by remember { mutableStateOf("") }
    var place by remember { mutableStateOf("") }
    var query by remember { mutableStateOf<CaptureCriteria?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var partial by remember { mutableStateOf(!online) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var file by remember { mutableStateOf<ExportDownload?>(null) }
    var event by remember { mutableStateOf<JsonObject?>(null) }
    var originOpen by remember { mutableStateOf(false) }
    var origin by remember { mutableStateOf<JsonObject?>(null) }
    var captureId by remember { mutableStateOf<String?>(null) }
    var showFilters by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(session.userId, online, sync is SyncRepository.SyncState.Completed) {
        vessels = try { repository.captureVessels(session, online) } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            repository.captureVessels(session, false)
        }
    }
    LaunchedEffect(query, generation, online, sync is SyncRepository.SyncState.Completed) {
        val criteria = query ?: return@LaunchedEffect
        busy = true
        file = null
        try {
            val results = try { repository.captureHistory(session, criteria.vessel, online) } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                repository.captureHistory(session, criteria.vessel, false)
            }
            partial = results.second
            rows = results.first.filter(criteria::matches)
            repository.auditQuery(session, "CAPTURE_HISTORY", buildJsonObject {
                put("filters", Json.encodeToJsonElement(kotlinx.serialization.serializer<Map<String, String>>(), criteria.labels()))
                put("total", rows.size)
                put("partial", partial)
                put("totals", JsonArray(captureTotals(rows).map { JsonArray(it.map(::JsonPrimitive)) }))
            })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "No se pudo consultar el historial de capturas."
        } finally {
            busy = false
        }
    }
    LaunchedEffect(originOpen, event, online) {
        val selected = event?.takeIf { originOpen } ?: return@LaunchedEffect
        val type = selected.field("sourceType")
        val id = selected.field("documentId")
        origin = try { repository.captureOrigin(session, type, id, online) } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            repository.captureOrigin(session, type, id, false)
        }
    }

    fun export(format: ExportFormat, selected: JsonObject? = null) {
        val criteria = query ?: return
        scope.launch {
            file = null
            try {
                val entries = selected?.let(::listOf) ?: rows.filterNot(::draftCapture)
                file = exporter.exportTable(session, captureTable(criteria, entries), format, partial)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "No se pudo generar el archivo."
            }
        }
    }
    val selectedCapture = captureId
    if (selectedCapture != null) {
        key(selectedCapture) { FieldReportScreen(session, online, FIELD_CAPTURE, selectedCapture) { captureId = null } }
        return
    }
    val selectedEvent = event
    if (selectedEvent != null) {
        fun back() {
            if (originOpen) { originOpen = false; origin = null }
            else { event = null; file = null }
        }
        BackHandler { back() }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ModuleHeader(if (originOpen) inspectionType(selectedEvent.field("sourceType")) else "Detalle de captura", ::back)
            if (originOpen) {
                val record = origin
                FieldPanel {
                    FieldSectionTitle(selectedEvent.field("folio"))
                    if (selectedEvent.field("folioStatus") == "PROVISIONAL") Text("Folio provisional")
                    if (record == null) Text("El detalle del documento de origen no está disponible en este dispositivo.")
                    else listOf("date" to "Fecha", "time" to "Hora", "status" to "Estado", "place" to "Lugar",
                        "unit" to "Unidad fiscalizada", "registration" to "Matrícula", "method" to "Arte de pesca", "totalKg" to "Desembarque (kg)")
                        .forEach { (key, label) -> record.field(key).takeIf(String::isNotBlank)?.let { Text("$label · $it") } }
                    (record?.get("species") as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { values ->
                        Text("Especies · " + values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString())
                    }
                }
            } else {
                FieldPanel {
                    CaptureHistoryRow(selectedEvent)
                    selectedEvent.field("observations").takeIf(String::isNotBlank)?.let { Text("Observaciones · $it") }
                    if (partial) InspectionMessage("Vista parcial. Se muestran los datos guardados en este dispositivo.")
                }
                if (selectedEvent.field("documentId").isNotBlank()) Button(
                    onClick = { originOpen = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.small,
                ) { Text("Ver documento de origen") }
                selectedEvent.field("captureId").takeIf(String::isNotBlank)?.let { id ->
                    OutlinedButton(
                        onClick = { captureId = id },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                    ) { Text("Ver captura y evidencias") }
                }
                if (!draftCapture(selectedEvent)) CaptureExportButtons { export(it, selectedEvent) }
                error?.let { InspectionMessage(it, error = true) }
                file?.let { ExportDownloadSummary(it) { message -> error = message } }
            }
        }
        return
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FieldScreenHeader("Historial de capturas", onBack)
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                FieldPanel {
                    FieldSectionTitle("Buscar por embarcación")
                    ReportField("Matrícula o nombre", vessel) { vessel = it }
                    if (vessels.isNotEmpty()) {
                        val suggestions = vessels.filter { vessel.isBlank() || it.field("name").contains(vessel, true) ||
                            registrationKey(it.field("registration")).contains(registrationKey(vessel)) }.take(50)
                        ReportChoice("Embarcación", vessel, suggestions.associate {
                            it.field("name") + it.field("registration").takeIf(String::isNotBlank)?.let { reg -> " · $reg" }.orEmpty() to
                                (it.field("name") + it.field("registration").takeIf(String::isNotBlank)?.let { reg -> " · $reg" }.orEmpty())
                        }) { vessel = it }
                    }
                    OutlinedButton(
                        onClick = { showFilters = !showFilters },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        val hasFilters = listOf(from, to, species, place).any { it.isNotBlank() }
                        Text(when {
                            showFilters -> "Ocultar filtros"
                            hasFilters -> "Mostrar filtros activos"
                            else -> "Más filtros"
                        })
                    }
                    if (showFilters) {
                        ReportField("Desde (DD/MM/AAAA)", from) { from = it }
                        ReportField("Hasta (DD/MM/AAAA)", to) { to = it }
                        ReportField("Especie", species) { species = it }
                        ReportField("Ubicación", place) { place = it }
                    }
                    Button(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        shape = MaterialTheme.shapes.small,
                        onClick = {
                            error = null
                            val match = vessels.singleOrNull {
                                val input = vessel.trim()
                                input == it.field("key") || input.equals("${it.field("name")} · ${it.field("registration")}", true) ||
                                    input.isNotEmpty() && (vesselNameKey(input) == vesselNameKey(it.field("name")) ||
                                    registrationKey(input) == registrationKey(it.field("registration")))
                            }
                            val dates = runCatching { InspectionFilters(from = from, to = to).normalized() }.getOrNull()
                            if (match == null) error = "Selecciona una embarcación del registro por nombre o matrícula."
                            else if (dates == null) {
                                showFilters = true
                                error = "Revisa el rango de fechas."
                            } else {
                                query = CaptureCriteria(match.field("key"), match.field("name"), dates.from.orEmpty(), dates.to.orEmpty(),
                                    species.trim(), place.trim())
                                generation++
                            }
                        },
                    ) { Text(if (busy) "Consultando historial…" else "Consultar historial") }
                    error?.let { InspectionMessage(it, error = true) }
                }
            }
            if (query != null) item {
                FieldPanel {
                    FieldSectionTitle("Resultados de la consulta")
                    val criteria = checkNotNull(query)
                    criteria.labels().forEach { (label, value) -> Text("$label · $value") }
                    if (partial) InspectionMessage("Vista parcial. Se muestran los datos guardados en este dispositivo.")
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else {
                        if (rows.isEmpty() && error == null) Text("No se encontraron capturas con estos filtros.")
                        else Text(
                            (if (rows.size == 1) "1 evento" else "${rows.size} eventos") +
                                rows.count(::draftCapture).takeIf { it > 0 }?.let { " · $it sin finalizar" }.orEmpty(),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        captureTotals(rows).forEach { total ->
                            Text("${total[0]} · ${total[1]} unidades · ${total[2]} kg")
                            if (total[3].isNotEmpty()) InspectionMessage(total[3])
                        }
                        CaptureExportButtons { export(it) }
                        file?.let { ExportDownloadSummary(it) { message -> error = message } }
                    }
                }
            }
            items(rows, key = { it.field("documentId") + "/" + it.field("speciesId") + "/" + it.field("captureId") }) { row ->
                OutlinedCard(
                    onClick = { event = row; file = null },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CaptureHistoryRow(row)
                        Text("Ver detalle", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptureHistoryRow(row: JsonObject) {
    Text(row.field("speciesName").ifBlank { "Especie sin indicar" }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    row.field("scientificName").takeIf(String::isNotBlank)?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    Text(listOf(row.field("date"), row.field("eventTime"), row.field("place")).filter(String::isNotBlank).joinToString(" · "))
    Text("${row.field("quantity").ifBlank { "—" }} unidades · ${row.field("weightKg").ifBlank { "—" }} kg")
    Text("${inspectionType(row.field("sourceType"))} · ${row.field("folio")}")
    if (row.field("folioStatus") == "PROVISIONAL") Text("Folio provisional")
    if (draftCapture(row)) InspectionMessage("Captura sin finalizar. No se suma a los totales ni a las exportaciones.")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptureExportButtons(export: (ExportFormat) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    for (format in ExportFormat.entries) OutlinedButton(
        onClick = { export(format) },
        modifier = Modifier.heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.small,
    ) { Text("Exportar ${format.name}") }
}

private fun draftCapture(row: JsonObject) = row.field("draft") == "true"

private fun captureTotals(rows: List<JsonObject>): List<List<String>> = rows.filterNot(::draftCapture).groupBy { it.field("speciesName") }.toSortedMap().map { (name, events) ->
    val quantity = events.mapNotNull { it.field("quantity").toLongOrNull() }
    val weight = events.mapNotNull { it.field("weightKg").toBigDecimalOrNull() }
    val accumulated = weight.fold(BigDecimal.ZERO, BigDecimal::add)
    val readings = events.flatMap { event ->
        val kg = event.field("weightKg").toBigDecimalOrNull() ?: return@flatMap emptyList()
        event.rows("quotas").map { it to kg }
    }.groupBy { it.first.field("id") }
    val warnings = readings.values.mapNotNull { entries ->
        val quota = entries.first().first
        val limit = quota.field("limitKg").toBigDecimalOrNull() ?: return@mapNotNull null
        val used = entries.map { it.second }.fold(BigDecimal.ZERO, BigDecimal::add)
        if (used < limit) return@mapNotNull null
        "Cuota de pesca alcanzada para esta especie (${used.stripTrailingZeros().toPlainString()} de " +
            "${limit.stripTrailingZeros().toPlainString()} kg · ${quota.field("startsOn")} a ${quota.field("endsOn")})"
    }
    listOf(name, if (quantity.isEmpty()) "—" else quantity.sum().toString(),
        if (weight.isEmpty()) "—" else accumulated.stripTrailingZeros().toPlainString(),
        warnings.joinToString("\n"))
}

private fun captureTable(query: CaptureCriteria, rows: List<JsonObject>): TabularExport {
    val entries = rows.map { row ->
        listOf(row.field("date") + " " + row.field("eventTime"), row.field("speciesName"), row.field("scientificName"),
            row.field("quantity"), row.field("weightKg"), row.field("place"), row.field("folio"),
            if (row.field("folioStatus") == "PROVISIONAL") "PROVISIONAL" else "")
    }
    return TabularExport("CAPTURE_HISTORY", "Historial de capturas por embarcación", query.labels(), listOf(
        ExportTable(listOf("Fecha y hora", "Especie", "Nombre científico", "Cantidad", "Kg", "Lugar", "Folio de origen", "Marca"), entries),
        ExportTable(listOf("Especie", "Cantidad", "Kg", "Cuota"), captureTotals(rows), "Totales por especie"),
    ), rows.size)
}
