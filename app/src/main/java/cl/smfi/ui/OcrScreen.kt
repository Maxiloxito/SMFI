package cl.smfi.ui

import android.graphics.ImageDecoder
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cl.smfi.BuildConfig
import cl.smfi.SmfiApplication
import cl.smfi.data.api.FIELD_OCR
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.data.export.ExportDownload
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.ExportRepository
import cl.smfi.data.ocr.*
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.SyncRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.nio.ByteBuffer

@Composable
internal fun OcrScreen(session: LocalSession, online: Boolean, onBack: () -> Unit, initialId: String? = null) {
    SecureCitationWindow()
    val app = LocalContext.current.applicationContext as SmfiApplication
    val scope = rememberCoroutineScope()
    val sync by app.container.syncRepository.syncState.collectAsState()
    var selected by remember(initialId) { mutableStateOf(initialId) }
    var works by remember { mutableStateOf<List<OcrWork>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    LaunchedEffect(selected, sync) {
        if (selected == null) works = app.container.ocr.works(session)
    }
    selected?.let { id ->
        key(id) { OcrWorkScreen(app, session, online, id) { if (initialId != null) onBack() else selected = null } }
        return
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FieldScreenHeader("Escaneo con OCR", onBack, "Digitaliza páginas impresas o manuscritas.")
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Button(
                    enabled = !creating,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.small,
                    onClick = {
                        creating = true
                        scope.launch {
                            try {
                                selected = app.container.ocr.create(session).id
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                message = "No se pudo iniciar la transcripción. Vuelve a intentarlo."
                            } finally {
                                creating = false
                            }
                        }
                    },
                ) { Text(if (creating) "Abriendo transcripción…" else "Transcribir informe físico") }
            }
            message?.let { error -> item { InspectionMessage(error, error = true) } }
            item { FieldSectionTitle("Transcripciones guardadas") }
            if (works.isEmpty()) item {
                FieldPanel { Text("Aquí aparecerán los borradores y los informes revisados.") }
            }
            items(works, key = { it.id }) { work ->
                OutlinedCard(
                    onClick = { selected = work.id },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            work.title.ifBlank { "Informe del ${inspectionTimestamp(work.createdAt)}" },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        val pageCount = if (work.pages.size == 1) "1 página" else "${work.pages.size} páginas"
                        Text("$pageCount · ${if (work.submitted) "Revisado" else "En preparación"}")
                        Text("Abrir informe", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OcrWorkScreen(app: SmfiApplication, session: LocalSession, online: Boolean, workId: String, onBack: () -> Unit) {
    val repo = app.container.ocr
    val scope = rememberCoroutineScope()
    val exports = remember(app) { ExportRepository(app) }
    val sync by app.container.syncRepository.syncState.collectAsState()
    var stored by remember { mutableStateOf<OcrWork?>(null) }
    var editing by remember { mutableStateOf<OcrWork?>(null) }
    var syncLabel by remember { mutableStateOf("") }
    var canReopen by remember { mutableStateOf(false) }
    var linkReference by remember { mutableStateOf("") }
    var reviewed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var replace by remember { mutableStateOf<String?>(null) }
    var cropPage by remember { mutableStateOf<OcrPage?>(null) }
    var removePage by remember { mutableStateOf<OcrPage?>(null) }
    var resolveRemote by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var file by remember { mutableStateOf<ExportDownload?>(null) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var options by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var remote by remember { mutableStateOf<JsonObject?>(null) }
    var preview by remember { mutableStateOf<EvidencePreview?>(null) }

    suspend fun refresh() {
        stored = repo.read(session, workId)
        val report = stored?.takeIf { it.submitted }?.let { repo.report(session, workId) }
        canReopen = report?.let { it.canRepair && it.version == 0 } == true
        syncLabel = when {
            report?.lastError != null -> report.lastError
            report != null && !report.pending && report.closed -> "Sincronizado"
            stored?.submitted == true -> "Listo para sincronizar"
            else -> ""
        }.orEmpty()
        loaded = true
    }
    fun run(task: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                task()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IllegalArgumentException) {
                error = failure.message
            } catch (_: Exception) {
                error = "No se pudo completar la acción. El trabajo guardado permanece disponible."
            } finally {
                busy = false
            }
        }
    }
    suspend fun readPage(work: OcrWork, page: OcrPage): ByteArray = repo.image(session, work, page.processed)
    LaunchedEffect(workId, sync) {
        if (!busy && editing == null) refresh()
    }
    LaunchedEffect(loaded, workId, online) {
        remote = if (loaded && stored == null && online) try {
            repo.remoteDocument(session, workId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } else null
    }
    LaunchedEffect(editing != null) {
        if (editing != null) suggestions = app.container.catalogRepository.getActiveSpecies().map { it.commonName } +
            app.container.catalogRepository.getLocations().map { it.name }
    }
    LaunchedEffect(editing != null, linkReference) {
        if (editing != null) options = repo.linkOptions(session, linkReference)
    }
    fun back() {
        if (busy) return
        when {
            camera -> camera = false
            editing != null -> run {
                stored = repo.update(session, checkNotNull(editing))
                editing = null
                reviewed = false
                notice = "Revisión guardada como borrador."
            }
            else -> onBack()
        }
    }
    BackHandler { back() }
    val work = stored
    if (camera && work != null) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ModuleHeader("Capturar página", ::back)
            Text("Alinea los bordes con el encuadre. Evita reflejos y mantén la cámara quieta hasta que el texto se vea nítido.")
            CameraEvidenceSection(onEvidenceCaptured = { _, _, _, _ -> }, onDismiss = { camera = false },
                onPrivatePhoto = { bytes ->
                    camera = false
                    val target = replace
                    replace = null
                    run { stored = repo.capture(session, work, bytes, target) }
                })
        }
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ModuleHeader(if (editing == null) "Transcripción" else "Revisar transcripción", ::back)
        if (busy || !loaded) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { InspectionMessage(it, error = true) }
        notice?.let { InspectionMessage(it) }
        if (work == null) {
            val document = remote
            if (document != null) {
                RemoteOcrDetails(document, busy) { evidenceId, name ->
                    run {
                        val bytes = app.container.fieldReports.evidenceBytes(session, FIELD_OCR, workId, evidenceId)
                        preview = EvidencePreview(name, "image/jpeg", bytes)
                    }
                }
                preview?.let { FieldEvidencePreview(it) { preview = null } }
            } else if (loaded) Text("La transcripción no está disponible para esta sesión.")
            return
        }
        val draft = editing
        when {
            draft != null -> {
                OcrReview(draft, reviewed, busy, suggestions, linkReference, { linkReference = it },
                    options,
                    loadPage = { readPage(draft, it) }, onChange = { editing = it; reviewed = false }, onReviewed = { reviewed = it },
                    resolve = {
                        run {
                            val link = repo.resolveLink(session, linkReference, online)
                            editing = draft.copy(linkDocumentId = link.documentId, linkFolio = link.folio)
                            reviewed = false
                        }
                    }, mapFields = {
                        run { editing = repo.mapReviewedText(draft); reviewed = false }
                    })
                Button(
                    enabled = !busy && reviewed,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.small,
                    onClick = {
                        run {
                            stored = repo.submit(session, draft, reviewed)
                            editing = null
                            reviewed = false
                            notice = "Informe revisado y guardado."
                            if (online) app.container.syncRepository.syncAll(session.userId, session.deviceId, session.token, BuildConfig.VERSION_NAME, scope, "OCR")
                            refresh()
                        }
                    },
                ) { Text("Confirmar y guardar informe") }
                OutlinedButton(
                    onClick = ::back,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.small,
                ) { Text("Guardar como borrador") }
            }
            work.submitted -> {
                FieldPanel {
                    FieldSectionTitle(work.title.ifBlank { "Informe transcrito" })
                    Text(syncLabel, fontWeight = FontWeight.SemiBold)
                    work.linkFolio?.let { Text("Inspección vinculada · $it") }
                    work.fields.forEach { (field, value) -> Text("$field · $value") }
                    work.freeText.takeIf(String::isNotBlank)?.let { Text("Texto libre\n$it") }
                }
                work.pages.forEachIndexed { index, page ->
                    FieldPanel {
                        Text("Página ${index + 1}", style = MaterialTheme.typography.titleMedium)
                        Text(pageLabel(page))
                        OcrThumbnail(page.processed.file, Modifier.width(136.dp), load = { readPage(work, page) })
                        page.correctedText.takeIf(String::isNotBlank)?.let { Text(it) }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (format in ExportFormat.entries) {
                        val id = work.exportRequests[format.name]
                        val ready = id != null && repo.isReady(session, id)
                        OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small, onClick = {
                            run {
                                when {
                                    ready -> file = exports.exportOcr(session, work, format, id)
                                    online && syncLabel == "Sincronizado" -> file = exports.exportOcr(session, work, format)
                                    else -> {
                                        stored = repo.deferExport(session, work, format.name)
                                        notice = "${format.name} en cola. Se preparará cuando se sincronice la transcripción."
                                    }
                                }
                            }
                        }) { Text(if (ready) "Guardar ${format.name}" else if (online) "Exportar ${format.name}" else "Solicitar ${format.name}") }
                    }
                }
                if (canReopen) OutlinedButton(enabled = !busy, onClick = {
                    run {
                        stored = repo.reopenRejected(session, work.id)
                        notice = "Revisión disponible. Corrige el motivo del rechazo y vuelve a guardar."
                    }
                }) { Text("Corregir informe rechazado") }
                else if (online && syncLabel != "Sincronizado") TextButton(enabled = !busy, onClick = {
                    run {
                        app.container.syncRepository.syncAll(session.userId, session.deviceId, session.token, BuildConfig.VERSION_NAME, scope, "OCR_RETRY")
                        refresh()
                    }
                }) { Text("Reintentar sincronización") }
                file?.let { ExportDownloadSummary(it) { message -> error = message } }
            }
            else -> {
                FieldSectionTitle("Páginas del informe")
                if (work.pages.isEmpty()) {
                    FieldPanel { Text("Captura la primera página con la cámara para comenzar.") }
                }
                if (work.pages.size < OCR_MAX_PAGES) {
                    val openCamera = { replace = null; camera = true }
                    val label = if (work.pages.isEmpty()) "Capturar primera página" else "Añadir página"
                    if (work.pages.isEmpty()) Button(
                        onClick = openCamera,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        shape = MaterialTheme.shapes.small,
                    ) { Text(label) }
                    else OutlinedButton(
                        onClick = openCamera,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = MaterialTheme.shapes.small,
                    ) { Text(label) }
                }
                work.pages.forEachIndexed { index, page ->
                    key(page.id) {
                        FieldPanel {
                            Text("Página ${index + 1}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(pageLabel(page))
                            OcrThumbnail(page.processed.file, Modifier.width(136.dp), load = { readPage(work, page) })
                            if (page.qualityLow) InspectionMessage("Calidad baja. Ajusta la imagen o vuelve a capturar.")
                            OutlinedButton(
                                enabled = !busy,
                                onClick = { run { stored = repo.recognize(session, work, page, online) } },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = MaterialTheme.shapes.small,
                            ) { Text(if (page.status == "PENDING") "Leer texto" else "Reintentar lectura") }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = { cropPage = page },
                                    enabled = !busy,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Recortar") }
                                TextButton(
                                    onClick = { replace = page.id; camera = true },
                                    enabled = !busy,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Volver a capturar") }
                                TextButton(
                                    onClick = { removePage = page },
                                    enabled = !busy,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Quitar página") }
                            }
                            if (work.pages.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (index > 0) TextButton(
                                    enabled = !busy,
                                    onClick = { run { stored = repo.update(session, work.moved(index, index - 1)) } },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Mover arriba") }
                                if (index + 1 < work.pages.size) TextButton(
                                    enabled = !busy,
                                    onClick = { run { stored = repo.update(session, work.moved(index, index + 1)) } },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Mover abajo") }
                            }
                        }
                    }
                }
                if (work.pages.any { it.status in setOf("QUEUED", "WAITING_ENGINE") }) {
                    FieldPanel {
                        Text("OCR local no disponible. Puedes revisar el texto manualmente o autorizar el servicio institucional.")
                        OutlinedButton(
                            enabled = !busy,
                            onClick = { resolveRemote = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                        ) { Text(if (work.remoteConsent) "Administrar autorización de OCR remoto" else "Autorizar OCR institucional") }
                    }
                }
                if (work.pages.isNotEmpty()) Button(
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.small,
                    onClick = {
                        run {
                            var latest: OcrWork = work
                            for (page in work.pages.filter { it.status == "PENDING" }) {
                                latest = repo.recognize(session, latest, page, online)
                                stored = latest
                            }
                            linkReference = latest.linkFolio.orEmpty()
                            editing = latest
                            reviewed = false
                        }
                    },
                ) { Text("Revisar texto y campos") }
            }
        }
    }
    cropPage?.let { page ->
        CropPageDialog(page, load = { repo.image(session, work ?: error("Sin trabajo"), page.original) },
            onDismiss = { cropPage = null }, apply = { crop ->
                cropPage = null
                run { stored = repo.crop(session, checkNotNull(work), page, crop) }
            })
    }
    removePage?.let { page ->
        AlertDialog(onDismissRequest = { removePage = null }, title = { Text("Quitar página") },
            text = { Text("Se quitará la captura y el texto de esta página del trabajo.") },
            confirmButton = { TextButton(onClick = {
                removePage = null
                run { stored = repo.removePage(session, checkNotNull(work), page) }
            }) { Text("Quitar") } },
            dismissButton = { TextButton(onClick = { removePage = null }) { Text("Cancelar") } })
    }
    if (resolveRemote && work != null) AlertDialog(onDismissRequest = { resolveRemote = false },
        title = { Text("OCR institucional") },
        text = { Text("Las imágenes procesadas pendientes se enviarán únicamente al servicio institucional configurado. El envío requiere conexión segura. Si el servicio no está disponible, las páginas quedarán pendientes.") },
        confirmButton = { Button(onClick = {
            resolveRemote = false
            run {
                stored = repo.remoteConsent(session, work, !work.remoteConsent)
                if (online) {
                    repo.reconnect(session) { job, format, id -> exports.prepareOcr(session, job, ExportFormat.valueOf(format), id) }
                    refresh()
                }
            }
        }) { Text(if (work.remoteConsent) "Retirar autorización" else "Autorizar") } },
        dismissButton = { TextButton(onClick = { resolveRemote = false }) { Text("Cancelar") } })
}

@Composable
private fun RemoteOcrDetails(document: JsonObject, busy: Boolean, show: (Long, String) -> Unit) {
    val payload = document["payload"] as? JsonObject ?: return
    Text(document.field("folio"), style = MaterialTheme.typography.titleLarge)
    Text(payload.field("title").ifBlank { "Informe transcrito" })
    Text(inspectionStatus(document.field("status")))
    payload.field("linkFolio").takeIf(String::isNotBlank)?.let { Text("Inspección vinculada · $it") }
    val fields = (payload["fields"] as? JsonObject) ?: JsonObject(emptyMap())
    fields.keys.forEach { Text("$it · ${fields.field(it)}") }
    payload.field("freeText").takeIf(String::isNotBlank)?.let { Text("Texto libre\n$it") }
    val evidence = document.rows("evidence").associateBy { it.field("fileName") }
    payload.rows("pages").forEachIndexed { index, page ->
        Text("Página ${index + 1} · " + if (page.field("status") == "INCOMPLETE") "Transcripción incompleta" else "Revisada")
        Text(page.field("correctedText"))
        val photo = evidence["${page.field("id")}-original.jpg"]
        photo?.field("id")?.toLongOrNull()?.let { id ->
            TextButton(enabled = !busy, onClick = { show(id, "Página ${index + 1}") }) { Text("Abrir imagen original") }
        }
    }
}

@Composable
private fun OcrReview(
    draft: OcrWork, reviewed: Boolean, busy: Boolean, suggestions: List<String>, linkReference: String,
    onLinkReference: (String) -> Unit, options: Map<String, String>, loadPage: suspend (OcrPage) -> ByteArray, onChange: (OcrWork) -> Unit,
    onReviewed: (Boolean) -> Unit, resolve: () -> Unit, mapFields: () -> Unit,
) {
    Text("Corrige el texto y revisa los campos. Puedes guardar páginas con transcripción incompleta.")
    ReportField("Título del informe", draft.title) { onChange(draft.copy(title = it)) }
    draft.pages.forEachIndexed { index, page ->
        key(page.id) {
            FieldPanel {
                FieldSectionTitle("Página ${index + 1}")
                Text(pageLabel(page))
                OcrThumbnail(page.processed.file, Modifier.width(160.dp), load = { loadPage(page) })
                if (page.lowConfidence.isNotEmpty()) Text("Texto que necesita revisión", style = MaterialTheme.typography.titleMedium)
                page.lowConfidence.forEach { segment ->
                    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.errorContainer) {
                        Text(segment.text, Modifier.padding(8.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                    val value = segment.text.substringAfter(':').trim()
                    if (value.length >= 3) {
                        suggestions.firstOrNull { ocrKey(it).startsWith(ocrKey(value).take(4)) && !it.equals(value, true) }?.let { correction ->
                            TextButton(
                                onClick = {
                                    val text = page.correctedText.replaceFirst(value, correction)
                                    onChange(draft.replaceText(page.id, text))
                                },
                                enabled = !busy && page.correctedText.contains(value),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Usar «$correction»") }
                        }
                    }
                }
                OutlinedTextField(page.correctedText, { onChange(draft.replaceText(page.id, it)) }, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy, label = { Text("Texto corregido") }, minLines = 3)
                if (page.rawText.isNotBlank()) {
                    var showRaw by remember { mutableStateOf(false) }
                    TextButton(
                        onClick = { showRaw = !showRaw },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(if (showRaw) "Ocultar texto reconocido" else "Ver texto reconocido") }
                    if (showRaw) Text(page.rawText, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    FieldPanel {
        FieldSectionTitle("Datos del informe")
        OutlinedButton(
            onClick = mapFields,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("Completar campos desde el texto corregido") }
        for (field in ocrFields) ReportField(field, draft.fields[field].orEmpty()) { onChange(draft.copy(fields = draft.fields + (field to it))) }
        OutlinedTextField(draft.freeText, { onChange(draft.copy(freeText = it)) }, modifier = Modifier.fillMaxWidth(),
            label = { Text("Texto libre") }, enabled = !busy, minLines = 3)
    }
    FieldPanel {
        FieldSectionTitle("Inspección relacionada")
        ReportField("Folio o ID de la inspección", linkReference, onLinkReference)
        if (!busy && options.isNotEmpty()) ReportChoice("Inspecciones guardadas", draft.linkDocumentId.orEmpty(), options, onLinkReference)
        OutlinedButton(
            enabled = !busy && linkReference.isNotBlank(),
            onClick = resolve,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("Verificar y vincular") }
        draft.linkFolio?.let {
            Text("Inspección vinculada · $it")
            TextButton(
                enabled = !busy,
                onClick = { onChange(draft.copy(linkDocumentId = null, linkFolio = null)) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Quitar vínculo") }
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .toggleable(value = reviewed, enabled = !busy, role = Role.Checkbox, onValueChange = onReviewed)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(reviewed, onCheckedChange = null, enabled = !busy)
        Text("Revisé el texto y los datos de todas las páginas.", modifier = Modifier.weight(1f))
    }
}

@Composable
private fun CropPageDialog(page: OcrPage, load: suspend () -> ByteArray, onDismiss: () -> Unit, apply: (OcrCrop) -> Unit) {
    var crop by remember(page.id) { mutableStateOf(page.crop) }
    var advanced by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Recortar y enderezar") }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            OcrThumbnail(page.original.file, Modifier.fillMaxWidth(), crop, load)
            Text("Izquierda"); Slider(crop.left, { crop = crop.copy(left = it) }, valueRange = 0f..0.84f)
            Text("Derecha"); Slider(crop.right, { crop = crop.copy(right = it) }, valueRange = 0.16f..1f)
            Text("Arriba"); Slider(crop.top, { crop = crop.copy(top = it) }, valueRange = 0f..0.84f)
            Text("Abajo"); Slider(crop.bottom, { crop = crop.copy(bottom = it) }, valueRange = 0.16f..1f)
            TextButton(onClick = { advanced = !advanced }) { Text("Giro y perspectiva") }
            if (advanced) {
                Text("Giro (${crop.angle.toInt()}°)"); Slider(crop.angle, { crop = crop.copy(angle = it) }, valueRange = -180f..180f)
                Text("Perspectiva superior"); Slider(crop.topInset, { crop = crop.copy(topInset = it) }, valueRange = 0f..0.44f)
                Text("Perspectiva inferior"); Slider(crop.bottomInset, { crop = crop.copy(bottomInset = it) }, valueRange = 0f..0.44f)
            }
        }
    }, confirmButton = { Button(enabled = crop.valid(), onClick = { apply(crop) }) { Text("Aplicar recorte") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } })
}

@Composable
private fun OcrThumbnail(assetKey: String, modifier: Modifier, crop: OcrCrop? = null, load: suspend () -> ByteArray) {
    val bitmap by produceState<android.graphics.Bitmap?>(null, assetKey, crop?.angle) {
        val binary = try { load() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(binary))) { decoder, info, _ ->
                val ratio = 400f / maxOf(info.size.width, info.size.height)
                if (ratio < 1f) decoder.setTargetSize((info.size.width * ratio).toInt().coerceAtLeast(1), (info.size.height * ratio).toInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val angle = crop?.angle ?: 0f
            if (angle == 0f) image else android.graphics.Bitmap.createBitmap(image, 0, 0, image.width, image.height,
                android.graphics.Matrix().apply { postRotate(angle) }, true)
        }
    }
    val picture = bitmap
    if (picture != null) Box(modifier.aspectRatio(picture.width.toFloat() / picture.height)) {
        Image(picture.asImageBitmap(), "Página escaneada", Modifier.matchParentSize())
        if (crop != null && crop.valid()) Canvas(Modifier.matchParentSize()) {
            val x1 = crop.left * size.width
            val x2 = crop.right * size.width
            val y1 = crop.top * size.height
            val y2 = crop.bottom * size.height
            val upper = (x2 - x1) * crop.topInset
            val lower = (x2 - x1) * crop.bottomInset
            val corners = listOf(Offset(x1 + upper, y1), Offset(x2 - upper, y1), Offset(x2 - lower, y2), Offset(x1 + lower, y2))
            corners.forEachIndexed { i, point -> drawLine(Color.Cyan, point, corners[(i + 1) % corners.size], 3.dp.toPx()) }
        }
    }
}

private fun OcrWork.moved(from: Int, to: Int) = copy(pages = pages.toMutableList().apply { add(to, removeAt(from)) })
private fun OcrWork.replaceText(id: String, text: String) = copy(pages = pages.map { if (it.id == id) it.copy(correctedText = text) else it })

private fun pageLabel(page: OcrPage): String = when (page.status) {
    "COMPLETE" -> "Texto reconocido"
    "LOW_QUALITY" -> "Reconocida con calidad baja"
    "QUEUED", "WAITING_ENGINE" -> "Pendiente de transcripción"
    "INCOMPLETE" -> "Transcripción incompleta"
    else -> "Lista para leer"
}
