package cl.smfi.ui

import android.app.Activity
import android.view.WindowManager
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cl.smfi.SmfiApplication
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.field
import cl.smfi.data.export.CitationExportJob
import cl.smfi.data.export.ExportDownload
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.exportValue
import cl.smfi.data.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

@Composable
internal fun SecureCitationWindow() {
    val window = (LocalContext.current as? Activity)?.window
    DisposableEffect(window) {
        val secure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (!secure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CitationScreen(session: LocalSession, online: Boolean, onBack: () -> Unit) {
    SecureCitationWindow()
    val app = LocalContext.current.applicationContext as SmfiApplication
    val repository = app.container.fieldReports
    val catalog = app.container.catalogRepository
    var filters by remember { mutableStateOf(CitationFilters()) }
    var search by remember { mutableStateOf<CitationFilters?>(null) }
    var page by remember { mutableIntStateOf(1) }
    var total by remember { mutableIntStateOf(0) }
    var generation by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<FieldReport>>(emptyList()) }
    var partial by remember { mutableStateOf(!online) }
    var lastSync by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var create by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var export by remember { mutableStateOf(false) }
    var showFilters by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(session.userId, search, page, online, generation, selected, create, export) {
        val query = search ?: return@LaunchedEffect
        if (selected != null || create || export) return@LaunchedEffect
        busy = true
        error = null
        rows = emptyList()
        try {
            val previous = catalog.cachedDetail(session, "CITATION_LAST_SEARCH", 0L)
            lastSync = previous?.field("at").orEmpty()
            val local = repository.visible(session.userId, session.deviceId, FIELD_CITATION)
            val cached = mergeCitationResults(emptyList(), local, query)
            val result = if (!online) cached.drop((page - 1) * 50).take(50) to cached.size else try {
                val found = if (local.any { it.pending }) {
                    val all = app.container.citationExports.citationSearchAll(session, query)
                    all.drop((page - 1) * 50).take(50) to all.size
                } else repository.searchCitations(session, query, page)
                lastSync = Instant.now().toString()
                catalog.saveDetail(session, "CITATION_LAST_SEARCH", 0L, buildJsonObject { put("at", lastSync) })
                partial = false
                found
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                partial = true
                cached.drop((page - 1) * 50).take(50) to cached.size
            }
            if (!online) partial = true
            rows = result.first
            total = result.second
            repository.auditQuery(session, FIELD_CITATION, buildJsonObject {
                put("filters", Json.encodeToJsonElement(kotlinx.serialization.serializer<Map<String, String>>(), query.safeLabels()))
                put("total", total)
                put("page", page)
                put("partial", partial)
            })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "No se pudo completar la búsqueda de citaciones."
        } finally {
            busy = false
        }
    }

    if (selected != null || create) {
        key(selected, create) {
            FieldReportScreen(session, online, FIELD_CITATION, selected) { selected = null; create = false }
        }
        return
    }
    if (export) {
        CitationExportScreen(session, online, null, search) { export = false }
        return
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FieldScreenHeader("Citaciones", onBack)
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                if (session.role == "FISCALIZADOR") Button(
                    onClick = { create = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.small,
                ) { Text("Nueva citación") }
            }
            item {
                FieldPanel {
                    FieldSectionTitle("Buscar citaciones")
                    ReportField("Folio", filters.folio) { filters = filters.copy(folio = it) }
                    ReportField("Nombre o RUT del infractor", filters.offender) { filters = filters.copy(offender = it) }
                    OutlinedButton(
                        onClick = { showFilters = !showFilters },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        val hasOtherFilters = filters.copy(folio = "", offender = "") != CitationFilters()
                        Text(when {
                            showFilters -> "Ocultar filtros"
                            hasOtherFilters -> "Mostrar filtros activos"
                            else -> "Más filtros"
                        })
                    }
                    if (showFilters) {
                        Text("Fecha de emisión", style = MaterialTheme.typography.titleMedium)
                        ReportField("Desde (DD/MM/AAAA)", filters.from) { filters = filters.copy(from = it) }
                        ReportField("Hasta (DD/MM/AAAA)", filters.to) { filters = filters.copy(to = it) }
                        ReportField("Fiscalizador", filters.inspector) { filters = filters.copy(inspector = it) }
                        ReportChoice("Normativa", filters.law, mapOf("" to "Todas") + citationLaws) { filters = filters.copy(law = it) }
                        ReportChoice("Estado", filters.status, citationSearchStates) { filters = filters.copy(status = it) }
                        ReportChoice("Orden", filters.sort, citationSortOptions) { filters = filters.copy(sort = it) }
                        ReportChoice("Dirección", filters.direction, mapOf("desc" to "Descendente", "asc" to "Ascendente")) {
                            filters = filters.copy(direction = it)
                        }
                    }
                    Button(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                        shape = MaterialTheme.shapes.small,
                        onClick = {
                            val query = filters.copy(from = filters.from.trim(), to = filters.to.trim(), inspector = filters.inspector.trim(),
                                offender = filters.offender.trim(), folio = filters.folio.trim())
                            val dateRange = runCatching { InspectionFilters(from = query.from, to = query.to).normalized() }.getOrNull()
                            if (!query.hasCriteria()) error = "Ingresa al menos un criterio de búsqueda."
                            else if (dateRange == null) {
                                showFilters = true
                                error = "Revisa el rango de fechas."
                            } else {
                                search = query.copy(from = dateRange.from.orEmpty(), to = dateRange.to.orEmpty())
                                page = 1
                                generation++
                            }
                        },
                    ) { Text(if (busy) "Buscando…" else "Buscar") }
                    error?.let { InspectionMessage(it, error = true) }
                }
            }
            if (search != null) item {
                FieldPanel {
                    FieldSectionTitle("Resultados de la búsqueda")
                    if (partial) {
                        val date = lastSync.takeIf(String::isNotBlank)?.let(::inspectionTimestamp) ?: "sin registro"
                        InspectionMessage("Vista parcial con datos guardados. Última consulta en línea: $date.")
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else {
                        if (error == null && total == 0) Text("No se encontraron citaciones con estos filtros.")
                        else Text(if (total == 1) "1 citación · Página $page" else "$total citaciones · Página $page")
                        OutlinedButton(
                            onClick = { export = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                        ) { Text("Exportar lista filtrada") }
                        if (page > 1 || page.toLong() * 50 < total) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { page-- }, enabled = page > 1, modifier = Modifier.heightIn(min = 48.dp)) { Text("Anterior") }
                                TextButton(onClick = { page++ }, enabled = page.toLong() * 50 < total, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("Siguiente")
                                }
                            }
                        }
                    }
                }
            }
            if (search == null) item {
                OutlinedButton(
                    onClick = { export = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.small,
                ) { Text("Exportaciones de citaciones") }
            }
            items(rows, key = { it.documentId }) { report ->
                OutlinedCard(
                    onClick = { selected = report.documentId },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            report.folio + if (report.folioStatus == "PROVISIONAL") " · Provisional" else "",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(listOf(exportValue("issuedDate", report.payload.field("issuedDate")), report.createdBy, report.payload.citationObject("offender").field("name"))
                            .filter(String::isNotBlank).joinToString(" · "))
                        Text(listOfNotNull(citationLaws[report.payload.field("law")], inspectionStatus(report.status)).joinToString(" · "))
                        if (report.pending) Text("Pendiente de sincronizar", fontWeight = FontWeight.SemiBold)
                        Text("Ver detalle", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CitationExportScreen(session: LocalSession, online: Boolean, documentId: String?, filters: CitationFilters?, onBack: () -> Unit) {
    SecureCitationWindow()
    val store = (LocalContext.current.applicationContext as SmfiApplication).container.citationExports
    val scope = rememberCoroutineScope()
    var jobs by remember { mutableStateOf<List<CitationExportJob>>(emptyList()) }
    var file by remember { mutableStateOf<ExportDownload?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun run(task: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                task()
                jobs = store.jobs(session).filter { documentId == null || it.documentId == documentId }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "No se pudo completar la exportación."
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(online, documentId) {
        if (online) store.prepare(session)
        jobs = store.jobs(session).filter { documentId == null || it.documentId == documentId }
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ModuleHeader("Exportar citaciones", onBack)
        if (!online) InspectionMessage("Vista parcial (sin conexión). Las solicitudes se prepararán al recuperar la conexión.")
        if (documentId != null || filters?.hasCriteria() == true) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (format in ExportFormat.entries) OutlinedButton(
                enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
                onClick = {
                    run {
                        store.enqueue(session, format, documentId, filters)
                        if (online) store.prepare(session)
                    }
                },
            ) { Text("Solicitar ${format.name}") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { InspectionMessage(it, error = true) }
        for (job in jobs.asReversed()) {
            FieldPanel {
                Text("${job.format.name} · ${inspectionTimestamp(job.createdAt)}", style = MaterialTheme.typography.titleMedium)
                Text(if (job.count == null) "En cola" else "Disponible")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (job.count != null) TextButton(
                        enabled = !busy && online,
                        onClick = { run { file = store.download(session, job) } },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Guardar en Descargas") }
                    else if (online) TextButton(
                        enabled = !busy,
                        onClick = { run { store.prepare(session) } },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Reintentar") }
                    TextButton(
                        enabled = !busy,
                        onClick = { run { store.remove(session, job) } },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Quitar solicitud") }
                }
            }
        }
        if (jobs.isEmpty() && !busy) Text("Sin exportaciones.")
        file?.let { ExportDownloadSummary(it) { message -> error = message } }
    }
}

@Composable
internal fun ModuleHeader(title: String, onBack: () -> Unit) {
    FieldScreenHeader(title, onBack)
}
