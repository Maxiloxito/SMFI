package cl.smfi.ui

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.isFieldReport
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.canCreateFieldReport
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

@Composable
fun InspectionScreen(
    online: Boolean,
    userId: Long,
    username: String,
    role: String,
    session: LocalSession,
    onBack: () -> Unit,
    entry: Screen = Screen.Inspections,
    onOpenInbox: () -> Unit = {},
    homeReports: List<InspectionInboxItem>? = null,
    navigation: @Composable () -> Unit = {},
    newRecordType: String? = null,
    openDocument: Pair<String, String>? = null,
    onDocumentOpened: () -> Unit = {},
) {
    val application = LocalContext.current.applicationContext as Application
    val factory = remember(application, userId) {
        viewModelFactory {
            initializer { InspectionViewModel(application, userId) }
        }
    }
    val viewModel: InspectionViewModel = viewModel(key = "inspections-$userId", factory = factory)
    val state by viewModel.state.collectAsState()
    val draft = state.selectedDraft
    var fieldType by remember(userId) { mutableStateOf<String?>(null) }
    var fieldId by remember(userId) { mutableStateOf<String?>(null) }
    var exportId by remember(userId) { mutableStateOf<String?>(null) }
    var citationSource by remember(userId) { mutableStateOf<InspectionRequest?>(null) }
    var group by remember(userId) { mutableStateOf<RecordGroup?>(null) }
    val field = role == "FISCALIZADOR"

    LaunchedEffect(viewModel) { viewModel.loadDrafts() }
    LaunchedEffect(viewModel, online) { viewModel.setOnline(online) }
    LaunchedEffect(viewModel, entry) {
        if (entry == Screen.NewInspection) {
            if (field && newRecordType != null) fieldType = newRecordType
            else if (field) viewModel.createNewDraft()
            onOpenInbox()
        }
    }
    LaunchedEffect(viewModel, openDocument) {
        val (type, id) = openDocument ?: return@LaunchedEffect
        if (isFieldReport(type)) {
            fieldId = id
            fieldType = type
        } else viewModel.continueDraft(id)
        onDocumentOpened()
    }

    exportId?.let { id ->
        ExportScreen(session, online, { exportId = null }, documentType = "INSPECCION", documentId = id)
        return
    }

    fieldType?.let { type ->
        key(userId, type, fieldId) {
            FieldReportScreen(session, online, type, fieldId, prefill = { data -> citationSource?.let { data.fromInspection(it) } ?: data }) {
                fieldType = null
                fieldId = null
                citationSource = null
                viewModel.loadDrafts()
                viewModel.search(state.filters)
            }
        }
        return
    }

    BackHandler {
        if (draft == null && state.selectedItem == null) {
            onBack()
        } else if (draft != null && !state.isLoading) {
            viewModel.leaveForm()
        } else if (!state.isLoading) {
            viewModel.closeDetail()
        }
    }

    if (draft != null) {
        InspectionFormScreen(
            onBack = viewModel::leaveForm,
            draft = draft,
            online = online,
            username = username,
            role = role,
            viewModel = viewModel,
            onCreateCitation = if (field) ({ request ->
                citationSource = request
                fieldId = null
                fieldType = FIELD_CITATION
            }) else null,
        )
        return
    }

    val selected = state.selectedItem
    if (selected != null) {
        InspectionDetailScreen(state, role, online, viewModel) { exportId = selected.documentId }
        return
    }

    var deleteDraft by remember { mutableStateOf<InspectionDraftEntity?>(null) }
    var showSyncConfirm by remember { mutableStateOf(false) }
    var showOtherReports by remember { mutableStateOf(false) }
    var chooseExport by remember { mutableStateOf(false) }
    var exportError by remember { mutableStateOf<String?>(null) }
    val listFile by viewModel.listExport.collectAsState()
    val fromHomePending = entry == Screen.PendingReports
    var showSyncQueue by remember(entry) { mutableStateOf(false) }
    val onlyPending = fromHomePending || showSyncQueue
    val syncing = state.syncState is SyncRepository.SyncState.Syncing
    val pending = state.pendingInbox.size
    val failed = state.drafts.count { it.status == "ERROR_SINCRONIZACION" }
    val conflicts = state.drafts.count { it.status == "CONFLICTO" }
    val listState = rememberLazyListState()

    val rows = when {
        fromHomePending -> homeReports.orEmpty()
        onlyPending -> state.pendingInbox
        else -> state.inbox
    }
    LaunchedEffect(state.filters, onlyPending) { listState.scrollToItem(0) }
    var choosing by remember { mutableStateOf(false) }
    val records = field && !onlyPending
    val shown = if (records) rows.filter { group == null || it.group() == group } else rows
    val speciesById = remember(state.species) { state.species.associateBy { it.id } }
    val today = LocalDate.now()
    fun open(item: InspectionInboxItem) {
        if (isFieldReport(item.documentType)) {
            fieldId = item.documentId
            fieldType = item.documentType
        } else if (records && item.local && item.group() == RecordGroup.UNFINISHED) viewModel.continueDraft(item.documentId)
        else viewModel.openDetail(item)
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FieldScreenHeader(
            title = when {
                fromHomePending -> "Informes pendientes"
                onlyPending -> "Sincronizar datos"
                field -> "Mis registros"
                else -> "Mis fiscalizaciones"
            },
            onBack = onBack,
        )

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            state = listState,
        ) {
            if (records) {
                item(key = "tu-dia") { DayTimeline(rows, ZonedDateTime.now()) }
                item(key = "grupos") { RecordGroupChips(rows, group) { group = it } }
            }
            item {
                OutlinedButton(
                    onClick = { if (fromHomePending) onOpenInbox() else showSyncQueue = !showSyncQueue },
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(if (onlyPending) "Ver fiscalizaciones" else "Ver envíos pendientes")
                }
            }
            if (!onlyPending) item {
                InspectionSearchControls(state.filters, state.species, { viewModel.search(it) }, export = { chooseExport = true })
            }
            if (!onlyPending) listFile?.let { file ->
                item { FieldPanel { ExportDownloadSummary(file) { message -> exportError = message } } }
            }
            exportError?.let { message -> item { InspectionMessage(message, error = true) } }
            if (!onlyPending) state.searchError?.let { item { InspectionMessage(it, error = true) } }
            if (records) item {
                Text("Folios reservados disponibles: ${state.folioBalance}", style = MaterialTheme.typography.bodyMedium)
            }
            val otherReports = listOf(
                FIELD_COMETIDO to "Nuevo informe de cometido",
                FIELD_LANDING to "Nuevo control de desembarque",
                FIELD_CAPTURE to "Registrar captura",
            ).filter { (type, _) -> canCreateFieldReport(role, type) }
            if (!onlyPending && !field && otherReports.isNotEmpty()) item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { showOtherReports = !showOtherReports },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        enabled = !state.isLoading,
                    ) { Text(if (showOtherReports) "Ocultar otros registros" else "Crear otro tipo de registro") }
                    if (showOtherReports) {
                        otherReports.forEach { (type, label) ->
                            OutlinedButton(
                                onClick = { fieldType = type },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                enabled = !state.isLoading,
                                shape = MaterialTheme.shapes.small,
                            ) { Text(label) }
                        }
                    }
                }
            }
            state.error?.let { message -> item { InspectionMessage(message, error = true) } }
            state.notice?.let { message -> item { InspectionMessage(message) } }
            val syncState = state.syncState
            when (syncState) {
                is SyncRepository.SyncState.Syncing -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(if (syncState.total > 0) "Sincronizando ${syncState.completed} de ${syncState.total}" else "Revisando envíos pendientes…",
                            style = MaterialTheme.typography.bodyLarge)
                        syncState.currentItem?.let { Text(it) }
                    }
                }
                is SyncRepository.SyncState.Completed -> if (syncState.hadWork) item {
                    Text(
                        "Enviados: ${syncState.sent} · Sincronizados: ${syncState.synced} · Con error: ${syncState.errors + syncState.rejected} · Conflictos: ${syncState.conflicts}" +
                            " · Evidencias pendientes: ${syncState.pendingEvidence}" +
                            if (syncState.alreadyApplied > 0) " · Ya enviados: ${syncState.alreadyApplied}" else "",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    syncState.updatedFolio?.let { InspectionMessage("Folio actualizado a $it.") }
                    if (syncState.pendingFolio) InspectionMessage("Queda un folio por conciliar. Vuelve a sincronizar.", error = true)
                }
                is SyncRepository.SyncState.Error -> item {
                    InspectionMessage("No se pudo sincronizar. Vuelve a intentarlo cuando haya conexión.", error = true)
                }
                SyncRepository.SyncState.Idle -> Unit
            }
            if (!fromHomePending && pending + failed + conflicts > 0) {
                item {
                    Text(
                        "Pendientes: $pending · Con error: $failed · Conflictos: $conflicts",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
            if (!onlyPending) item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (state.catalogStale || state.species.isEmpty()) {
                        Text(
                            if (state.species.isEmpty()) speciesHelp(online)
                            else "Catálogos desactualizados. Última descarga: ${state.catalogLastUpdated?.let(::inspectionTimestamp) ?: "sin registro"}",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    state.catalogError?.let { InspectionMessage(it, error = true) }
                    OutlinedButton(
                        onClick = { viewModel.refreshCatalogs() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        enabled = !state.catalogRefreshing,
                        shape = MaterialTheme.shapes.small,
                    ) { Text(when {
                        state.catalogRefreshing -> "Revisando catálogos…"
                        role == "ADMINISTRADOR" && online -> "Actualizar catálogos"
                        else -> "Releer copia local"
                    }) }
                    HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                }
            }
            if (rows.isEmpty() && (onlyPending || !state.searching)) {
                item {
                    FieldPanel {
                        Text(when {
                            fromHomePending && homeReports == null -> "Consultando informes…"
                            fromHomePending -> "Sin informes pendientes."
                            onlyPending -> "No hay envíos pendientes."
                            else -> "Sin resultados para los criterios seleccionados."
                        })
                        if (!onlyPending) TextButton(
                            onClick = { viewModel.search(cl.smfi.data.repository.InspectionFilters()) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("Limpiar filtros") }
                    }
                }
            }
            if (records && rows.isNotEmpty() && shown.isEmpty()) item {
                Text("No hay registros en «${group?.label}».", style = MaterialTheme.typography.bodyLarge)
            }
            val days = if (records) shown.groupBy { recordDay(it.createdAt) ?: today }.toList().sortedByDescending { it.first }
                else listOf(today to rows)
            days.forEach { (day, dayRows) ->
                if (records) item(key = "dia-$day") { FieldSectionTitle(dayLabel(day, today)) }
                items(if (records) dayRows.sortedByDescending { instantOrNull(it.createdAt) } else dayRows, key = { it.documentId }) { item ->
                    val removable = state.drafts.find { it.id == item.draftId && it.serverVersion == null && it.status == "BORRADOR" }
                    val sending = (state.syncState as? SyncRepository.SyncState.Syncing)?.currentItem in listOf(item.folio, item.documentId.take(8))
                    val current = if (sending) item.copy(status = "EN_SINCRONIZACION") else item
                    val onDelete = if (field && removable != null && !sending) ({ deleteDraft = removable }) else null
                    if (records) RecordRow(current, speciesById, !state.isLoading, { open(item) }, onDelete)
                    else InspectionDraftItem(item = current, onOpen = { open(item) }, onDelete = onDelete, enabled = !state.isLoading)
                }
            }
            if (!onlyPending && state.searching) item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
            else if (!onlyPending && state.hasMore) item {
                LaunchedEffect(state.inbox) { viewModel.loadMore() }
                OutlinedButton(onClick = viewModel::loadMore) { Text("Cargar más") }
            } else if (!onlyPending && online && state.inbox.isNotEmpty() && state.searchError == null) item {
                Text("No hay más documentos para mostrar")
            }
        }

        if (records) ActionBar {
            OutlinedButton(
                onClick = { showSyncConfirm = true },
                enabled = online && !syncing && !state.isLoading,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Sincronizar", textAlign = TextAlign.Center) }
            SignalButton("Nuevo registro", { choosing = true }, Modifier.weight(1.4f), enabled = !state.isLoading, icon = Icons.Outlined.Add)
        } else Button(
            onClick = { showSyncConfirm = true },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            shape = MaterialTheme.shapes.small,
            enabled = online && !syncing && !state.isLoading && (!fromHomePending || pending > 0),
        ) { Text("Sincronizar todo") }
        navigation()
    }

    if (choosing) NewRecordChooser({ choosing = false }) { type ->
        choosing = false
        fieldType = type.takeIf { it != "INSPECCION" }
        if (type == "INSPECCION") viewModel.createNewDraft()
    }

    deleteDraft?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteDraft = null },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteDraft(item.id)
                    deleteDraft = null
                }) { Text("Eliminar") }
            },
            dismissButton = {
                TextButton(onClick = { deleteDraft = null }) { Text("Cancelar") }
            },
            title = { Text("Eliminar inspección") },
            text = { Text("¿Quieres eliminar esta inspección del dispositivo? Esta acción es irreversible.") },
        )
    }

    if (chooseExport) AlertDialog(
        onDismissRequest = { chooseExport = false },
        title = { Text("Exportar lista") },
        text = { Text("Se exportan todos los documentos que coinciden con los filtros y el orden actuales. Sin conexión, el archivo incluye solo los datos de este equipo y queda marcado como parcial.") },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (format in ExportFormat.entries) Button(onClick = {
                    chooseExport = false
                    exportError = null
                    viewModel.exportList(format)
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(format.name) }
            }
        },
        dismissButton = { TextButton(onClick = { chooseExport = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancelar") } },
    )
    if (showSyncConfirm) {
        AlertDialog(
            onDismissRequest = { showSyncConfirm = false },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.syncAll()
                        showSyncConfirm = false
                    },
                    enabled = online && !syncing,
                ) { Text("Sincronizar") }
            },
            dismissButton = {
                TextButton(onClick = { showSyncConfirm = false }) { Text("Cancelar") }
            },
            title = { Text("Sincronizar todo") },
            text = { Text("¿Enviar todas las inspecciones pendientes al servidor?") },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InspectionDraftItem(
    item: InspectionInboxItem,
    onOpen: () -> Unit,
    onDelete: (() -> Unit)?,
    enabled: Boolean,
) {
    FieldPanel {
        ChipRow {
            StatusChip(item.status)
            ToneChip(inspectionType(item.documentType))
            ToneChip(if (item.local) "En este equipo" else "Servidor", SmfiStatus.neutral,
                if (item.local) Icons.Outlined.PhoneAndroid else Icons.Outlined.Cloud)
            if (item.reviewPending) ToneChip("Revisión pendiente", SmfiStatus.warning)
            if (item.folio.startsWith("PROV-")) ToneChip("Folio provisional", SmfiStatus.warning)
        }
        Text(item.folio.takeUnless { it.isBlank() || it.startsWith("PROV-") } ?: "Folio por asignar",
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(item.lugar.ifBlank { "Lugar por completar" }, style = MaterialTheme.typography.bodyLarge)
        item.error?.let { FieldNotice(it, error = true) }
        Text("Creado ${inspectionTimestamp(item.createdAt)} · Últ. mod. ${inspectionTimestamp(item.updatedAt)}",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onOpen,
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Abrir informe") }
            if (onDelete != null) {
                TextButton(
                    onClick = onDelete,
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Eliminar") }
            }
        }
    }
}

@Composable
internal fun InspectionMessage(message: String, error: Boolean = false) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodyLarge,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics {
            liveRegion = if (error) LiveRegionMode.Assertive else LiveRegionMode.Polite
        },
    )
}

internal fun inspectionStatus(status: String) = when (status) {
    "BORRADOR" -> "Borrador"
    "EN_CURSO", "EN_PROGRESO" -> "En curso"
    "LISTO_PARA_SINCRONIZAR" -> "Listo para sincronizar"
    "EN_SINCRONIZACION" -> "En sincronización"
    "SINCRONIZADO" -> "Sincronizado"
    "ERROR_SINCRONIZACION" -> "Error de sincronización"
    "CONFLICTO" -> "Conflicto"
    "CERRADA" -> "Cerrada"
    "ANULADO" -> "Anulado"
    "ARCHIVADO" -> "Archivado"
    "PENDIENTE" -> "Pendiente"
    "CUMPLIDA" -> "Cumplida"
    "ANULADA" -> "Anulada"
    "ARCHIVADA" -> "Archivada"
    else -> status.replace('_', ' ')
}

internal fun inspectionType(type: String) = when (type) {
    "INSPECCION" -> "Inspección"
    "CONTROL_DESEMBARQUE" -> "Control de desembarque"
    "COMPROBANTE" -> "Comprobante"
    "COMETIDO" -> "Cometido"
    "CAPTURA" -> "Captura"
    "CITACION" -> "Citación"
    else -> type
}

internal fun inspectionTimestamp(value: String): String = runCatching {
    DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value))
}.getOrDefault(value)

internal fun speciesHelp(online: Boolean): String = if (online) {
    "Sin especies. Actualiza los catálogos. Si siguen vacíos, pide a un administrador que registre una."
} else {
    "Sin especies guardadas. Guarda el borrador y actualiza los catálogos al volver la conexión."
}
