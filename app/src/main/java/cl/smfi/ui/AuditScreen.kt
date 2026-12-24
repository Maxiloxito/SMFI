package cl.smfi.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import cl.smfi.SmfiApplication
import cl.smfi.data.api.AuditEventResponse
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.ExportRepository
import cl.smfi.data.export.ExportTable
import cl.smfi.data.export.TabularExport
import cl.smfi.data.repository.AuditCriteria
import cl.smfi.data.repository.AuditDocumentRef
import cl.smfi.data.repository.AuditInspectionDocument
import cl.smfi.data.repository.AuditPageView
import cl.smfi.data.repository.AuditTimeline
import cl.smfi.data.repository.AuditTrail
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.auditInspectionDocument
import cl.smfi.data.repository.auditIntegrity
import cl.smfi.data.repository.displayId
import cl.smfi.data.repository.documentRef
import cl.smfi.data.repository.linkedInspection
import cl.smfi.data.repository.metadata
import cl.smfi.data.repository.pending
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AuditScreen(session: LocalSession, online: Boolean, onBack: () -> Unit) {
    if (session.role != "ADMINISTRADOR" || session.locked) return
    SecureCitationWindow()
    val context = LocalContext.current
    val app = context.applicationContext as SmfiApplication
    val container = app.container
    val trail = remember(app) { AuditTrail(container) }
    val exports = remember(app) { ExportRepository(app) }
    val scope = rememberCoroutineScope()
    var filters by remember(session.createdAt) { mutableStateOf(AuditCriteria()) }
    var applied by remember(session.createdAt) { mutableStateOf<AuditCriteria?>(null) }
    var timeline by remember(session.createdAt) { mutableStateOf<AuditTimeline?>(null) }
    var page by remember(session.createdAt) { mutableStateOf<AuditPageView?>(null) }
    var retained by remember(session.createdAt) { mutableStateOf<List<AuditEventResponse>>(emptyList()) }
    var selected by remember(session.createdAt) { mutableStateOf<AuditEventResponse?>(null) }
    var inspection by remember(session.createdAt) { mutableStateOf<AuditInspectionDocument?>(null) }
    var external by remember(session.createdAt) { mutableStateOf<AuditDocumentRef?>(null) }
    var filterPanel by remember(session.createdAt) { mutableStateOf(true) }
    var message by remember(session.createdAt) { mutableStateOf<String?>(null) }
    var notice by remember(session.createdAt) { mutableStateOf<String?>(null) }
    var lastSync by remember(session.createdAt) { mutableStateOf<String?>(null) }
    var work by remember(session.createdAt) { mutableStateOf<Job?>(null) }
    var busy by remember(session.createdAt) { mutableStateOf(false) }

    fun perform(block: suspend () -> Unit) {
        work?.cancel()
        busy = true
        message = null
        notice = null
        work = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: DateTimeException) {
                message = "Ingresa fechas válidas en formato DD/MM/AAAA o AAAA-MM-DD."
            } catch (e: Exception) {
                message = e.message?.takeIf { e is IllegalArgumentException || e is IllegalStateException }
                    ?: "No se pudo completar la acción de auditoría."
            } finally {
                busy = false
            }
        }
    }

    suspend fun load(criteria: AuditCriteria, existing: AuditTimeline? = null, number: Int = 1) {
        try {
            val source = existing ?: trail.timeline(session, criteria, online, retained)
            val next = source.page(number)
            trail.searched(session, criteria, next)
            timeline = source
            applied = criteria
            page = next
            if (!next.partial) retained = (retained + source.retainRows()).distinctBy { it.id }.takeLast(1000)
            selected = null
            filterPanel = false
            if (online && !next.partial) exports.flushAudit(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { trail.searchFailed(session, criteria, online) }
            throw e
        }
        lastSync = container.syncRepository.lastAuditSync(session.userId, session.deviceId)
    }

    LaunchedEffect(online, session.createdAt) {
        lastSync = container.syncRepository.lastAuditSync(session.userId, session.deviceId)
        applied?.let { criteria ->
            page = null
            selected = null
            inspection = null
            external = null
            perform { load(criteria) }
        }
    }

    fun back() {
        when {
            external != null -> external = null
            inspection != null -> inspection = null
            selected != null -> {
                selected = null
                message = null
                notice = null
            }
            else -> onBack()
        }
    }
    BackHandler(onBack = ::back)

    fun openDocument(ref: AuditDocumentRef) = perform {
        val current = trail.active(session)
        if (ref.type == "INSPECCION") {
            inspection = auditInspectionDocument(container, current, ref, online)
        } else {
            val id = ref.uuid ?: container.fieldReports.visible(current.userId, current.deviceId, ref.type)
                .firstOrNull { it.folio == ref.folio }?.documentId
            external = ref.copy(uuid = requireNotNull(id) { "El documento no está disponible para esta sesión." })
        }
    }

    fun export(format: ExportFormat, row: AuditEventResponse? = null) = perform {
        val criteria = checkNotNull(applied)
        val source = if (row != null) AuditPageView(listOf(row), 1, false, page?.partial != false || !online)
            else checkNotNull(timeline).all()
        val download = exports.exportTable(session, auditReport(criteria, source.rows, format, row?.displayId), format, source.partial)
        notice = "${download.name} guardado en Descargas · ${download.count} eventos."
        if (online && !source.partial) exports.flushAudit(session)
    }

    external?.let { ref ->
        if (ref.type == "TRANSCRIPCION") OcrScreen(session, online, onBack = { external = null }, initialId = ref.uuid)
        else FieldReportScreen(session, online, ref.type, ref.uuid) { external = null }
        return
    }
    inspection?.let {
        AuditInspectionView(it, onBack = ::back)
        return
    }

    val detail = selected
    val currentPage = page
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            FieldScreenHeader(if (detail == null) "Auditoría" else "Detalle del evento", ::back)
            if (currentPage?.partial == true) {
                FieldNotice("Vista parcial (sin conexión) · Última sincronización: " +
                    (lastSync?.let(::inspectionTimestamp) ?: "sin registro"))
            }
            message?.let { FieldNotice(it, error = true) }
            notice?.let { FieldNotice(it) }
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (detail == null) {
            item {
                if (applied != null) {
                    OutlinedButton(
                        onClick = { filterPanel = !filterPanel },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                    ) { Text(if (filterPanel) "Ocultar filtros" else "Cambiar filtros") }
                }
                if (filterPanel) AuditFilters(filters, { filters = it }, busy) {
                    perform {
                        val criteria = filters.normalized()
                        load(criteria)
                    }
                } else applied?.let { criteria ->
                    FieldPanel {
                        FieldSectionTitle("Filtros aplicados")
                        criteria.labels().forEach { (key, value) -> Text("$key · $value") }
                    }
                }
            }
            if (currentPage != null) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FieldSectionTitle("Eventos")
                        Text("Página ${currentPage.number} · ${currentPage.rows.size} eventos")
                        AuditExportButtons(!busy, onExport = { export(it) })
                    }
                    if (currentPage.rows.isEmpty()) Text("No se encontraron eventos.")
                }
                items(currentPage.rows, key = { it.id }) { row ->
                    FieldPanel(
                        modifier = Modifier.fillMaxWidth().clickable(
                            enabled = !busy, onClickLabel = "Ver detalle del evento", role = Role.Button,
                        ) {
                            perform {
                                selected = trail.detail(session, row, online)
                                if (online && row.pending) exports.flushAudit(session)
                            }
                        },
                    ) {
                        Text(auditActionLabel(row.action), style = MaterialTheme.typography.titleMedium)
                        Text("${inspectionTimestamp(row.timestamp)} · ${row.userId} (${row.role.ifBlank { "sin rol" }})")
                        Text("${row.module} · ${row.objectRef ?: "Sin referencia"}")
                        Text("${auditResult(row)} · ${auditOrigin(row)} · ${auditIntegrity(row)}")
                        if (row.pending || row.consolidated) Text(if (row.pending) "En cola" else "Consolidado")
                        else if (row.locallyAcknowledged) Text("Envío confirmado")
                        Text("Ver detalle", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !busy && currentPage.number > 1,
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                            onClick = { perform { load(checkNotNull(applied), timeline, currentPage.number - 1) } },
                        ) { Text("Anterior") }
                        OutlinedButton(
                            enabled = !busy && currentPage.hasNext,
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                            onClick = { perform { load(checkNotNull(applied), timeline, currentPage.number + 1) } },
                        ) { Text("Siguiente") }
                    }
                }
            }
        } else {
            item { AuditEventDetails(detail) }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("ID de evento", detail.displayId))
                        notice = "ID de evento copiado."
                    }) { Text("Copiar ID de evento") }
                    detail.documentRef()?.let { ref ->
                        OutlinedButton(
                            enabled = !busy, onClick = { openDocument(ref) }, modifier = Modifier.heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                        ) { Text("Abrir documento") }
                    }
                    detail.linkedInspection()?.let { ref ->
                        OutlinedButton(
                            enabled = !busy, onClick = { openDocument(ref) }, modifier = Modifier.heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                        ) { Text("Abrir inspección vinculada") }
                    }
                    AuditExportButtons(!busy, onExport = { export(it, detail) })
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AuditFilters(filters: AuditCriteria, change: (AuditCriteria) -> Unit, busy: Boolean, search: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    FieldPanel {
        FieldSectionTitle("Buscar eventos")
        AuditField(filters.objectRef, { change(filters.copy(objectRef = it)) }, "Folio o ID")
        TextButton(
            onClick = { expanded = !expanded }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(if (expanded) "Ocultar filtros adicionales" else "Más filtros") }
        if (expanded) {
            Text("Fechas en formato DD/MM/AAAA o AAAA-MM-DD.", style = MaterialTheme.typography.bodyMedium)
            AuditField(filters.from, { change(filters.copy(from = it)) }, "Desde")
            AuditField(filters.to, { change(filters.copy(to = it)) }, "Hasta")
            AuditField(filters.user, { change(filters.copy(user = it)) }, "Usuario", KeyboardType.Email)
            AuditField(filters.action, { change(filters.copy(action = it)) }, "Código de acción")
            AuditField(filters.module, { change(filters.copy(module = it)) }, "Módulo")
            Text("Resultado", style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(null to "Todos", "SUCCESS" to "Éxito", "FAILURE" to "Error").forEach { (value, label) ->
                    val active = value == filters.result
                    val onClick = { change(filters.copy(result = if (active) null else value)) }
                    if (active) Button(
                        onClick = onClick, modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
                    ) { Text(label) }
                    else OutlinedButton(
                        onClick = onClick, modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small,
                    ) { Text(label) }
                }
            }
            OutlinedButton(
                onClick = { change(filters.copy(ascending = !filters.ascending)) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) {
                Text(if (filters.ascending) "Más antiguos primero" else "Más recientes primero")
            }
        }
        Button(
            enabled = !busy, onClick = search,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = MaterialTheme.shapes.small,
        ) { Text("Buscar") }
    }
}

@Composable
private fun AuditField(value: String?, onChange: (String) -> Unit, label: String, keyboard: KeyboardType = KeyboardType.Text) {
    OutlinedTextField(value.orEmpty(), onChange, modifier = Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = keyboard))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AuditExportButtons(enabled: Boolean, onExport: (ExportFormat) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ExportFormat.entries.forEach { format ->
            OutlinedButton(
                enabled = enabled, onClick = { onExport(format) }, modifier = Modifier.heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Exportar ${format.name}") }
        }
    }
}

@Composable
private fun AuditEventDetails(row: AuditEventResponse) {
    SelectionContainer {
        FieldPanel {
            Text("Evento ${row.displayId}", style = MaterialTheme.typography.titleMedium)
            if (!row.pending) row.clientEventId?.let { Text("ID de dispositivo · $it") }
            Text("${inspectionTimestamp(row.timestamp)} · ${row.timestamp}")
            Text("Cuenta · ${row.userId} (${row.role.ifBlank { "sin rol" }})")
            Text(auditActionLabel(row.action))
            Text("Código de acción · ${row.action}")
            Text("Módulo · ${row.module}")
            row.objectRef?.let { Text("Objeto · $it") }
            Text("${auditResult(row)} · ${auditOrigin(row)}")
            if (row.pending || row.consolidated) Text(if (row.pending) "En cola" else "Consolidado")
            Text("Dispositivo · ${row.deviceId.ifBlank { "sin registro" }}")
            Text("Versión de app · ${row.appVersion.ifBlank { "sin registro" }}")
            Text(auditIntegrity(row), style = MaterialTheme.typography.titleMedium)
            row.hash?.let { Text("Hash · $it") }
            if (!row.pending) Text("Hash anterior · ${row.prevHash?.ifBlank { "inicio de cadena" } ?: "sin registro"}")
            row.metadata()?.forEach { (key, value) -> Text("$key · $value") }
        }
    }
}

@Composable
private fun AuditInspectionView(document: AuditInspectionDocument, onBack: () -> Unit) {
    val item = document.item
    val request = document.request
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            FieldScreenHeader(item.folio.ifBlank { "Detalle de inspección" }, onBack)
            Text(item.documentId)
            Text("${inspectionStatus(item.status)} · ${if (item.local) "Local" else "Servidor"}")
            Text("Lugar · ${request.lugar} · ${request.comuna} · ${request.placeType}")
            Text("Fecha y hora · ${request.eventDate} ${request.eventTime}")
            Text("RUT · ${request.rut}")
            Text("Unidad · ${request.unit}")
            Text("Herramienta · ${request.tool}")
            Text("Medida · ${request.adminMeasure}")
            Text("CR ${if (request.cr) "Sí" else "No"} · PR ${if (request.pr) "Sí" else "No"}")
            Text("Especies · ${request.speciesIds.joinToString { id ->
                document.server?.species?.firstOrNull { it.speciesId == id }?.commonName ?: id.toString()
            }}")
            Text("Fiscalizadores · ${request.inspectors.joinToString()}")
            request.cometidoNumber?.let { Text("Cometido · $it") }
            request.observations?.let { Text("Observaciones · $it") }
            if (request.signature != null) Text("Firma registrada")
            document.server?.evidence.orEmpty().forEach { Text("Foto · ${it.fileName ?: it.id}") }
        }
    }
}

private val auditActions = mapOf(
    "INSPECTION_CREATED" to "Inspección creada", "INSPECTION_DRAFT_SAVED" to "Borrador guardado",
    "INSPECTION_UPDATED" to "Inspección actualizada", "INSPECTION_CRITICAL_CHANGE" to "Cambio crítico de inspección",
    "INSPECTION_CLOSED" to "Inspección cerrada", "INSPECTION_FINALIZED" to "Inspección cerrada",
    "INSPECTION_EVIDENCE_ADDED" to "Evidencia agregada", "INSPECTION_EVIDENCE_VIEWED" to "Evidencia consultada",
    "INSPECTION_VIEWED" to "Inspección consultada", "INSPECTION_SEARCHED" to "Búsqueda de inspecciones",
    "INSPECTION_REVIEWED" to "Inspección revisada", "INSPECTION_ARCHIVED" to "Inspección anulada",
    "INSPECTION_CONFLICT_RESOLVED" to "Conflicto resuelto", "INSPECTION_SYNC_STARTED" to "Sincronización iniciada",
    "INSPECTION_SYNC_FINISHED" to "Sincronización terminada",
    "SYNC_OPERATION_CONFLICT" to "Conflicto de sincronización", "SYNC_OPERATION_REJECTED" to "Envío rechazado",
    "SYNC_OPERATION_APPLIED" to "Cambio sincronizado", "SYNC_BATCH_APPLIED" to "Lote sincronizado",
    "SYNC_EVIDENCE_APPLIED" to "Foto sincronizada",
    "FOLIO_ASSIGNED" to "Folio asignado", "FOLIO_ASSIGN_REPLAYED" to "Folio asignado (reintento)",
    "FOLIO_RESERVED" to "Folios reservados", "FOLIO_RELEASED" to "Folios devueltos", "FOLIO_RECONCILED" to "Folio conciliado",
    "FOLIO_REMAPPED" to "Folio actualizado", "FOLIO_REMAPS_VIEWED" to "Bitácora de folios consultada",
    "LOGIN" to "Inicio de sesión", "LOGIN_FAILED" to "Inicio de sesión fallido", "LOGIN_BLOCKED" to "Inicio de sesión bloqueado",
    "LOGOUT" to "Cierre de sesión", "SESSION_STARTED" to "Sesión iniciada", "SESSION_RENEWED" to "Sesión renovada",
    "SESSION_EXPIRED" to "Sesión vencida", "SESSION_REVOKED" to "Sesión revocada", "REAUTH_FAILED" to "Reautenticación fallida",
    "BIOMETRIC_UNLOCK" to "Desbloqueo biométrico", "PASSWORD_CHANGED" to "Contraseña cambiada",
    "SERNA_PASS_CREATED" to "Serna Pass creado", "SERNA_PASS_UPDATED" to "Serna Pass actualizado",
    "SERNA_PASS_ROTATED" to "Serna Pass renovado", "SERNA_PASS_DISABLED" to "Serna Pass desactivado",
    "SERNA_PASS_LOGIN" to "Desbloqueo con Serna Pass", "SERNA_PASS_LOGIN_FAILED" to "Serna Pass incorrecto",
    "SERNA_PASS_LOCKED" to "Serna Pass bloqueado",
    "USER_CREATED" to "Cuenta creada", "USER_DISABLED" to "Cuenta desactivada", "USER_ENABLED" to "Cuenta activada",
    "ACCOUNT_LOCKED" to "Cuenta bloqueada", "ACCOUNT_DISABLED" to "Cuenta desactivada",
    "AUDIT_SEARCHED" to "Consulta de auditoría", "CLIENT_AUDIT_SEARCHED" to "Consulta de auditoría en el equipo",
    "AUDIT_EVENT_VIEWED" to "Evento de auditoría consultado", "AUDIT_EVENTS_INGESTED" to "Eventos del equipo recibidos",
    "CATALOG_DOWNLOADED" to "Catálogo descargado", "CLIENT_CATALOG_REFRESH" to "Catálogo actualizado en el equipo",
    "CATALOG_MUTATION_REJECTED" to "Cambio de catálogo rechazado", "SPECIES_CREATED" to "Especie creada",
    "SPECIES_SEARCHED" to "Búsqueda de especies", "SPECIES_VIEWED" to "Especie consultada",
    "BANS_SEARCHED" to "Búsqueda de vedas", "BAN_VIEWED" to "Veda consultada",
    "DOCUMENTS_EXPORTED" to "Documentos exportados", "CITATION_EXPORT_QUEUED" to "Exportación de citaciones en cola",
    "CITATION_EXPORT_READY" to "Exportación de citaciones lista", "CITACION_DELETE" to "Citación anulada o archivada",
    "CITACION_BUSQUEDA" to "Búsqueda de citaciones", "CITACION_IDENTIDAD_CONFIRMADA" to "Identidad confirmada",
    "CITACION_CORREO" to "Correo de citación en cola", "FIELD_REPORT" to "Informe de terreno",
    "CAPTURA_CREATE" to "Captura creada", "CAPTURA_UPDATE" to "Captura actualizada", "CAPTURA_HISTORIAL" to "Historial de capturas consultado",
    "OCR_REVIEWED" to "Transcripción revisada",
)

internal fun auditActionLabel(action: String) = auditActions[action]
    ?: if (listOf("COMETIDO_", "DESEMBARQUE_", "CITACION_").any(action::startsWith)) historyActionLabel(action) else action

private val auditUtcFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").withZone(ZoneOffset.UTC)

internal fun auditUtc(value: String): String = runCatching { auditUtcFormat.format(Instant.parse(value)) }.getOrDefault(value)

private fun auditResult(row: AuditEventResponse) = when (row.result) {
    "SUCCESS" -> "Éxito"
    "FAILURE" -> "Error"
    else -> row.result
}

private fun auditOrigin(row: AuditEventResponse) = if (row.origin == "ONLINE") "En línea" else "Desde la cola del equipo"

private fun auditReport(criteria: AuditCriteria, rows: List<AuditEventResponse>, format: ExportFormat, eventId: String?): TabularExport {
    val table = if (format == ExportFormat.PDF) {
        ExportTable(listOf("Fecha y hora (UTC)", "Usuario y rol", "Acción y módulo", "Objeto", "Resultado y origen", "Integridad"),
            rows.map { row ->
                listOf(auditUtc(row.timestamp), "${row.userId} (${row.role})", "${auditActionLabel(row.action)} / ${row.module}", row.objectRef.orEmpty(),
                    "${auditResult(row)} / ${auditOrigin(row)}", auditIntegrity(row))
            })
    } else {
        ExportTable(listOf("ID evento", "ID en dispositivo", "Fecha y hora UTC", "Usuario", "Rol", "Acción", "Módulo", "Objeto",
            "Resultado", "Origen", "Dispositivo", "Versión de app", "Hash", "Hash anterior", "Integridad", "Estado", "Metadatos"),
            rows.map { row ->
                listOf(row.displayId, row.clientEventId.orEmpty(), row.timestamp, row.userId, row.role, row.action, row.module,
                    row.objectRef.orEmpty(), row.result, row.origin, row.deviceId, row.appVersion, row.hash.orEmpty(), row.prevHash.orEmpty(),
                    auditIntegrity(row), if (row.pending) "PENDIENTE" else if (row.consolidated) "CONSOLIDADO" else "APLICADO",
                    row.detailsJson.orEmpty())
            })
    }
    val filters = criteria.labels() + if (eventId == null) emptyMap() else mapOf("Evento" to eventId)
    return TabularExport("AUDITORIA", "Auditoría", filters, listOf(table), rows.size)
}
