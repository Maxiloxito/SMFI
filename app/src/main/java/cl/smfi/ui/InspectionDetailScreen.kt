package cl.smfi.ui

import cl.smfi.data.export.exportValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.unit.dp
import cl.smfi.data.repository.SyncRepository
import java.time.Instant
import java.util.UUID

@Composable
internal fun InspectionDetailScreen(state: InspectionUiState, role: String, online: Boolean, viewModel: InspectionViewModel, onExport: () -> Unit) {
    val item = state.selectedItem ?: return
    val server = state.serverDetail
    val local = state.drafts.firstOrNull { it.documentId == item.documentId }
    val failed = state.failedOperation
    val busy = state.isLoading || state.syncState is SyncRepository.SyncState.Syncing
    var archive by remember(item.documentId) { mutableStateOf(false) }
    var reason by remember(item.documentId) { mutableStateOf("") }
    LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { FieldScreenHeader("Detalle de inspección", viewModel::closeDetail) }
        item {
            FieldPanel {
                ChipRow {
                    StatusChip(item.status)
                    ToneChip(if (item.local) "En este equipo" else "Servidor")
                    if (item.folio.startsWith("PROV-")) ToneChip("Folio provisional", SmfiStatus.warning)
                }
                FieldSectionTitle(item.folio.takeUnless { it.isBlank() || it.startsWith("PROV-") } ?: "Folio por asignar")
                Text("Últ. mod. ${inspectionTimestamp(item.updatedAt)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ID ${item.documentId}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (item.reviewPending || state.localHistory.any { edit -> edit.pending && edit.changes.any { it.critical } }) {
                    InspectionMessage("Revisión pendiente")
                    server?.reviewReason?.let { Text(it) }
                }
                state.error?.let { InspectionMessage(it, error = true) }
                state.notice?.let { InspectionMessage(it) }
                (failed?.errorMessage ?: item.error)?.let { InspectionMessage(it, error = true) }
                if (failed?.status == "CONFLICTO") {
                    Text("El servidor tiene una versión más reciente. Se conservarán tus cambios y se incorporarán los cambios del servidor en los demás campos cuando se disponga de ambas versiones.")
                    if (!online && (server?.version ?: 0) < (failed.serverVersion ?: 1)) {
                        Text("Conéctate para consultar la versión vigente antes de resolver.")
                    }
                }
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                val canEdit = item.status != "ANULADO" && role == "FISCALIZADOR" && state.detailRequest != null &&
                    (server?.canSyncEdit ?: (local != null)) && (!state.closePending || failed != null)
                if (canEdit) {
                    val needsServer = failed?.status == "CONFLICTO" && !online && (server?.version ?: 0) < (failed.serverVersion ?: 1)
                    Button(
                        onClick = viewModel::editDetail,
                        enabled = !busy && !needsServer,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(when (failed?.status) {
                            "CONFLICTO" -> "Resolver conflicto"
                            "RECHAZADO" -> "Corregir envío"
                            else -> "Editar documento"
                        })
                    }
                }
                if (state.detailRequest != null) OutlinedButton(
                    onClick = onExport,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.small,
                ) { Text("Exportar documento") }
                if (failed == null && (item.error != null || state.evidences.any { it.status == "ERROR_REINTENTABLE" }) && role == "FISCALIZADOR") {
                    OutlinedButton(
                        onClick = { viewModel.syncAll() },
                        enabled = online && !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                    ) { Text("Reintentar") }
                }
                if (role == "ADMINISTRADOR" && server != null && item.status != "ANULADO") {
                    if (server.reviewPending) {
                        Button(
                            onClick = viewModel::reviewDetail,
                            enabled = online && !busy,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                        ) { Text("Marcar como revisado") }
                    }
                    OutlinedButton(
                        onClick = { archive = true },
                        enabled = online && !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                    ) { Text("Anular o archivar documento") }
                }
            }
        }
        state.detailRequest?.let { request ->
            item {
                val species = request.speciesIds.map { id ->
                    server?.species?.firstOrNull { it.speciesId == id }?.commonName
                        ?: state.species.firstOrNull { it.id == id }?.commonName ?: "Especie $id"
                }
                FieldPanel {
                    FieldSectionTitle("Datos de la inspección")
                    DetailRow("Lugar", listOf(request.lugar, exportValue("comuna", request.comuna), exportValue("placeType", request.placeType))
                        .filter(String::isNotBlank).joinToString(" · "))
                    if (request.latitude != null) DetailRow("Ubicación", "${request.latitude}, ${request.longitude}")
                    DetailRow("Fecha y hora", "${exportValue("eventDate", request.eventDate)} ${request.eventTime}".trim())
                    DetailRow("RUT del titular", request.rut)
                    DetailRow("Unidad inspeccionada", request.unit)
                    DetailRow("Herramienta", request.tool)
                    DetailRow("Medida administrativa", exportValue("adminMeasure", request.adminMeasure))
                    DetailRow("Clasificación", "CR: ${if (request.cr) "Sí" else "No"} · PR: ${if (request.pr) "Sí" else "No"}")
                    DetailRow("Especies", species.joinToString())
                    DetailRow("Fiscalizadores", request.inspectors.joinToString())
                    request.cometidoNumber?.let { DetailRow("Cometido", it) }
                    request.observations?.let { DetailRow("Observaciones", it) }
                    ReportSignature("Firma de la persona fiscalizada", request.signature.orEmpty(), editable = false) {}
                    server?.evidence.orEmpty().forEach { Text("Foto: ${it.fileName ?: it.id}") }
                }
            }
        }
        items(state.evidences.filter { it.status != "SUBIDO" }, key = { "foto-${it.id}" }) { evidence ->
            Text("${evidence.fileName} · ${if (evidence.status.startsWith("ERROR")) "Error de envío" else "Pendiente de envío"}")
            if (role == "FISCALIZADOR" && evidence.status == "ERROR" && item.status != "ANULADO") {
                OutlinedButton(onClick = { viewModel.checkEvidence(evidence) }, enabled = online && !busy) {
                    Text("Verificar o reemplazar foto")
                }
            }
        }
        state.evidenceToReplace?.let { evidence ->
            item {
                CameraEvidenceSection(
                    onEvidenceCaptured = { uri, name, size, hash ->
                        viewModel.addLocalEvidence(evidence.draftId, UUID.randomUUID().toString(), name, "image/jpeg", size, hash,
                            Instant.now().toString(), uri.toString(), replaces = evidence.id)
                    },
                    onDismiss = viewModel::dismissEvidenceReplacement,
                )
            }
        }
        item {
            HorizontalDivider()
            Text("Historial", style = MaterialTheme.typography.titleMedium)
            if (server?.history.isNullOrEmpty() && state.localHistory.isEmpty()) Text("No hay versiones guardadas en este dispositivo.")
        }
        items(state.localHistory) { edit ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${if (edit.pending) "Edición local pendiente" else "Edición local"} · ${edit.author} · ${inspectionTimestamp(edit.timestamp)}",
                    style = MaterialTheme.typography.titleSmall)
                edit.changes.forEach { Text("${it.field}: ${it.before.ifBlank { "—" }} → ${it.after.ifBlank { "—" }}") }
                edit.reason?.let { Text("Motivo: $it") }
            }
        }
        items(server?.history.orEmpty().sortedByDescending { it.version }) { entry ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Versión ${entry.version} · ${inspectionHistoryAction(entry.action)} · ${entry.changedBy} · ${inspectionTimestamp(entry.changedAt)}",
                    style = MaterialTheme.typography.titleSmall)
                if (entry.changes.isNotBlank()) Text(entry.changes)
                entry.reason?.let { Text("Motivo: $it") }
            }
        }
    }
    if (archive) AlertDialog(
        onDismissRequest = { archive = false },
        title = { Text("Anular/Archivar documento") },
        text = { OutlinedTextField(reason, { reason = it }, label = { Text("Motivo") }, modifier = Modifier.fillMaxWidth()) },
        confirmButton = {
            Button(onClick = { viewModel.archiveDetail(reason); archive = false }, enabled = reason.trim().length in 1..500) {
                Text("Confirmar anulación")
            }
        },
        dismissButton = { TextButton(onClick = { archive = false }) { Text("Cancelar") } },
    )
}

private fun inspectionHistoryAction(action: String) = when (action) {
    "CREATED" -> "Alta"
    "UPDATED" -> "Edición"
    "CRITICAL_UPDATED" -> "Edición crítica"
    "REVIEWED" -> "Revisión"
    "ARCHIVED" -> "Anulación"
    "FINALIZED" -> "Cierre"
    "EVIDENCE_ADDED" -> "Foto agregada"
    "FOLIO_RECONCILED" -> "Folio conciliado"
    else -> action
}
