package cl.smfi.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cl.smfi.BuildConfig
import cl.smfi.SmfiApplication
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.api.field
import cl.smfi.data.export.ExportDownload
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.ExportRepository
import cl.smfi.data.export.ExportTable
import cl.smfi.data.export.TabularExport
import cl.smfi.data.repository.CATALOG_PAGE_SIZE
import cl.smfi.data.repository.CatalogBrowser
import cl.smfi.data.repository.CatalogFilters
import cl.smfi.data.repository.CatalogKind
import cl.smfi.data.repository.CatalogPage
import cl.smfi.data.repository.CatalogPendingChange
import cl.smfi.data.repository.CatalogRecord
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.catalogDateText
import cl.smfi.data.repository.catalogInstant
import cl.smfi.data.repository.catalogOverlap
import cl.smfi.data.repository.catalogStatusLabel
import cl.smfi.data.repository.labels
import cl.smfi.data.repository.normalizedCatalogName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CatalogManagementScreen(session: LocalSession, online: Boolean, onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as SmfiApplication
    val container = app.container
    val repository = container.catalogRepository
    val browser = remember(container) { CatalogBrowser(container) }
    val exporter = remember(app) { ExportRepository(app) }
    val scope = rememberCoroutineScope()
    val admin = session.role == "ADMINISTRADOR"
    val allowed = admin || session.role == "FISCALIZADOR"
    var kind by remember(session.userId) { mutableStateOf(CatalogKind.SPECIES) }
    var search by remember(session.userId) { mutableStateOf(CatalogFilters()) }
    var filters by remember(session.userId) { mutableStateOf<CatalogFilters?>(null) }
    var quick by remember(session.userId) { mutableStateOf("") }
    var appliedQuick by remember(session.userId) { mutableStateOf("") }
    var filterOpen by remember(session.userId) { mutableStateOf(false) }
    var pageNumber by remember { mutableStateOf(1) }
    var page by remember { mutableStateOf(CatalogPage()) }
    var detail by remember { mutableStateOf<CatalogRecord?>(null) }
    var detailPartial by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<CatalogEdit?>(null) }
    var changes by remember { mutableStateOf<List<CatalogPendingChange>>(emptyList()) }
    var species by remember { mutableStateOf<List<CatalogRecord>>(emptyList()) }
    var areas by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var categories by remember { mutableStateOf(currentCatalogCategories) }
    var families by remember { mutableStateOf(currentCatalogFamilies) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var related by remember { mutableStateOf<Pair<CatalogKind, Long>?>(null) }
    var review by remember { mutableStateOf<List<String>?>(null) }
    var archiveDialog by remember { mutableStateOf(false) }
    var archiveReason by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf<CatalogPendingChange?>(null) }
    var exportDialog by remember { mutableStateOf(false) }
    var download by remember { mutableStateOf<ExportDownload?>(null) }

    fun run(task: suspend () -> Unit) {
        if (busy || !allowed) return
        busy = true
        error = null
        related = null
        notice = null
        scope.launch {
            try {
                task()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = when (failure) {
                    is ApiFailure, is IllegalArgumentException, is IllegalStateException -> failure.message
                    else -> "No se pudo completar la acción. Revisa la conexión e inténtalo de nuevo."
                }
            } finally {
                busy = false
            }
        }
    }

    suspend fun loadPage(query: CatalogFilters, number: Int, text: String) {
        val result = browser.search(session, online, kind, query, number, text)
        filters = query
        pageNumber = number
        appliedQuick = text
        page = result
    }

    suspend fun loadChoices() {
        species = browser.localRecords(CatalogKind.SPECIES).sortedBy { it.commonName.lowercase() }
        areas = container.database.catalogTerritorialDao().all()
            .filter { it.source == "UNIDADES_TERRITORIALES" }.associate { it.code to it.name }
    }

    suspend fun loadDetail(type: CatalogKind, id: Long, preview: CatalogRecord? = null) {
        val (record, partial) = browser.detail(session, online, type, id, preview)
        kind = type
        detail = record
        detailPartial = partial
        edit = null
    }

    suspend fun applyChange(
        type: CatalogKind, action: String, base: CatalogRecord?, payload: kotlinx.serialization.json.JsonObject,
    ) {
        val result = repository.enqueue(session, type.code, action, base?.id, base?.version, payload, online)
        changes = repository.pendingChanges(session)
        when (result.status) {
            "SINCRONIZADO" -> {
                edit = null
                notice = if (action == "ARCHIVE") "Registro archivado." else "Cambios publicados."
                result.serverId?.let { loadDetail(type, it) }
                loadChoices()
                if (detail == null) filters?.let { loadPage(it, pageNumber, appliedQuick) }
            }
            "CONFLICTO", "RECHAZADO" -> {
                edit = null
                error = changeError(result)
                related = linkedCatalogRecord(result)
            }
            else -> {
                edit = null
                notice = "Cambio guardado en este equipo. Se publicará al recuperar la conexión."
            }
        }
    }

    fun goBack() {
        if (busy) return
        when {
            edit != null -> edit = null
            detail != null -> {
                detail = null
                filters?.let { query -> run { loadPage(query, pageNumber, appliedQuick) } }
            }
            else -> onBack()
        }
    }

    LaunchedEffect(session.userId, online) {
        if (!allowed) return@LaunchedEffect
        run {
            if (online) {
                try {
                    val stamps = repository.listCatalogStamps(session.token)
                    categories = stamps.conservationCategories.ifEmpty { currentCatalogCategories }
                    families = stamps.families.ifEmpty { currentCatalogFamilies }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
                if (admin) repository.retryChanges(session)
            }
            loadChoices()
            if (admin) changes = repository.pendingChanges(session)
            val query = filters ?: CatalogFilters().takeIf { kind == CatalogKind.SPECIES }
            if (edit == null && detail == null && query != null) loadPage(query, pageNumber, appliedQuick)
        }
    }

    BackHandler(onBack = ::goBack)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FieldScreenHeader(
            title = edit?.title ?: detail?.let { "Ficha de ${it.kind.singular}" } ?: "Especies y vedas",
            onBack = { if (!busy) goBack() },
        )
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        notice?.let { InspectionMessage(it) }
        error?.let { InspectionMessage(it, error = true) }
        related?.let { (type, id) ->
            TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = { run { loadDetail(type, id) } }) {
                Text("Abrir ${type.singular} #$id")
            }
        }
        if (!allowed) {
            Text("Tu rol permite consultar el estado de los catálogos.")
            return@Column
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            download?.let { file -> item { ExportDownloadSummary(file) { message -> error = message } } }
            val currentEdit = edit
            val currentDetail = detail
            if (currentEdit != null) {
                item { FieldPanel { CatalogEditFields(currentEdit, categories, families, areas, species) { edit = it } } }
                item {
                    Button(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        shape = MaterialTheme.shapes.small,
                        onClick = {
                            error = currentEdit.validationError(areas)
                            related = null
                            if (error != null) return@Button
                            run {
                                if (!online && currentEdit.kind == CatalogKind.SPECIES) {
                                    val key = normalizedCatalogName(currentEdit.scientificName)
                                    val duplicate = species.firstOrNull {
                                        it.id != currentEdit.base?.id && normalizedCatalogName(it.scientificName) == key
                                    }
                                    if (duplicate != null) {
                                        error = "Ya existe la especie ${duplicate.scientificName}."
                                        related = CatalogKind.SPECIES to duplicate.id
                                        return@run
                                    }
                                }
                                if (!online && currentEdit.kind == CatalogKind.CLOSURES) {
                                    val overlap = catalogOverlap(browser.localRecords(CatalogKind.CLOSURES),
                                        checkNotNull(currentEdit.speciesId), currentEdit.areaCodes.toList(),
                                        checkNotNull(catalogInstant(currentEdit.startsAt)), checkNotNull(catalogInstant(currentEdit.endsAt, endOfDay = true)),
                                        currentEdit.base?.id, Instant.now())
                                    if (overlap != null) {
                                        error = "Solape con la veda #${overlap.record.id} · ${catalogDateText(overlap.window.startsAt)} a ${catalogDateText(overlap.window.endsAt, endOfDay = true)}."
                                        related = CatalogKind.CLOSURES to overlap.record.id
                                        return@run
                                    }
                                }
                                val lines = currentEdit.summary(areas)
                                if (lines.isEmpty()) error = "No hay cambios que guardar." else review = lines
                            }
                        },
                    ) { Text("Revisar cambios") }
                }
            } else if (currentDetail != null) {
                item { CatalogDetailContent(currentDetail, detailPartial, page.catalogVersion) }
                item {
                    val hasChange = changes.any { it.catalog == currentDetail.kind.code && it.recordId == currentDetail.id }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (admin && !currentDetail.archived && !hasChange) {
                            Button(
                                enabled = !busy, onClick = { edit = CatalogEdit.from(currentDetail) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = MaterialTheme.shapes.small,
                            ) { Text("Editar ficha") }
                            OutlinedButton(
                                enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small, onClick = {
                                    archiveReason = ""
                                    archiveDialog = true
                                },
                            ) { Text("Archivar ficha") }
                        } else if (hasChange) Text("Hay un cambio registrado en la cola.")
                        OutlinedButton(
                            enabled = !busy, onClick = { exportDialog = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
                        ) { Text("Exportar ficha") }
                    }
                }
            } else {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (tab in CatalogKind.entries) {
                            FilterChip(
                                selected = tab == kind,
                                enabled = !busy,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small,
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                label = { Text(tab.title) },
                                onClick = {
                                    if (tab == kind) return@FilterChip
                                    kind = tab
                                    search = CatalogFilters()
                                    filters = null
                                    quick = ""
                                    appliedQuick = ""
                                    page = CatalogPage()
                                    pageNumber = 1
                                    filterOpen = tab == CatalogKind.CLOSURES
                                    download = null
                                    if (tab == CatalogKind.SPECIES) run { loadPage(search, 1, "") }
                                },
                            )
                        }
                    }
                }
                if (admin) item {
                    OutlinedButton(
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                        onClick = {
                            download = null
                            run {
                                loadChoices()
                                edit = CatalogEdit(kind)
                            }
                        },
                    ) { Text("Registrar ${kind.singular}") }
                }
                val pending = changes.filter { it.catalog == kind.code }
                if (admin && pending.isNotEmpty()) {
                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                            FieldSectionTitle("Cambios en cola (${pending.size})")
                            if (online) TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = { run {
                                repository.retryChanges(session)
                                changes = repository.pendingChanges(session)
                                filters?.let { loadPage(it, pageNumber, appliedQuick) }
                            } }) { Text("Reintentar") }
                        }
                    }
                    items(pending, key = { "queued:${it.operationId}" }) { change ->
                        CatalogPendingCard(change, !busy, onOpen = { type, id -> run { loadDetail(type, id) } },
                            onDiscard = { discard = change })
                    }
                }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !busy, onClick = { filterOpen = !filterOpen },
                            modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
                        ) {
                            Text(if (filterOpen) "Ocultar filtros" else "Mostrar filtros")
                        }
                        if (filters != null) OutlinedButton(
                            enabled = !busy, onClick = { exportDialog = true },
                            modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
                        ) {
                            Text("Exportar consulta")
                        }
                    }
                }
                if (filterOpen) item {
                    FieldPanel { CatalogFilterFields(kind, search, categories, families, areas, species) { search = it } }
                }
                item {
                    FieldPanel {
                        ReportField("Búsqueda rápida en resultados", quick) { quick = it }
                        Button(
                            enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            shape = MaterialTheme.shapes.small,
                            onClick = {
                                download = null
                                run {
                                    loadPage(search, 1, quick)
                                    filterOpen = false
                                }
                            },
                        ) { Text("Buscar") }
                        if (kind == CatalogKind.CLOSURES && filters == null) {
                            Text("Selecciona un filtro o «Mostrar todas las activas».")
                        }
                    }
                }
                if (filters != null) item {
                    FieldSectionTitle("Resultados")
                    if (page.partial) Text("Copia local · Actualización ${page.downloadedAt?.let(::inspectionTimestamp) ?: "sin descarga"}")
                    page.catalogVersion?.let { Text("Versión de catálogo $it") }
                    Text(if (page.total == 0L) "Sin resultados." else "${page.total} ${if (page.total == 1L) "registro" else "registros"} en la consulta · Página $pageNumber")
                    if (kind == CatalogKind.SPECIES && filters == CatalogFilters()) {
                        Text("Puedes acotar el listado con filtros.")
                    }
                    if (page.rows.isEmpty() && page.total > 0) Text("La búsqueda rápida no encontró coincidencias en esta página.")
                }
                items(page.rows, key = { record -> "catalog:${record.id}" }) { record ->
                    OutlinedCard(
                        enabled = !busy, onClick = { run { loadDetail(kind, record.id, record) } },
                        modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small,
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(record.commonName, style = MaterialTheme.typography.titleMedium)
                            Text(record.scientificName)
                            Text(record.catalogDescription())
                            Text("Ver ficha", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                if (filters != null && page.total > CATALOG_PAGE_SIZE) item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !busy && pageNumber > 1, modifier = Modifier.heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                            onClick = { filters?.let { query -> run { loadPage(query, pageNumber - 1, appliedQuick) } } },
                        ) { Text("Anterior") }
                        OutlinedButton(
                            enabled = !busy && pageNumber.toLong() * CATALOG_PAGE_SIZE < page.total,
                            modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
                            onClick = { filters?.let { query -> run { loadPage(query, pageNumber + 1, appliedQuick) } } },
                        ) { Text("Siguiente") }
                    }
                }
            }
        }
    }

    review?.let { diff ->
        val form = edit ?: return@let
        AlertDialog(onDismissRequest = { review = null }, title = { Text(if (form.base == null) "Confirmar registro" else "Confirmar cambios") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    diff.forEach { Text(it) }
                    if (form.kind == CatalogKind.CLOSURES && form.base != null &&
                        catalogInstant(form.startsAt)?.isAfter(Instant.now()) == true) {
                        Text("La revisión queda programada hasta el inicio indicado. La ventana actual rige mientras tanto.")
                    }
                }
            },
            confirmButton = { Button(onClick = {
                review = null
                run { applyChange(form.kind, if (form.base == null) "CREATE" else "UPDATE", form.base, form.payload()) }
            }) { Text("Confirmar") } },
            dismissButton = { TextButton(onClick = { review = null }) { Text("Seguir editando") } },
        )
    }
    if (archiveDialog && detail != null) {
        val record = checkNotNull(detail)
        AlertDialog(onDismissRequest = { archiveDialog = false }, title = { Text("Archivar ${record.kind.singular}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${record.commonName} · ${catalogStatusLabel(record.status)}")
                    if (record.kind == CatalogKind.CLOSURES) Text(record.catalogDescription())
                    Text("Quedará en el histórico de solo lectura.")
                    ReportField("Motivo de anulación o archivo", archiveReason) { archiveReason = it }
                    if (archiveReason.trim().length > 500) Text("El motivo admite hasta 500 caracteres.")
                }
            },
            confirmButton = {
                Button(enabled = archiveReason.trim().length in 1..500, onClick = {
                    archiveDialog = false
                    run { applyChange(record.kind, "ARCHIVE", record, buildJsonObject {
                        put("reason", archiveReason.trim())
                        put("confirm", true)
                    }) }
                }) { Text("Archivar") }
            },
            dismissButton = { TextButton(onClick = { archiveDialog = false }) { Text("Cancelar") } },
        )
    }
    discard?.let { operation ->
        AlertDialog(onDismissRequest = { discard = null }, title = { Text("Descartar cambio") },
            text = { Text("El cambio se retirará de la cola de este equipo.") },
            confirmButton = { Button(onClick = {
                discard = null
                run {
                    repository.cancelChange(session, operation.operationId)
                    changes = repository.pendingChanges(session)
                }
            }) { Text("Descartar") } },
            dismissButton = { TextButton(onClick = { discard = null }) { Text("Cancelar") } },
        )
    }
    if (exportDialog) AlertDialog(onDismissRequest = { exportDialog = false }, title = { Text("Exportar ${kind.title.lowercase()}") },
        text = { Text("El archivo se guarda en Descargas.") },
        confirmButton = {
            Row {
                for (format in ExportFormat.entries) TextButton(onClick = {
                    exportDialog = false
                    run {
                        var partial = !online || if (detail == null) page.partial else detailPartial
                        val selected = detail
                        val query = filters ?: CatalogFilters()
                        val records = if (selected != null) listOf(selected) else try {
                            browser.allForExport(session, !partial, kind, query, appliedQuick)
                        } catch (_: IOException) {
                            partial = true
                            browser.allForExport(session, false, kind, query, appliedQuick)
                        }
                        val criteria = if (selected == null) query.labels(kind, appliedQuick, areas) else mapOf("Ficha" to "#${selected.id}")
                        download = exporter.exportTable(session, TabularExport(
                            kind.code, if (selected == null) kind.title else "Ficha de ${kind.singular}",
                            criteria, listOf(catalogExportTable(kind, records)), records.size,
                        ), format, partial)
                        if (online) container.syncRepository.flushClientAudit(session.userId, session.deviceId, session.token, BuildConfig.VERSION_NAME)
                    }
                }) { Text(format.name) }
            }
        },
        dismissButton = { TextButton(onClick = { exportDialog = false }) { Text("Cancelar") } },
    )
}

@Composable
private fun CatalogPendingCard(change: CatalogPendingChange, enabled: Boolean,
                               onOpen: (CatalogKind, Long) -> Unit, onDiscard: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val action = when (change.action) { "CREATE" -> "Registro"; "UPDATE" -> "Edición"; else -> "Archivo" }
            val title = change.payload.field("scientificName").ifBlank {
                change.recordId?.let { "#$it" } ?: change.payload.field("speciesId").let { "Especie #$it" }
            }
            Text("$action · $title", style = MaterialTheme.typography.titleSmall)
            Text(when (change.status) {
                "EN_SINCRONIZACION" -> "En sincronización"
                "ERROR" -> "Pendiente de reintento"
                "CONFLICTO" -> "En conflicto"
                "RECHAZADO" -> "Rechazado"
                else -> "Pendiente de publicación"
            })
            if (change.error != null) InspectionMessage(changeError(change), error = true)
            linkedCatalogRecord(change)?.let { (type, id) ->
                TextButton(enabled = enabled, onClick = { onOpen(type, id) }) { Text("Abrir ${type.singular} #$id") }
            }
            if (change.canCancel) TextButton(enabled = enabled, onClick = onDiscard) { Text("Descartar cambio") }
        }
    }
}

private fun changeError(change: CatalogPendingChange): String = listOfNotNull(
    change.error, change.details["dependencies"], change.details["conflicts"],
).distinct().joinToString("\n").ifBlank { "La operación necesita revisión." }

private fun linkedCatalogRecord(change: CatalogPendingChange): Pair<CatalogKind, Long>? {
    change.details["existingId"]?.toLongOrNull()?.let { return CatalogKind.SPECIES to it }
    change.details["conflictId"]?.toLongOrNull()?.let { return CatalogKind.CLOSURES to it }
    return change.recordId?.let { id ->
        CatalogKind.entries.first { it.code == change.catalog } to id
    }
}

private fun CatalogRecord.catalogDescription(): String = if (kind == CatalogKind.SPECIES) {
    listOf(family, category, catalogStatusLabel(vedaStatus)).filter { it.isNotBlank() }.joinToString(" · ")
} else {
    listOfNotNull(window?.let { "${catalogDateText(it.startsAt)} → ${catalogDateText(it.endsAt, endOfDay = true)}" },
        window?.areas?.joinToString(", ") { it.name }, catalogStatusLabel(status)).joinToString(" · ")
}

@Composable
private fun CatalogDetailContent(record: CatalogRecord, partial: Boolean, catalogVersion: Int?) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (partial) Text("Copia local")
        Text(record.commonName, style = MaterialTheme.typography.titleLarge)
        Text(record.scientificName)
        Text(record.catalogDescription())
        Text("ID ${record.id} · Versión ${record.version} · ${catalogStatusLabel(record.status)}")
        (record.catalogVersion ?: catalogVersion)?.let { Text("Versión de catálogo $it") }
        if (record.updatedAt.isNotBlank()) Text("Última modificación · ${inspectionTimestamp(record.updatedAt)}")
        if (record.notes.isNotBlank()) Text("Observaciones · ${record.notes}")
        if (record.archiveReason.isNotBlank()) Text("Motivo del archivo · ${record.archiveReason}")
        record.pending?.takeUnless { it.inForce }?.let { scheduled ->
            Text("Revisión programada · Versión ${scheduled.version}", style = MaterialTheme.typography.titleMedium)
            Text("${catalogDateText(scheduled.startsAt)} → ${catalogDateText(scheduled.endsAt, endOfDay = true)}")
            if (scheduled.areas.isNotEmpty()) Text(scheduled.areas.joinToString(", ") { it.name })
            scheduled.comment?.let { Text(it) }
        }
        if (record.history.isNotEmpty()) {
            Text("Historial", style = MaterialTheme.typography.titleMedium)
            record.history.forEach {
                var showSnapshot by remember(record.id, it.version) { mutableStateOf(false) }
                val action = when (it.action) {
                    "CREATED" -> "Registro"
                    "UPDATED" -> "Edición"
                    "ARCHIVED" -> "Archivo"
                    "SCHEDULED" -> "Programación"
                    else -> it.action
                }
                Text("Versión ${it.version} · $action · ${it.changedBy} · ${inspectionTimestamp(it.changedAt)}")
                if (it.changes.isNotBlank()) Text(it.changes)
                if (it.previousSnapshot.isNotBlank()) {
                    TextButton(onClick = { showSnapshot = !showSnapshot }) {
                        Text(if (showSnapshot) "Ocultar valores previos" else "Ver valores previos")
                    }
                    if (showSnapshot) Text(it.previousSnapshot)
                }
            }
        } else if (partial) Text("El historial se guarda al consultar la ficha con conexión.")
    }
}

private fun catalogExportTable(kind: CatalogKind, records: List<CatalogRecord>): ExportTable = if (kind == CatalogKind.SPECIES) {
    ExportTable(listOf("ID", "Nombre común", "Nombre científico", "Familia", "Categoría", "Estado", "Estado de veda", "Observaciones", "Versión"),
        records.map { listOf(it.id.toString(), it.commonName, it.scientificName, it.family, it.category, catalogStatusLabel(it.status),
            catalogStatusLabel(it.vedaStatus), it.notes, it.version.toString()) })
} else {
    ExportTable(listOf("ID", "Especie", "Nombre científico", "Inicio", "Término", "Áreas", "Estado", "Observaciones", "Versión"),
        records.map { listOf(it.id.toString(), it.commonName, it.scientificName, catalogDateText(it.window?.startsAt.orEmpty()),
            catalogDateText(it.window?.endsAt.orEmpty(), endOfDay = true),
            it.window?.areas?.joinToString(", ") { area -> area.name }.orEmpty(), catalogStatusLabel(it.status), it.notes, it.version.toString()) })
}
