package cl.smfi.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cl.smfi.BuildConfig
import cl.smfi.SmfiApplication
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.field
import cl.smfi.data.api.fieldEvidenceLimit
import cl.smfi.data.api.fieldTerminalStates
import cl.smfi.data.api.rows
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.repository.FieldPhoto
import cl.smfi.data.repository.CitationAttachments
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.citationObject
import cl.smfi.data.repository.toInboxItem
import cl.smfi.data.repository.FieldReportError
import cl.smfi.data.repository.FieldMerge
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.repository.activationOptions
import cl.smfi.data.repository.cometidoOptions
import cl.smfi.data.repository.operationOptions
import cl.smfi.data.repository.vesselOptions
import cl.smfi.data.repository.citationLaws
import cl.smfi.data.repository.citationNotificationMethods
import cl.smfi.data.repository.citationNotificationRecipients
import cl.smfi.data.repository.citationSearchStates
import cl.smfi.data.repository.fieldReportChanges
import cl.smfi.data.repository.fieldReportErrors
import cl.smfi.data.repository.needsFieldUpdateReason
import cl.smfi.data.repository.normalizeFieldReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.call.body
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import java.time.LocalDate

@Composable
internal fun FieldReportScreen(
    session: LocalSession,
    online: Boolean,
    type: String,
    documentId: String?,
    prefill: (JsonObject) -> JsonObject = { it },
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as SmfiApplication).container
    val repository = container.fieldReports
    val scope = rememberCoroutineScope()
    val cometido = type == FIELD_COMETIDO
    val citation = type == FIELD_CITATION
    val capture = type == FIELD_CAPTURE
    if (citation) SecureCitationWindow()
    var report by remember { mutableStateOf<FieldReport?>(null) }
    var payload by remember { mutableStateOf(JsonObject(emptyMap())) }
    var species by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var speciesRows by remember { mutableStateOf<List<CatalogSpeciesEntity>>(emptyList()) }
    var areas by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var sites by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var vessels by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var sources by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var sourceFilter by remember { mutableStateOf("") }
    var people by remember { mutableStateOf<Map<String, JsonObject>>(emptyMap()) }
    var regulatory by remember { mutableStateOf<JsonObject?>(null) }
    var catalogWarning by remember { mutableStateOf<String?>(null) }
    var reason by remember { mutableStateOf("") }
    var photos by remember { mutableStateOf<List<FieldPhoto>>(emptyList()) }
    var editing by remember { mutableStateOf(documentId == null) }
    var repair by remember { mutableStateOf(false) }
    var repairTarget by remember { mutableStateOf<FieldReport?>(null) }
    var conflict by remember { mutableStateOf<FieldMerge?>(null) }
    var busy by remember { mutableStateOf(false) }
    var camera by remember { mutableStateOf(false) }
    var replacePhoto by remember { mutableStateOf<Long?>(null) }
    var showExport by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf<Boolean?>(null) }
    var confirmArchive by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var archiveReason by remember { mutableStateOf("") }
    var archiveInstead by remember { mutableStateOf(false) }
    var identity by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<EvidencePreview?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var validation by remember { mutableStateOf<List<FieldReportError>>(emptyList()) }
    var autosaving by remember { mutableStateOf(documentId == null) }
    var initialPayload by remember { mutableStateOf<JsonObject?>(null) }
    val scroll = rememberScrollState()

    fun show(current: FieldReport) {
        report = current
        payload = current.payload
    }

    fun change(next: JsonObject) {
        payload = next
        validation = emptyList()
    }

    fun run(task: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is IllegalStateException || e is IllegalArgumentException) e.message
                    else "No se pudo completar la acción. Revisa la conexión y vuelve a intentar."
            } finally {
                busy = false
            }
        }
    }

    suspend fun syncThenRefresh() {
        val current = report ?: return
        if (!online) return
        container.syncRepository.syncAll(session.userId, session.deviceId, session.token, BuildConfig.VERSION_NAME, scope, "GUARDADO")
        val device = repository.detail(session, type, current.documentId) ?: return
        if (!device.pending && device.version > 0) {
            try {
                repository.refreshOne(session.userId, type, device.documentId, session.token)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "Se muestran los datos guardados en este dispositivo."
            }
        }
        repository.detail(session, type, current.documentId)?.let(::show)
    }

    LaunchedEffect(session.userId, type, documentId) {
        run {
            if (documentId == null) {
                val created = repository.create(session, type, online)
                show(created)
                val initial = created.payload.withField("eventDate", LocalDate.now().toString())
                change(prefill(if (citation) initial.withField("issuedDate", LocalDate.now().toString())
                    .withField("officerName", session.fullName) else initial))
                initialPayload = payload
            } else {
                repository.detail(session, type, documentId)?.let(::show)
                if (online && (report == null || (report?.version ?: 0) > 0)) {
                    try {
                        repository.refreshOne(session.userId, type, documentId, session.token)
                        repository.detail(session, type, documentId)?.let(::show)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        notice = "Se muestran los datos guardados en este dispositivo."
                    }
                }
                report?.let { repository.audit(session, it, "VIEW") }
            }
        }
    }

    LaunchedEffect(session.userId, type, online) {
        if (cometido || citation) return@LaunchedEffect
        val catalogs = container.catalogRepository
        container.database.catalogMetadataDao().observe().collect {
            try {
                speciesRows = catalogs.getActiveSpecies()
                species = speciesRows.associate { row ->
                    row.id.toString() to if (capture) "${row.commonName} · ${row.scientificName}" else row.commonName
                }
                areas = container.database.catalogTerritorialDao().all()
                    .filter { row -> row.source == "UNIDADES_TERRITORIALES" }.associate { row -> row.code to row.name }
                val master = catalogs.getLocations()
                val locations = master.filter { row -> row.level in setOf("PUERTO", "LUGAR", "CALETA") }
                val plants = master.filter { row -> row.level == "PLANTA" }.groupBy { row -> row.parentCode }
                val officialSites = locations.flatMap { location ->
                    val associated = plants[location.code].orEmpty().map { plant -> plant.name }.ifEmpty { listOf("") }
                    associated.map { plant ->
                        buildJsonObject {
                            put("landingPlace", location.name)
                            put("areaCode", location.parentCode?.takeIf { it in areas }.orEmpty())
                            put("plant", plant)
                        }
                    }
                }
                sites = officialSites + repository.visible(session.userId, session.deviceId, type).map { row -> row.payload }
                val stale = listOf("ESPECIES", "VEDAS", "PUERTOS", "UNIDADES_TERRITORIALES").any { name -> catalogs.isCatalogStale(name) }
                val date = catalogs.getSpeciesCatalogUpdatedAt()?.let(::inspectionTimestamp) ?: "sin registro"
                catalogWarning = if (stale) "Catálogos desactualizados. Última descarga de especies: $date" else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                catalogWarning = "No se pudieron leer los catálogos locales."
            }
        }
    }

    LaunchedEffect(session.userId, type, online, sourceFilter) {
        if (!capture && !citation) return@LaunchedEffect
        try {
            val inspections = container.inspectionRepository
            if (sourceFilter.isNotBlank()) delay(250)
            val filter = InspectionFilters(documentType = "INSPECCION", q = sourceFilter.trim().takeIf(String::isNotBlank))
            val central = if (!online) null else try {
                inspections.inboxPage(session.userId, session.token, filter, 1).items.map { it.toInboxItem() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val rows = inspections.inbox(session.userId, session.deviceId, filter, central)
                .filter { it.status !in fieldTerminalStates }
            sources = if (citation) rows.associate { it.documentId to "${it.folio} · ${it.lugar}" } else {
                if (sourceFilter.isBlank()) {
                    vessels = try { repository.captureVessels(session, online) } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        repository.captureVessels(session, false)
                    }
                }
                val landings = repository.visible(session.userId, session.deviceId, FIELD_LANDING)
                rows.associate { "INSPECCION/${it.documentId}" to "${it.folio} · ${it.lugar}" } +
                    landings.filter { it.status !in fieldTerminalStates && (it.folio.contains(sourceFilter, true) ||
                        it.payload.field("vesselName").contains(sourceFilter, true) || it.payload.field("landingPlace").contains(sourceFilter, true)) }
                        .associate { "CONTROL_DESEMBARQUE/${it.documentId}" to "${it.folio} · ${it.payload.field("vesselName")}" }
            }
            if (citation && session.role == "FISCALIZADOR") {
                people = repository.visible(session.userId, session.deviceId, type)
                    .map { it.payload.citationObject("offender") }.filter { it.field("address").isNotBlank() && it.field("rut").isNotBlank() }
                    .associateBy { it.field("rut") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            notice = "No se pudieron cargar todos los documentos de origen."
        }
    }

    LaunchedEffect(payload, editing, autosaving) {
        val id = report?.documentId ?: return@LaunchedEffect
        if (!autosaving || !editing || initialPayload == null || payload == initialPayload) return@LaunchedEffect
        delay(800)
        try {
            repository.autosave(session, id, payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            notice = "No se pudo guardar automáticamente. Guarda el borrador antes de salir."
        }
    }

    LaunchedEffect(capture, editing, payload) {
        if (!capture || !editing) {
            regulatory = null
            return@LaunchedEffect
        }
        delay(250)
        regulatory = repository.withVedaWarnings(type, normalizeFieldReport(type, payload), session, report?.documentId)
    }

    LaunchedEffect(online, editing, report?.documentId) {
        if (editing) return@LaunchedEffect
        val id = report?.documentId ?: return@LaunchedEffect
        container.syncRepository.syncState.collect {
            if (it is SyncRepository.SyncState.Completed && it.userId == session.userId && !busy) {
                repository.detail(session, type, id)?.let(::show)
            }
        }
    }

    val current = report
    fun leave() {
        if (busy) return
        if (editing && (payload != current?.payload || photos.isNotEmpty())) {
            discard = true
        } else onBack()
    }
    BackHandler(enabled = !showExport) { leave() }
    if (showExport && current != null) {
        if (citation) CitationExportScreen(session, online, current.documentId, null) { showExport = false }
        else ExportScreen(session, online, { showExport = false }, documentType = type, documentId = current.documentId)
        return
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val replacing = replacePhoto
        replacePhoto = null
        if (uri != null) run {
            suspend fun imported(): FieldPhoto = importReportPhoto(context, uri, session.takeIf { citation }, current?.documentId)
            if (replacing == null || current == null) {
                photos = photos + imported()
            } else {
                val draft = checkNotNull(container.inspectionRepository.findDraftByDocumentId(current.documentId, session.userId))
                val alreadyApplied = container.syncRepository.recoverEvidenceReceipt(
                    session.userId, session.deviceId, draft.id, replacing, session.token,
                )
                if (!alreadyApplied) {
                    val photo = imported()
                    container.syncRepository.afterCurrentRun { repository.replaceFailedPhoto(session, current, replacing, photo) }
                }
                syncThenRefresh()
            }
        }
    }
    val pdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && current != null) run { photos = photos + importCitationPdf(context, uri, session, current.documentId) }
    }
    val base = repairTarget ?: current
    val warningPreview = (regulatory ?: payload).rows("warnings")
    val removedIds = (payload["removedEvidenceIds"] as? JsonArray).orEmpty()

    fun review(close: Boolean, keep: Boolean) {
        val current = report ?: return
        val base = repairTarget ?: current
        run {
            val normalized = repository.withVedaWarnings(type, normalizeFieldReport(type, payload), session, current.documentId)
            val invalid = fieldReportErrors(type, normalized, close || citation && base.closed, current.evidence.size + photos.size)
            if (invalid.isNotEmpty() && !keep) {
                validation = invalid
                return@run
            }
            val diff = fieldReportChanges(normalizeFieldReport(type, base.payload), normalized)
            if (reason.trim().length > 500 ||
                needsFieldUpdateReason(base, diff, photos.isNotEmpty()) && reason.isBlank()) {
                validation = listOf(FieldReportError("Motivo de actualización", "Ingresa un motivo de hasta 500 caracteres."))
                return@run
            }
            payload = normalized
            if (keep && invalid.isNotEmpty()) {
                show(repository.save(session, base, normalized, reason, false, photos, keepDraft = true, autosaved = autosaving))
                autosaving = false
                photos = emptyList()
                editing = false
                notice = "Borrador guardado en el dispositivo."
            } else confirmClose = close
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FieldScreenHeader(inspectionType(type), { if (!busy) leave() })
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { InspectionMessage(it, error = true) }
        if (validation.isNotEmpty()) InspectionMessage(fieldErrorSummary(validation), error = true)
        notice?.let { InspectionMessage(it) }
        catalogWarning?.takeIf { editing }?.let { InspectionMessage(it) }
        if (current == null || base == null) return@Column

        Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChipRow {
                if (editing) ToneChip("En edición", SmfiStatus.info, Icons.Outlined.EditNote) else StatusChip(current.status)
                if (!editing && current.pending) ToneChip("Pendiente de sincronizar", SmfiStatus.warning, Icons.Outlined.CloudUpload)
                if (current.reviewPending) ToneChip("Revisión pendiente", SmfiStatus.warning)
                if (current.folioStatus == "PROVISIONAL") ToneChip("Folio provisional", SmfiStatus.warning)
            }
            FieldSectionTitle(current.folio.takeUnless { it.startsWith("PROV-") } ?: "Folio por asignar")
            Text("Últ. mod. ${inspectionTimestamp(current.updatedAt)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            current.archiveReason?.let { Text("Motivo · $it") }
            current.archivedBy?.let { Text("Por $it · ${current.archivedAt?.let(::inspectionTimestamp).orEmpty()}") }
            current.archiveDevice?.let { Text("Dispositivo · $it") }
            current.notificationStatus?.let { status ->
                Text(if (status == "ENVIADA") "Notificaciones enviadas" else "Correo en cola · envío institucional pendiente")
            }
            if (citation && !editing && current.version > 0 && payload.field("inspectionId").isBlank()) {
                InspectionMessage("Detalle parcial. Abre la citación con conexión para guardar una copia completa.")
            }
            if (!editing) current.lastError?.let { InspectionMessage(it, error = true) }

            CompositionLocalProvider(LocalReportError provides validation) {
                if (editing && (capture || citation && payload.field("inspectionId").isBlank())) {
                    ReportField("Buscar documento de origen", sourceFilter) { sourceFilter = it }
                }
                when (type) {
                    FIELD_COMETIDO -> CometidoFields(payload, ::change, editing && !busy, versioned = base.closed)
                    FIELD_CAPTURE -> CaptureFields(if (editing) JsonObject(payload + (regulatory?.let { mapOf("regulatoryStatus" to JsonPrimitive(it.field("regulatoryStatus"))) }.orEmpty()))
                        else payload, editing && !busy, species, areas, sites, vessels, sources, speciesRows, ::change)
                    FIELD_CITATION -> CitationFields(payload, editing && !busy, base.closed, sources, people, ::change)
                    else -> LandingFields(payload, editing && !busy, base.closed, species, areas, sites, speciesRows, ::change)
                }
                val activation = activationOptions[payload.field("activationType")]
                if (!cometido && payload.field("activationType").isNotBlank()) Text("Observación automática · Activación: $activation")
                warningPreview.forEach {
                    val id = it.field("speciesId")
                    val label = when (it.field("type")) { "CUOTA" -> "Cuota"; "PROTECCION" -> "Protección"; else -> "Advertencia de veda" }
                    val detail = it.field("limitKg").takeIf(String::isNotBlank)?.let { limit -> " · ${it.field("usedKg")} de $limit kg" }.orEmpty()
                    InspectionMessage("$label · ${species[id] ?: id} · ${it.field("normativeReference")}$detail")
                }

                if (citation) {
                    HorizontalDivider()
                    ReportSignature("Firma del funcionario denunciante", payload.field("officerSignature"),
                        editing && !busy && !base.closed && base.payload.field("officerSignature").isBlank()) {
                        change(payload.withField("officerSignature", it))
                    }
                }
                if (!citation && !capture) {
                HorizontalDivider()
                Text("Firmas", style = MaterialTheme.typography.titleMedium)
                val first = if (cometido) "signatureResponsible" else "signatureRepresentative"
                val second = if (cometido) "signatureVobo" else "signatureInspector"
                val refused = payload.field("signatureRefusal") == "true"
                fun sign(key: String, value: String) {
                    change(payload.withField(key, value).withField("signatureCapturedAt", Instant.now().toString()))
                }
                val canSign = editing && !busy && (cometido || !base.closed)
                val firstLabel = if (cometido) "Firma del responsable" else "Firma del armador o representante"
                ReportSignature(firstLabel, payload.field(first),
                    canSign && base.payload.field(first).isBlank() && (!cometido || !refused)) { sign(first, it) }
                if (canSign || refused) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(refused, onCheckedChange = { selected ->
                        val signed = JsonObject(payload + ("signatureRefusal" to JsonPrimitive(selected)))
                        change(signed.withField("signatureCapturedAt", Instant.now().toString()))
                    }, enabled = canSign && base.payload.field("signatureRefusal") != "true" && payload.field(first).isBlank())
                    Text(if (refused) "Negativa a firmar registrada" else "Se niega a firmar")
                }
                if (refused) payload.field("signatureRefusalAt").ifBlank { payload.field("signatureCapturedAt") }
                    .takeIf { it.isNotBlank() }?.let { Text(inspectionTimestamp(it)) }
                ReportSignature(if (cometido) "Visto bueno" else "Firma del inspector", payload.field(second),
                    canSign && base.payload.field(second).isBlank() &&
                        (if (cometido) session.role == "ADMINISTRADOR" && !refused && payload.field(first).isNotBlank()
                        else refused || payload.field(first).isNotBlank())) { sign(second, it) }
                }

                Text(if (citation) "Evidencias" else "Evidencias fotográficas", style = MaterialTheme.typography.titleMedium)
                current.evidence.forEach { item ->
                    val status = item.field("status")
                    val id = item.field("id").toLongOrNull()
                    val removed = id != null && JsonPrimitive(id) in removedIds
                    Text(item.field("fileName") + when { removed -> " · Se retirará"; status == "ERROR" -> " · Error de envío"; else -> "" })
                    val localUri = item.field("localUri")
                    if ((capture || citation) && !editing && !removed && (localUri.isNotBlank() || online && id != null)) {
                        TextButton(enabled = !busy, onClick = {
                            run {
                                val name = item.field("fileName")
                                val type = item.field("contentType").ifBlank { "image/jpeg" }
                                val bytes = when {
                                    localUri.isNotBlank() && citation -> CitationAttachments.read(context, session.userId,
                                        current.documentId, name, localUri)
                                    localUri.isNotBlank() -> withContext(Dispatchers.IO) {
                                        requireNotNull(context.contentResolver.openInputStream(Uri.parse(localUri))).use { it.readBytes() }
                                    }
                                    else -> repository.evidenceBytes(session, current.documentType, current.documentId, checkNotNull(id))
                                }
                                preview = EvidencePreview(name, type, bytes)
                            }
                        }) { Text("Ver evidencia") }
                    }
                    if (citation && editing && base.closed && id != null) {
                        TextButton(enabled = !busy, onClick = {
                            val ids = if (removed) removedIds.filterNot { it == JsonPrimitive(id) } else removedIds + JsonPrimitive(id)
                            change(JsonObject(if (ids.isEmpty()) payload - "removedEvidenceIds"
                                else payload + ("removedEvidenceIds" to JsonArray(ids))))
                        }) { Text(if (removed) "Conservar evidencia" else "Retirar evidencia") }
                    }
                    val localId = item.field("localId").toLongOrNull()
                    if (!editing && status == "ERROR" && online && localId != null && repository.canRepairFieldPhoto(session, current)) {
                        TextButton(enabled = !busy, onClick = {
                            replacePhoto = localId
                            picker.launch("image/*")
                        }) { Text("Verificar o reemplazar foto") }
                    }
                }
                photos.forEachIndexed { index, photo ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(photo.fileName, Modifier.weight(1f))
                        TextButton(enabled = !busy, onClick = {
                            Uri.parse(photo.uri).path?.let { File(it).delete() }
                            photos = photos.filterIndexed { i, _ -> i != index }
                        }) { Text("Quitar") }
                    }
                }
                if (editing && !busy && (!cometido || !base.closed) && current.evidence.size + photos.size - removedIds.size < fieldEvidenceLimit(type)) {
                    if (camera) {
                        CameraEvidenceSection(onEvidenceCaptured = { uri, name, size, digest ->
                            camera = false
                            photos = photos + FieldPhoto(name, size, digest, uri.toString())
                        }, onDismiss = { camera = false }, onPrivatePhoto = if (citation) { bytes ->
                            camera = false
                            run { photos = photos + CitationAttachments.store(context, session.userId, current.documentId, bytes, "image/jpeg") }
                        } else null)
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { camera = true }) { Text("Cámara") }
                            OutlinedButton(onClick = { picker.launch("image/*") }) { Text("Galería") }
                            if (citation) OutlinedButton(onClick = { pdfPicker.launch("application/pdf") }) { Text("PDF") }
                        }
                    }
                }

                if (editing) {
                    if (!capture && (!citation || base.closed) && (base.version > 0 || base.pending && base.history.isNotEmpty())) {
                        ReportField("Motivo de actualización", reason) { reason = it; validation = emptyList() }
                    }
                } else {
                    val archived = current.status in fieldTerminalStates
                    val failed = current.canRepair
                    if (!archived && repository.canEditFieldReport(session, current) && !failed) {
                        Button(enabled = !busy, onClick = {
                            run {
                                repository.audit(session, current, "EDIT")
                                editing = true
                            }
                        }) { Text("Editar documento") }
                    }
                    if (failed && online) {
                        OutlinedButton(enabled = !busy, onClick = {
                            run {
                                repairTarget = if (current.version > 0) repository.refreshOne(session.userId, type, current.documentId, session.token) else current
                            }
                        }) { Text("Revisar conflicto o rechazo") }
                    }
                    if (current.pending && online) OutlinedButton(enabled = !busy, onClick = { run { syncThenRefresh() } }) { Text("Sincronizar") }
                    if (!capture && !archived && session.role == "ADMINISTRADOR" && current.version > 0 && !current.pending &&
                        (!citation || current.closed && payload.field("inspectionId").isNotBlank())) {
                        OutlinedButton(enabled = !busy, onClick = { identity = ""; confirmArchive = true }) { Text("Anular o archivar") }
                    }
                    OutlinedButton(onClick = { showExport = true }, enabled = !busy) { Text("Exportar documento") }
                    if (current.history.isNotEmpty()) {
                        Text("Historial de versiones", style = MaterialTheme.typography.titleMedium)
                        current.history.forEach { entry ->
                            Text(listOf(entry.field("version").takeIf { it.isNotBlank() }?.let { "v$it" }.orEmpty(),
                                historyActionLabel(entry.field("action")), entry.field("changedBy"), inspectionTimestamp(entry.field("changedAt")))
                                .filter { it.isNotBlank() }.joinToString(" · "))
                            entry.field("reason").takeIf { it.isNotBlank() }?.let { Text(it) }
                            val changes = (entry["changes"] as? JsonObject) ?: runCatching {
                                Json.decodeFromString<JsonObject>(entry.field("changes"))
                            }.getOrNull()
                            changes?.let { ReportDiff(it, citation) }
                        }
                    }
                }
            }
        }
        if (editing) ActionBar {
            if (base.version == 0 && !repair) OutlinedButton(onClick = { review(false, true) }, enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp), shape = MaterialTheme.shapes.small) { Text("Borrador") }
            SignalButton("Guardar", { review(false, false) }, Modifier.weight(1f), enabled = !busy)
            if (!base.closed) Button(onClick = { review(true, false) }, enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp), shape = MaterialTheme.shapes.small) {
                Text(if (citation) "Emitir" else if (capture) "Finalizar" else "Cerrar")
            }
        }
    }

    confirmClose?.let { close ->
        val original = base ?: return@let
        val diff = fieldReportChanges(normalizeFieldReport(type, original.payload), payload)
        AlertDialog(onDismissRequest = { confirmClose = null },
            title = { Text(if (close && citation) "Confirmar emisión" else if (close) "Confirmar cierre" else "Confirmar guardado") },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(original.folio)
                    ReportDiff(diff, citation)
                    if (photos.isNotEmpty()) Text("${photos.size} fotos nuevas")
                }
            },
            confirmButton = {
                Button(onClick = {
                    confirmClose = null
                    run {
                        show(repository.save(session, original, payload, reason, close, photos, repair = repair, autosaved = autosaving))
                        autosaving = false
                        photos = emptyList()
                        editing = false
                        repair = false
                        repairTarget = null
                        reason = ""
                        notice = if (online) "Documento guardado." else "Documento guardado. Se enviará al recuperar la conexión."
                        syncThenRefresh()
                    }
                }) { Text("Confirmar") }
            },
            dismissButton = { TextButton(onClick = { confirmClose = null }) { Text("Volver a editar") } })
    }

    if (confirmArchive && current != null) AlertDialog(onDismissRequest = { confirmArchive = false; identity = "" },
        title = { Text("Anular o archivar documento") },
        text = {
            Column {
                Text("El documento quedará en solo lectura y sus PDF llevarán la marca de anulación o archivo.")
                ReportField("Motivo de anulación o archivo", archiveReason) { archiveReason = it }
                if (citation) OutlinedTextField(identity, { identity = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = if (online) KeyboardType.Password else KeyboardType.NumberPassword),
                    label = { Text(if (online) "Contraseña institucional" else "Serna Pass") })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(archiveInstead, { archiveInstead = it })
                    Text("Archivar")
                }
            }
        },
        confirmButton = {
            Button(enabled = archiveReason.isNotBlank() && (!citation || identity.isNotBlank()), onClick = {
                confirmArchive = false
                val credential = identity
                identity = ""
                run {
                    val proof = if (!citation) null else if (online) {
                            val result = container.apiClient.httpClient.post("/api/v1/citations/confirm-identity") {
                                header(HttpHeaders.Authorization, "Bearer ${session.token}")
                                setBody(buildJsonObject { put("password", credential) })
                            }
                            require(result.status.isSuccess()) { "No se pudo confirmar tu identidad." }
                            result.body<JsonObject>().field("citationArchiveKey").also {
                                require(it.isNotBlank()) { "No se pudo confirmar tu identidad." }
                                container.repository.rememberCitationArchiveKey(session, it)
                            }
                    } else container.repository.confirmOfflineIdentity(session, credential)
                    show(repository.archive(session, current, archiveReason, archiveInstead, identityKey = proof))
                    syncThenRefresh()
                }
            }) { Text(if (archiveInstead) "Archivar" else "Anular") }
        },
        dismissButton = { TextButton(onClick = { confirmArchive = false; identity = "" }) { Text("Cancelar") } })

    val target = repairTarget
    if (target != null && !editing && conflict == null) AlertDialog(onDismissRequest = { repairTarget = null },
        title = { Text("Revisar el envío") },
        text = { Text(if (target.version == 0) "Corrige el borrador y envía una nueva operación."
            else "${serverAuthor(target)} actualizó este documento (versión ${target.version}) mientras tenías cambios sin enviar. " +
                "Se combinarán ambos: solo elegirás en los campos que los dos modificaron.") },
        confirmButton = {
            Button(enabled = repository.canEditFieldReport(session, target) && !busy, onClick = {
                if (target.version == 0 || current == null) {
                    editing = true
                    repair = true
                } else run {
                    val merge = repository.conflictMerge(session, current, target)
                    if (merge.conflicts.isEmpty()) {
                        payload = merge.merged
                        editing = true
                        repair = true
                        notice = mergeNotice(merge, target)
                    } else conflict = merge
                }
            }) { Text(if (target.version == 0) "Corregir mis cambios" else "Combinar cambios") }
        },
        dismissButton = {
            if (target.version > 0) TextButton(onClick = {
                run {
                    repository.acceptServer(session, target)
                    show(target)
                    repairTarget = null
                }
            }) { Text("Conservar versión del servidor") }
        })

    val pendingMerge = conflict
    if (pendingMerge != null && target != null) {
        val theirs = normalizeFieldReport(type, target.payload)
        var useServer by remember(pendingMerge) { mutableStateOf(emptySet<String>()) }
        AlertDialog(onDismissRequest = { conflict = null },
            title = { Text("Elige qué versión conservar") },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Tú y ${serverAuthor(target)} cambiaron estos campos. Si no eliges, se mantiene tu versión.")
                    pendingMerge.conflicts.forEach { key ->
                        HorizontalDivider()
                        Text(diffLabels[key] ?: key, style = MaterialTheme.typography.titleSmall)
                        ConflictOption("Tu versión: ${reportDiffValue(key, pendingMerge.merged[key])}", key !in useServer) {
                            useServer = useServer - key
                        }
                        ConflictOption("${serverAuthor(target)}: ${reportDiffValue(key, theirs[key])}", key in useServer) {
                            useServer = useServer + key
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val chosen = pendingMerge.merged.toMutableMap()
                    useServer.forEach { key -> theirs[key]?.let { chosen[key] = it } ?: chosen.remove(key) }
                    payload = JsonObject(chosen)
                    editing = true
                    repair = true
                    conflict = null
                    notice = mergeNotice(pendingMerge, target)
                }) { Text("Usar selección") }
            },
            dismissButton = { TextButton(onClick = { conflict = null }) { Text("Cancelar") } })
    }

    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text("Salir de la edición") },
        text = { Text("Se perderán los cambios que aún no guardaste.") },
        confirmButton = {
            TextButton(onClick = {
                discard = false
                run {
                    photos.forEach { Uri.parse(it.uri).path?.let { path -> File(path).delete() } }
                    if (documentId == null && current != null) repository.discardEmpty(session, current.documentId, autosaved = autosaving)
                    onBack()
                }
            }) { Text("Salir sin guardar") }
        },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("Seguir editando") } })
    preview?.let { FieldEvidencePreview(it) { preview = null } }
}

private val diffLabels = mapOf(
    "cometidoType" to "Tipo de Cometido", "eventDate" to "Fecha", "startTime" to "Hora inicio", "endTime" to "Hora término",
    "participants" to "Participantes", "vehicles" to "Vehículos", "viaticType" to "Viático", "overtimeQty" to "Horas extra",
    "overtimeType" to "Porcentaje de horas extra", "activities" to "Actividades", "observations" to "Observaciones",
    "vesselType" to "Tipo de embarcación", "vesselName" to "Embarcación o nave", "landingPlace" to "Lugar de desembarque",
    "areaCode" to "Área", "operationType" to "Tipo de operación", "activationType" to "Activación",
    "summary" to "Resumen del desembarque", "announcedResources" to "Recursos anunciados", "totalUnloaded" to "Total descargado",
    "curNumber" to "Número CUR", "plant" to "Planta",
    "entryTime" to "Hora ingreso", "exitTime" to "Hora salida", "representativeName" to "Armador o representante",
    "registrationNumber" to "Matrícula", "speciesId" to "Especie", "speciesName" to "Especie",
    "sourceType" to "Tipo de documento de origen", "sourceDocumentId" to "Documento de origen", "eventTime" to "Hora",
    "quantity" to "Cantidad", "weightKg" to "Peso en kg", "totalCaught" to "Total capturado",
    "commonName" to "Especie", "scientificName" to "Nombre científico", "conservationCategory" to "Categoría de conservación",
    "regulatoryStatus" to "Estado regulatorio",
)

private val citationDiffLabels = mapOf(
    "inspectionId" to "Inspección de origen", "court" to "Juzgado", "issuedDate" to "Fecha de emisión",
    "officerName" to "Nombre del funcionario denunciante", "hearingDate" to "Fecha de comparecencia",
    "hearingTime" to "Hora de comparecencia", "eventDate" to "Fecha de infracción", "eventTime" to "Hora de infracción",
    "place" to "Lugar de infracción", "latitude" to "Latitud", "longitude" to "Longitud",
    "description" to "Descripción de la infracción", "law" to "Normativa", "article" to "Artículo", "literal" to "Literal",
    "notificationMethod" to "Forma de notificación", "via" to "A través de", "status" to "Estado de la citación",
    "sendOffender" to "Enviar también al infractor", "seizure" to "Incautación", "witnesses" to "Testigos",
    "removedEvidenceIds" to "Evidencias retiradas",
)

private val citationPeople = mapOf("offender" to "del infractor", "representative" to "del representante")
private val citationPersonFields = mapOf("name" to "Nombre", "rut" to "RUT", "address" to "Domicilio", "phone" to "Teléfono", "email" to "Correo")

private val diffChoices = mapOf(
    "cometidoType" to cometidoOptions, "vesselType" to vesselOptions, "operationType" to operationOptions,
    "activationType" to activationOptions, "law" to citationLaws, "notificationMethod" to citationNotificationMethods,
    "via" to citationNotificationRecipients, "status" to citationSearchStates - "",
)

internal fun reportDiffLines(diff: JsonObject, citation: Boolean): List<String> = buildList {
    diff.forEach { (key, edit) ->
        val before = (edit as? JsonObject)?.get("before")
        val after = (edit as? JsonObject)?.get("after")
        val who = citationPeople[key]
        when {
            key.startsWith("signature") || key == "officerSignature" ->
                if (key != "signatureCapturedAt") add("Firmas o negativa actualizadas")
            edit !is JsonObject -> Unit
            citation && who != null -> {
                val old = before as? JsonObject ?: JsonObject(emptyMap())
                val new = after as? JsonObject ?: JsonObject(emptyMap())
                (old.keys + new.keys).filter { old[it] != new[it] }.forEach { field ->
                    add("${citationPersonFields[field] ?: field} $who · ${reportDiffValue(field, old[field])} → ${reportDiffValue(field, new[field])}")
                }
            }
            else -> {
                val old = reportDiffValue(key, before)
                val new = reportDiffValue(key, after)
                if (old != new) add("${(if (citation) citationDiffLabels[key] else null) ?: diffLabels[key] ?: key} · $old → $new")
            }
        }
    }
}.distinct()

internal fun reportDiffValue(key: String, value: JsonElement?): String = when {
    value == null || value is JsonNull -> "—"
    value is JsonArray -> if (value.isEmpty()) "—" else if (value.size == 1) "1 registro" else "${value.size} registros"
    value !is JsonPrimitive -> "actualizado"
    key == "speciesId" || key == "sourceDocumentId" -> if (value.content.isBlank()) "—" else "seleccionado"
    key == "inspectionId" -> if (value.content.isBlank()) "—" else "seleccionada"
    key == "sendOffender" -> if (value.content == "true") "Sí" else "No"
    key == "sourceType" -> inspectionType(value.content)
    key.endsWith("Date") -> cl.smfi.data.export.exportValue(key, value.content)
    key == "regulatoryStatus" -> value.content.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }
    else -> diffChoices[key]?.get(value.content) ?: value.content.ifBlank { "—" }
}

@Composable
private fun ReportDiff(diff: JsonObject, citation: Boolean) {
    reportDiffLines(diff, citation).forEach { Text(it) }
}

internal fun fieldErrorSummary(errors: List<FieldReportError>): String =
    if (errors.size == 1) "${errors[0].field}. ${errors[0].message}"
    else "Revisa ${errors.size} campos:\n" + errors.take(5).joinToString("\n") { "• ${it.field}: ${it.message}" } +
        if (errors.size > 5) "\n• y ${errors.size - 5} más, marcados en el formulario." else ""

private val historyActions = linkedMapOf(
    "CREAR_BORRADOR" to "Borrador creado", "DRAFT_SAVED" to "Borrador guardado", "CREAR" to "Documento creado",
    "CREATE" to "Documento creado", "CREATED" to "Documento creado", "CRITICAL_UPDATED" to "Cambio crítico",
    "ACTUALIZAR" to "Datos actualizados", "UPDATE" to "Datos actualizados", "UPDATED" to "Datos actualizados",
    "CERRAR" to "Documento cerrado", "CLOSE" to "Documento cerrado", "CLOSED" to "Documento cerrado", "FINALIZED" to "Documento cerrado",
    "EVIDENCIA_AGREGAR" to "Foto agregada", "EVIDENCIA_AGREGADA" to "Foto agregada", "EVIDENCE_ADDED" to "Foto agregada",
    "EVIDENCIA_ELIMINAR" to "Foto retirada", "SYNC_EVIDENCE_APPLIED" to "Foto sincronizada",
    "FIRMA_RESPONSABLE" to "Firma del responsable", "FIRMA_VOBO" to "Visto bueno", "FIRMA_INSPECTOR" to "Firma del inspector",
    "FIRMA_REPRESENTANTE" to "Firma del armador o representante", "NEGATIVA_FIRMA" to "Negativa a firmar registrada",
    "ADVERTENCIA_VEDA" to "Advertencia de veda", "ARCHIVE" to "Archivado", "ARCHIVED" to "Archivado", "ANULAR" to "Anulado",
    "DELETE" to "Anulación o archivo",
    "REVIEWED" to "Revisado", "OCR_REVIEWED" to "Transcripción revisada",
    "FOLIO_REMAPPED" to "Folio actualizado", "FOLIO_RECONCILED" to "Folio conciliado", "CONCILIACION" to "Folio conciliado",
)

internal fun historyActionLabel(action: String): String {
    val code = action.trim().uppercase()
    val key = listOf("COMETIDO_", "DESEMBARQUE_", "CAPTURA_", "CITACION_", "INSPECTION_", "LANDING_", "CAPTURE_", "CITATION_")
        .firstOrNull { code.startsWith(it) && code.removePrefix(it) in historyActions }?.let { code.removePrefix(it) } ?: code
    return historyActions[key] ?: code.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }
}

@Composable
private fun ConflictOption(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, onClick = onSelect, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Text(label, Modifier.padding(start = 8.dp))
    }
}

internal fun serverAuthor(report: FieldReport): String =
    report.history.maxByOrNull { it.field("version").toIntOrNull() ?: -1 }?.field("changedBy")?.takeIf(String::isNotBlank) ?: "Otra persona"

internal fun mergeNotice(merge: FieldMerge, server: FieldReport): String {
    val incorporated = merge.fromServer.map { diffLabels[it] ?: it }.distinct()
    return if (incorporated.isEmpty()) "Tus cambios se combinaron con la versión ${server.version}. Revisa y guarda para enviarlos."
    else (if (incorporated.size == 1) "Se incorporó 1 cambio" else "Se incorporaron ${incorporated.size} cambios") +
        " de ${serverAuthor(server)}: ${incorporated.joinToString()}. Revisa y guarda para enviar los tuyos."
}
