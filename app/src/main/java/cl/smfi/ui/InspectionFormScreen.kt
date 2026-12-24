package cl.smfi.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.db.CatalogVedaEntity
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.repository.inspectionChanges
import cl.smfi.data.repository.inspectionRequiredFields
import cl.smfi.data.repository.missingFields
import cl.smfi.data.repository.toRequest
import cl.smfi.demo.DemoData
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val communes = listOf("Iquique", "Huara")
private val places = inspectionPlaces.map { it.name }
private val placeTypes = listOf("Planta", "Caleta", "Transportadora")
private val measures = listOf("Veda", "AOL")
private val quickTools = listOf("Ictiómetro", "Balanza", "Pie de metro", "Inspección visual")
private const val maxPhotos = 5

internal fun InspectionFormState.withDefaults(createdAt: String, username: String, zone: ZoneId = ZoneId.systemDefault()): InspectionFormState {
    val (date, time) = eventDefaults(createdAt, zone) ?: ("" to "")
    return copy(
        eventDate = eventDate.ifBlank { date },
        eventTime = eventTime.ifBlank { time },
        inspectors = inspectors.ifEmpty { listOfNotNull(username.trim().lowercase().takeIf(String::isNotEmpty)) },
    )
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun InspectionFormScreen(
    draft: InspectionDraftEntity,
    online: Boolean,
    username: String,
    role: String,
    viewModel: InspectionViewModel,
    onBack: () -> Unit,
    onCreateCitation: ((InspectionRequest) -> Unit)? = null,
) {
    val state by viewModel.state.collectAsState()
    var form by remember(draft.id) {
        val stored = draft.toFormState()
        val initial = if (draft.status in setOf("SINCRONIZADO", "CERRADA") && state.failedOperation == null) stored.copy(reason = "") else stored
        mutableStateOf(if (draft.status == "BORRADOR" && draft.serverVersion == null) initial.withDefaults(draft.createdAt, username) else initial)
    }
    val initial = remember(draft.id) { form }
    var saved by remember(draft.id) { mutableStateOf(form) }
    var savedAt by remember(draft.id) { mutableStateOf<Instant?>(null) }
    var placeNotice by remember(draft.id) { mutableStateOf<String?>(null) }
    var showLeave by remember { mutableStateOf(false) }
    var showErrors by remember(draft.id) { mutableStateOf(false) }
    var showCloseErrors by remember(draft.id) { mutableStateOf(false) }
    var showSpecies by remember { mutableStateOf(false) }
    var showInspector by remember { mutableStateOf(false) }
    var showDelete by remember { mutableStateOf(false) }
    var showReady by remember { mutableStateOf(false) }
    var showClose by remember { mutableStateOf(false) }
    var showCamera by remember { mutableStateOf(false) }
    var showDate by remember { mutableStateOf(false) }
    var showTime by remember { mutableStateOf(false) }
    var validationAttempt by remember(draft.id) { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val focus = remember(draft.id) {
        listOf("comuna", "lugar", "placeType", "eventDate", "eventTime", "rut", "unit", "adminMeasure", "speciesIds", "tool",
            "inspectors", "cometidoNumber", "observations", "reason").associateWith { FocusRequester() }
    }
    val anchors = remember(draft.id) { focus.keys.associateWith { BringIntoViewRequester() } }
    fun jump(key: String) {
        scope.launch { anchors[key]?.bringIntoView() }
        runCatching { focus[key]?.requestFocus() }
    }

    val saving = state.isLoading || state.syncState is SyncRepository.SyncState.Syncing
    val canSave = !saving && !showCamera
    val failed = state.failedOperation?.takeIf { it.documentId == draft.documentId }
    val editing = draft.serverVersion != null || failed != null
    val finalized = draft.status == "CERRADA" || state.serverDetail?.status == "SINCRONIZADO"
    val readOnly = draft.status == "ANULADO" || state.serverDetail?.status == "ANULADO"
    val canClose = !finalized && failed == null && draft.status in listOf("LISTO_PARA_SINCRONIZAR", "SINCRONIZADO")
    val baseline = state.serverDetail?.takeIf { failed?.status != "CONFLICTO" }?.toRequest() ?: draft.toFormState().toRequest()
    val critical = editing && (inspectionChanges(baseline, form.toRequest()).any { it.critical } || failed?.errorCode == "REASON_REQUIRED")
    val placeOptions = (places + state.catalogPlaces).distinct()
    val errors = remember(form, showErrors, critical, placeOptions) {
        form.inputErrors(showRequired = showErrors, placeOptions) + when {
            critical && showErrors && form.reason.isBlank() -> mapOf("reason" to "Ingresa un motivo para los cambios críticos.")
            form.reason.trim().length > 500 -> mapOf("reason" to "Usa hasta 500 caracteres.")
            else -> emptyMap()
        }
    }
    val signatureError = showCloseErrors && form.signature.isBlank()
    val hasEvidence = state.evidences.isNotEmpty() || state.serverDetail?.evidence.orEmpty().isNotEmpty()
    val evidenceError = showCloseErrors && !hasEvidence
    LaunchedEffect(validationAttempt) {
        if (validationAttempt > 0) focus.keys.firstOrNull { it in errors }?.let(::jump)
    }
    val autosaving = !readOnly && !editing && draft.status == "BORRADOR"
    LaunchedEffect(form) {
        if (autosaving && form != saved) {
            delay(800)
            viewModel.autosave(draft.id, form.toRequest())
            saved = form
            savedAt = Instant.now()
        }
    }
    fun leave() {
        if (state.isLoading) return
        when {
            state.newDraft && (form != initial || state.evidences.isNotEmpty()) || editing && form != initial -> showLeave = true
            autosaving && form != saved -> {
                viewModel.autosave(draft.id, form.toRequest())
                onBack()
            }
            else -> onBack()
        }
    }
    BackHandler(onBack = ::leave)

    Column(Modifier.fillMaxSize().imePadding()) {
    Column(
        modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FieldScreenHeader(
            when {
                readOnly -> "Detalle de inspección"
                !editing && draft.status == "BORRADOR" -> "Nueva inspección"
                else -> "Informe de inspección"
            },
            { if (!state.isLoading) leave() },
            subtitle = listOfNotNull(
                createdLabel(draft.createdAt).takeIf(String::isNotEmpty)?.let { "Creada $it" },
                savedAt?.let { "Guardado automático a las ${clockLabel(it)}" },
            ).joinToString("\n").ifEmpty { null },
        )
        FieldPanel {
            ChipRow {
                if (editing || state.newDraft) ToneChip("En edición", SmfiStatus.info) else StatusChip(draft.status)
                if (draft.folioStatus == "PROVISIONAL") ToneChip("Folio provisional", SmfiStatus.warning)
            }
            Text("Folio ${draft.folio.takeUnless { it.isBlank() || it.startsWith("PROV-") } ?: "por asignar"}",
                style = MaterialTheme.typography.titleMedium)
            Text("ID ${draft.documentId}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (draft.folioStatus == "PROVISIONAL") {
                Text("El folio definitivo se asigna al sincronizar.")
            }
            if (state.newDraft) Text("Folios reservados disponibles: ${state.folioBalance}")
            if (state.newDraft && !readOnly && DemoData.available) TextButton({ form = DemoData.fill(form) }, Modifier.heightIn(min = 48.dp)) {
                Text("Autocompletar", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (readOnly) {
                Text(if (draft.status == "CERRADA") "Inspección cerrada" else "Inspección anulada")
                state.error?.let { InspectionMessage(it, error = true) }
            }
        }
        if (!readOnly) ProgressCard(form.toRequest().missingFields(), ::jump)

        FormStep(1, "Dónde")
        PlaceLocation(form.latitude, form.longitude, editable = !readOnly, autoLocate = state.newDraft) { latitude, longitude ->
            val near = nearestPlace(latitude, longitude)
            val place = near?.first?.takeIf { form.lugar.isBlank() }
            placeNotice = when {
                near == null -> "No hay un lugar de la lista a menos de 3 km. Elige el lugar abajo."
                place != null -> "Estás a ${distanceLabel(near.second)} de ${place.name}. Completamos la comuna y el lugar; cámbialos si no corresponde."
                else -> "Estás a ${distanceLabel(near.second)} de ${near.first.name}."
            }
            form = form.copy(
                latitude = coordinate(latitude), longitude = coordinate(longitude),
                lugar = place?.name ?: form.lugar, comuna = place?.commune ?: form.comuna,
            )
        }
        if (!readOnly) placeNotice?.let { FieldNotice(it) }
        Anchor(anchors["comuna"]) {
            Segmented("Comuna", form.comuna, communes, readOnly, errors["comuna"]) { form = form.copy(comuna = it) }
        }
        Anchor(anchors["lugar"]) {
            InspectionChoice("Lugar", form.lugar, placeOptions, readOnly, errors["lugar"], focus["lugar"], required = true) { form = form.copy(lugar = it) }
        }
        Anchor(anchors["placeType"]) {
            Segmented("Tipo de lugar", form.placeType, placeTypes, readOnly, errors["placeType"],
                "Dónde ocurre la fiscalización: una planta de proceso, una caleta o una empresa transportadora.") {
                form = form.copy(placeType = it)
            }
        }

        FormStep(2, "Cuándo")
        if (!readOnly) Text("Parte con la fecha y la hora en que creaste la inspección. Cámbialas si el hecho ocurrió en otro momento.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Anchor(anchors["eventDate"]) {
            PickerField("Fecha del hecho", form.eventDate, Icons.Outlined.CalendarMonth, readOnly, errors["eventDate"], focus["eventDate"]) { showDate = true }
        }
        Anchor(anchors["eventTime"]) {
            PickerField("Hora del hecho", form.eventTime, Icons.Outlined.Schedule, readOnly, errors["eventTime"], focus["eventTime"]) { showTime = true }
        }

        FormStep(3, "A quién fiscalizas")
        Anchor(anchors["rut"]) {
            InspectionField(
                "RUT", form.rut, readOnly, errors["rut"],
                hint = "De la persona o empresa fiscalizada, con guion y dígito verificador. Ej. 12345678-5",
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                focus = focus["rut"],
                required = true,
            ) { form = form.copy(rut = it) }
        }
        Anchor(anchors["unit"]) {
            InspectionField("Unidad inspeccionada", form.unit, readOnly, errors["unit"],
                hint = "Embarcación, vehículo o instalación que revisas. Ej. nombre de la lancha o patente del camión.",
                focus = focus["unit"], required = true) {
                form = form.copy(unit = it)
            }
        }
        if (!readOnly && state.catalogUnits.isNotEmpty()) {
            InspectionChoice("Unidades del catálogo", form.unit, state.catalogUnits, false, null, null) { form = form.copy(unit = it) }
        }

        FormStep(4, "Qué revisas")
        Anchor(anchors["adminMeasure"]) {
            Segmented("Medida administrativa", form.adminMeasure, measures, readOnly, errors["adminMeasure"],
                "Veda: período en que la especie no se puede extraer.") {
                form = form.copy(adminMeasure = it)
            }
        }
        Text("Tipo de control", style = MaterialTheme.typography.bodyLarge)
        ChipRow {
            ControlChip("Control de recursos (CR)", form.cr, !readOnly) { form = form.copy(cr = it) }
            ControlChip("Pesca recreativa (PR)", form.pr, !readOnly) { form = form.copy(pr = it) }
        }
        Anchor(anchors["speciesIds"]) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (readOnly) "Especies inspeccionadas" else "Especies inspeccionadas *", style = MaterialTheme.typography.bodyLarge)
                if (form.speciesIds.isEmpty()) Text("Ninguna especie elegida.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                form.speciesIds.forEach { id ->
                    val species = state.species.find { it.id == id }
                    SpeciesRow(species?.commonName ?: "Especie $id", species?.scientificName, species?.vedaStatus == "ACTIVA",
                        if (readOnly) null else ({ form = form.copy(speciesIds = form.speciesIds - id) }))
                }
                if (!readOnly) {
                    val warnings by produceState(emptyList<CatalogVedaEntity>(), form.eventDate, form.eventTime, form.lugar, form.speciesIds) {
                        value = emptyList()
                        viewModel.observeInspectionVedas(form.eventDate, form.eventTime, form.lugar, form.speciesIds).collect { value = it }
                    }
                    warnings.forEach { veda ->
                        val species = veda.commonName ?: state.species.find { it.id == veda.speciesId }?.commonName ?: "Especie ${veda.speciesId}"
                        FieldNotice("Veda vigente para $species en ${form.lugar} · Veda ${veda.id}", error = true)
                    }
                    errors["speciesIds"]?.let { InspectionMessage(it, error = true) }
                    if (state.species.isEmpty()) {
                        Text(speciesHelp(online))
                    }
                    state.catalogError?.let { InspectionMessage(it, error = true) }
                    if (state.catalogStale) InspectionMessage(
                        "Catálogos desactualizados. Última descarga: ${state.catalogLastUpdated?.let(::inspectionTimestamp) ?: "sin registro"}",
                    )
                    if (state.catalogStale || state.species.isEmpty() || state.catalogError != null) {
                        OutlinedButton(
                            onClick = { viewModel.refreshCatalogs() },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            enabled = !state.catalogRefreshing,
                        ) { Text(when {
                            state.catalogRefreshing -> "Revisando catálogos…"
                            role == "ADMINISTRADOR" && online -> "Actualizar catálogos"
                            else -> "Releer copia local"
                        }) }
                    }
                    OutlinedButton(
                        onClick = { showSpecies = true },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).focusRequester(focus.getValue("speciesIds")),
                        enabled = state.species.isNotEmpty(),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, Modifier.padding(end = 6.dp).size(20.dp))
                        Text("Agregar especie")
                    }
                }
            }
        }
        Anchor(anchors["tool"]) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InspectionField("Herramienta o instrumento", form.tool, readOnly, errors["tool"],
                    hint = "Con qué mides o revisas. Toca una opción o escribe otra.", focus = focus["tool"], required = true) {
                    form = form.copy(tool = it)
                }
                if (!readOnly) ChipRow {
                    quickTools.forEach { tool ->
                        FilterChip(form.tool.equals(tool, ignoreCase = true), { form = form.copy(tool = tool) }, label = { Text(tool) })
                    }
                }
            }
        }

        FormStep(5, "Evidencia")
        Text("Fotos: ${state.evidences.size} de $maxPhotos", style = MaterialTheme.typography.bodyLarge)
        state.evidences.forEach { evidence ->
            val status = when (evidence.status) {
                "PENDIENTE" -> "Pendiente de envío"
                "SUBIDO" -> "Enviada"
                else -> evidence.status.replace('_', ' ')
            }
            Text(
                "${evidence.fileName} · ${evidence.sizeBytes / 1024} KB · $status",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!readOnly && !finalized) {
            if (evidenceError) {
                InspectionMessage("Captura al menos una foto para cerrar la inspección.", error = true)
            }
            if (showCamera) {
                CameraEvidenceSection(
                    onEvidenceCaptured = { uri, name, size, hash ->
                        viewModel.addLocalEvidence(
                            draftId = draft.id,
                            evidenceId = UUID.randomUUID().toString(),
                            fileName = name,
                            contentType = "image/jpeg",
                            sizeBytes = size,
                            sha256 = hash,
                            capturedAt = Instant.now().toString(),
                            contentUri = uri.toString(),
                        )
                        showCamera = false
                    },
                    onDismiss = { showCamera = false },
                )
            } else {
                OutlinedButton(
                    onClick = { showCamera = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    enabled = !saving && state.evidences.size < maxPhotos,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Icon(Icons.Outlined.PhotoCamera, contentDescription = null, Modifier.padding(end = 6.dp).size(20.dp))
                    Text("Tomar foto")
                }
            }
        }

        FormStep(6, "Equipo y notas")
        Anchor(anchors["inspectors"]) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (readOnly) "Fiscalizadores" else "Fiscalizadores *", style = MaterialTheme.typography.bodyLarge)
                if (form.inspectors.isEmpty()) Text("Ningún fiscalizador agregado.")
                form.inspectors.forEachIndexed { index, inspector ->
                    SelectedItem(if (inspector.equals(username, ignoreCase = true)) "Tú · $inspector" else inspector, readOnly) {
                        form = form.copy(inspectors = form.inspectors.filterIndexed { i, _ -> i != index })
                    }
                }
                if (!readOnly) {
                    errors["inspectors"]?.let { InspectionMessage(it, error = true) }
                    OutlinedButton(
                        onClick = { showInspector = true },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).focusRequester(focus.getValue("inspectors")),
                        shape = MaterialTheme.shapes.small,
                    ) { Text("Agregar compañero") }
                }
            }
        }
        Anchor(anchors["cometidoNumber"]) {
            InspectionField("N.º de cometido (opcional)", form.cometidoNumber, readOnly, errors["cometidoNumber"],
                hint = "Solo si esta inspección es parte de un cometido.", focus = focus["cometidoNumber"]) {
                form = form.copy(cometidoNumber = it)
            }
        }
        Anchor(anchors["observations"]) {
            InspectionField("Observaciones", form.observations, readOnly, errors["observations"], minLines = 3,
                hint = "Lo que viste y no cabe en los otros campos.", focus = focus["observations"]) {
                form = form.copy(observations = it)
            }
        }

        FormStep(7, "Cierre")
        ReportSignature("Firma de la persona fiscalizada", form.signature, editable = !readOnly && !finalized) {
            form = form.copy(signature = it)
        }
        if (signatureError) InspectionMessage("Registra una firma para cerrar la inspección.", error = true)
        if (onCreateCitation != null && !readOnly && !editing && !finalized) FieldPanel {
            Text("¿Detectaste una infracción?", color = Ink, style = MaterialTheme.typography.titleMedium)
            Text("Crea la citación desde aquí. Guardamos esta inspección y la citación queda vinculada con su lugar, fecha, hora, ubicación y RUT.",
                style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(
                onClick = {
                    val request = form.toRequest()
                    viewModel.updateDraft(draft.id, request)
                    onCreateCitation(request.copy(documentId = draft.documentId))
                },
                enabled = canSave,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Crear citación") }
        }
        if (!readOnly) {
            if (critical || failed != null) {
                Anchor(anchors["reason"]) {
                    InspectionField("Motivo del cambio", form.reason, false, errors["reason"], minLines = 2,
                        focus = focus["reason"], required = critical) {
                        form = form.copy(reason = it)
                    }
                }
            }
            state.error?.let { InspectionMessage(it, error = true) }
            state.notice?.let { InspectionMessage(it) }
            if (saving) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (showErrors && errors.isNotEmpty()) {
                InspectionMessage(if (errors.size == 1) "Revisa 1 campo marcado en rojo." else "Revisa ${errors.size} campos marcados en rojo.", error = true)
            }
            if (signatureError || evidenceError) {
                InspectionMessage("Para cerrar se necesita una foto y una firma.", error = true)
            }
            if (canClose) {
                Button(
                    onClick = {
                        showErrors = true
                        validationAttempt++
                        showCloseErrors = true
                        showClose = form.inputErrors(showRequired = true, placeOptions).isEmpty() &&
                            (!critical || form.reason.isNotBlank()) && form.reason.trim().length <= 500 &&
                            form.signature.isNotBlank() && hasEvidence
                    },
                    enabled = canSave,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.small,
                ) { Text("Cerrar inspección") }
            }
            if (!editing && draft.status == "BORRADOR" && !state.newDraft) TextButton(
                onClick = { showDelete = true },
                enabled = canSave,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Eliminar inspección") }
        }
    }
    if (!readOnly) ActionBar {
        if (!editing) OutlinedButton(
            onClick = { viewModel.updateDraft(draft.id, form.toRequest()) },
            enabled = canSave,
            modifier = Modifier.weight(1f).heightIn(min = 56.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("Seguir después", textAlign = TextAlign.Center) }
        SignalButton(
            when {
                failed != null -> "Guardar corrección"
                editing -> "Guardar cambios"
                else -> "Dejar lista para enviar"
            },
            onClick = {
                showErrors = true
                validationAttempt++
                if (form.inputErrors(showRequired = true, placeOptions).isEmpty() &&
                    (!critical || form.reason.isNotBlank()) && form.reason.trim().length <= 500) {
                    if (failed != null) viewModel.correctEdit(draft.id, form.toRequest())
                    else if (editing) viewModel.saveEdit(draft.id, form.toRequest())
                    else showReady = true
                }
            },
            modifier = Modifier.weight(if (editing) 1f else 1.5f),
            enabled = canSave,
        )
    }
    }

    if (showSpecies) {
        SpeciesPicker(state.species, form.speciesIds, multiple = true, onDismiss = { showSpecies = false }) { selected ->
            form = form.copy(speciesIds = selected)
            showSpecies = false
        }
    }
    if (showInspector) {
        AddInspectorDialog(
            username = username,
            onDismiss = { showInspector = false },
            onConfirm = { name ->
                form = form.copy(inspectors = form.inspectors + name)
                showInspector = false
            },
        )
    }
    if (showDate) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = pickerMillis(form.eventDate))
        DatePickerDialog(
            onDismissRequest = { showDate = false },
            confirmButton = {
                TextButton(onClick = {
                    picker.selectedDateMillis?.let { form = form.copy(eventDate = pickerDate(it)) }
                    showDate = false
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Listo") }
            },
            dismissButton = { TextButton(onClick = { showDate = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancelar") } },
        ) { DatePicker(picker) }
    }
    if (showTime) {
        val now = LocalTime.now()
        val current = runCatching { LocalTime.parse(form.eventTime.trim().padStart(5, '0')) }.getOrNull() ?: now
        val picker = rememberTimePickerState(current.hour, current.minute, is24Hour = true)
        AlertDialog(
            onDismissRequest = { showTime = false },
            title = { Text("Hora del hecho") },
            text = { TimePicker(picker) },
            confirmButton = {
                TextButton(onClick = {
                    form = form.copy(eventTime = "%02d:%02d".format(picker.hour, picker.minute))
                    showTime = false
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Listo") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        form = form.copy(eventTime = "%02d:%02d".format(now.hour, now.minute))
                        showTime = false
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Ahora") }
                    TextButton(onClick = { showTime = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancelar") }
                }
            },
        )
    }
    if (showDelete) {
        InspectionConfirmDialog(
            title = "Eliminar inspección",
            message = "¿Quieres eliminar esta inspección del dispositivo? Esta acción es irreversible.",
            action = "Eliminar",
            onDismiss = { showDelete = false },
        ) {
            showDelete = false
            viewModel.deleteDraft(draft.id)
        }
    }
    if (showLeave) {
        AlertDialog(
            onDismissRequest = { showLeave = false },
            title = { Text(if (state.newDraft) "Salir de la inspección" else "Salir de la edición") },
            text = {
                Text(if (state.newDraft) "Puedes guardarla para seguir después o descartarla. Si la descartas, se borran sus datos, fotos y firma, y el folio queda disponible para la próxima inspección."
                    else "Se perderán los cambios que aún no guardaste.")
            },
            confirmButton = {
                if (state.newDraft) Button(onClick = {
                    showLeave = false
                    viewModel.updateDraft(draft.id, form.toRequest())
                }) { Text("Seguir después") }
                else TextButton(onClick = { showLeave = false; onBack() }) { Text("Salir sin guardar") }
            },
            dismissButton = {
                Column(horizontalAlignment = Alignment.End) {
                    if (state.newDraft) TextButton(onClick = { showLeave = false; onBack() }) { Text("Descartar") }
                    TextButton(onClick = { showLeave = false }) { Text("Seguir editando") }
                }
            },
        )
    }
    if (showReady) {
        InspectionConfirmDialog(
            title = "Dejar lista para enviar",
            message = "La inspección queda en la cola y se envía sola cuando haya señal.",
            action = "Confirmar",
            onDismiss = { showReady = false },
        ) {
            showReady = false
            viewModel.updateDraft(draft.id, form.toRequest(), markReady = true)
        }
    }
    if (showClose) {
        InspectionConfirmDialog(
            title = "Cerrar inspección",
            message = "El cierre y los cambios del formulario se guardarán en la cola de sincronización.",
            action = "Cerrar",
            onDismiss = { showClose = false },
        ) {
            showClose = false
            viewModel.updateDraft(draft.id, form.toRequest(), isClose = true)
        }
    }
}

@Composable
private fun ProgressCard(missing: List<Pair<String, String>>, onJump: (String) -> Unit) {
    val total = inspectionRequiredFields.size
    val done = total - missing.size
    FieldPanel {
        Text(when (missing.size) {
            0 -> "Datos completos"
            1 -> "Te falta 1 dato"
            else -> "Te faltan ${missing.size} datos"
        }, color = Ink, style = MaterialTheme.typography.titleLarge)
        Row(
            Modifier.fillMaxWidth().semantics { contentDescription = "$done de $total datos obligatorios completos" },
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            repeat(total) { index ->
                Box(Modifier.weight(1f).height(8.dp).background(
                    if (index < done) Ink else MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.extraSmall,
                ))
            }
        }
        if (missing.isEmpty()) {
            Text("Ya puedes dejarla lista para enviar. Para cerrarla necesitas al menos una foto y la firma.",
                style = MaterialTheme.typography.bodyMedium)
        } else {
            Text("Toca un dato para ir a él. Los campos con * son obligatorios.", style = MaterialTheme.typography.bodyMedium)
            ChipRow {
                missing.forEach { (key, label) -> AssistChip(onClick = { onJump(key) }, label = { Text(label) }) }
            }
        }
    }
}

@Composable
private fun FormStep(number: Int, title: String) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalDivider(thickness = 2.dp, color = Ink)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.defaultMinSize(minWidth = 34.dp, minHeight = 34.dp).background(Ink, CircleShape), contentAlignment = Alignment.Center) {
                Text("$number", color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
            FieldSectionTitle(title)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Anchor(requester: BringIntoViewRequester?, content: @Composable () -> Unit) {
    Box(if (requester != null) Modifier.bringIntoViewRequester(requester) else Modifier) { content() }
}

@Composable
private fun Segmented(
    label: String,
    value: String,
    options: List<String>,
    readOnly: Boolean,
    error: String?,
    help: String? = null,
    onSelect: (String) -> Unit,
) {
    val selected = options.firstOrNull { it.equals(value.trim(), ignoreCase = true) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (readOnly) label else "$label *", style = MaterialTheme.typography.bodyLarge)
        if (readOnly) {
            Text(selected ?: value.ifBlank { "Sin dato" }, style = MaterialTheme.typography.titleMedium)
        } else {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                options.forEach { option ->
                    val active = option == selected
                    Surface(
                        Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
                            .selectable(active, role = Role.RadioButton) { onSelect(option) },
                        shape = MaterialTheme.shapes.small,
                        color = if (active) Chart else Sheet,
                        contentColor = if (active) Color.White else Ink,
                        border = BorderStroke(if (error != null) 2.dp else 1.5.dp, if (error != null) MaterialTheme.colorScheme.error else Ink),
                    ) {
                        Box(Modifier.padding(horizontal = 6.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(option, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
            help?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            error?.let { InspectionMessage(it, error = true) }
        }
    }
}

@Composable
private fun PickerField(
    label: String,
    value: String,
    icon: ImageVector,
    readOnly: Boolean,
    error: String?,
    focus: FocusRequester?,
    onClick: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (readOnly) label else "$label *", style = MaterialTheme.typography.bodyLarge)
        if (readOnly) {
            Text(value.ifBlank { "Sin dato" }, style = MaterialTheme.typography.titleMedium)
        } else {
            OutlinedButton(
                onClick = onClick,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (focus != null) Modifier.focusRequester(focus) else Modifier),
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(if (error != null) 2.dp else 1.dp,
                    if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline),
            ) {
                Icon(icon, contentDescription = null, Modifier.padding(end = 10.dp).size(22.dp))
                Text(value.ifBlank { "Elegir" }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text("Cambiar", style = MaterialTheme.typography.labelLarge)
            }
            error?.let { InspectionMessage(it, error = true) }
        }
    }
}

@Composable
private fun ControlChip(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    FilterChip(
        selected = checked,
        onClick = { onChange(!checked) },
        label = { Text(label) },
        enabled = enabled,
        leadingIcon = if (checked) ({ Icon(Icons.Filled.Check, contentDescription = null, Modifier.size(18.dp)) }) else null,
    )
}

@Composable
private fun InspectionField(
    label: String,
    value: String,
    readOnly: Boolean,
    error: String?,
    hint: String? = null,
    minLines: Int = 1,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    focus: FocusRequester? = null,
    required: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    val message = if (readOnly) null else error ?: hint
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .then(if (focus != null) Modifier.focusRequester(focus) else Modifier),
        readOnly = readOnly,
        label = { Text(if (required && !readOnly) "$label *" else label) },
        singleLine = minLines == 1,
        minLines = minLines,
        keyboardOptions = keyboardOptions,
        isError = !readOnly && error != null,
        supportingText = if (message != null) ({ Text(message) }) else null,
    )
}

@Composable
private fun InspectionChoice(
    label: String,
    value: String,
    options: List<String>,
    readOnly: Boolean,
    error: String?,
    focus: FocusRequester? = null,
    required: Boolean = false,
    onSelected: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = options.firstOrNull { it.equals(value, ignoreCase = true) } ?: value
    Column {
        Text(if (required && !readOnly) "$label *" else label, style = MaterialTheme.typography.bodyLarge)
        if (readOnly) {
            Text(selected.ifBlank { "Sin dato" })
        } else {
            Box {
                OutlinedButton(
                    onClick = { expanded = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .then(if (focus != null) Modifier.focusRequester(focus) else Modifier),
                    shape = MaterialTheme.shapes.small,
                ) { Text(selected.ifBlank { "Seleccionar" }) }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    options.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(option) },
                            onClick = {
                                onSelected(option)
                                expanded = false
                            },
                        )
                    }
                }
            }
            error?.let { InspectionMessage(it, error = true) }
        }
    }
}

@Composable
private fun SelectedItem(label: String, readOnly: Boolean, onRemove: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (!readOnly) TextButton(onClick = onRemove, modifier = Modifier.heightIn(min = 48.dp)) { Text("Quitar") }
    }
}

@Composable
private fun AddInspectorDialog(username: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            Button(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) { Text("Agregar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
        title = { Text("Agregar compañero") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Usuario SMFI del fiscalizador") },
                supportingText = { Text("El mismo usuario con que inicia sesión. Ej. $username") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Email),
            )
        },
    )
}

@Composable
private fun InspectionConfirmDialog(
    title: String,
    message: String,
    action: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { Button(onClick = onConfirm) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
        title = { Text(title) },
        text = { Text(message) },
    )
}

private val localDateFormat = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT)
private val timeFormat = Regex("""([01]?\d|2[0-3]):[0-5]\d(?::\d{2})?""")
private val rutFormat = Regex("""(\d{7,8})-([\dK])""")

private fun InspectionFormState.inputErrors(showRequired: Boolean, placeOptions: List<String>): Map<String, String> = buildMap {
    fun required(key: String, value: String) {
        if (showRequired && value.isBlank()) put(key, "Campo obligatorio.")
    }

    fun choice(key: String, value: String, options: List<String>) {
        required(key, value)
        if (value.isNotBlank() && options.none { it.equals(value.trim(), ignoreCase = true) }) {
            put(key, "Selecciona una opción de la lista.")
        }
    }

    choice("comuna", comuna, communes)
    choice("lugar", lugar, placeOptions)
    choice("placeType", placeType, placeTypes)
    choice("adminMeasure", adminMeasure, measures)
    required("unit", unit)
    required("tool", tool)
    required("rut", rut)
    required("eventDate", eventDate)
    required("eventTime", eventTime)
    if (rut.isNotBlank() && !validRut(rut)) put("rut", "Ingresa un RUT válido, incluido el dígito verificador.")
    if (eventDate.isNotBlank() && !validDate(eventDate)) put("eventDate", "Ingresa una fecha válida.")
    if (eventTime.isNotBlank() && !timeFormat.matches(eventTime.trim())) put("eventTime", "Ingresa una hora válida.")
    if (showRequired && speciesIds.isEmpty()) put("speciesIds", "Selecciona al menos una especie.")
    if (speciesIds.size > 50) put("speciesIds", "Selecciona hasta 50 especies.")
    if (showRequired && inspectors.isEmpty()) put("inspectors", "Agrega al menos un fiscalizador.")
    if (inspectors.size > 50) put("inspectors", "Agrega hasta 50 fiscalizadores.")
    if (unit.trim().length > 120) put("unit", "Usa hasta 120 caracteres.")
    if (tool.trim().length > 120) put("tool", "Usa hasta 120 caracteres.")
    if (observations.trim().length > 2000) put("observations", "Usa hasta 2000 caracteres.")
    if (cometidoNumber.trim().length > 40) put("cometidoNumber", "Usa hasta 40 caracteres.")
}

private fun validDate(value: String): Boolean {
    val date = value.trim()
    return runCatching { LocalDate.parse(date) }.isSuccess ||
        runCatching { LocalDate.parse(date, localDateFormat) }.isSuccess
}

private fun validRut(value: String): Boolean {
    val clean = value.trim().replace(".", "").replace(" ", "").uppercase()
    val match = rutFormat.matchEntire(clean) ?: return false
    val (body, verifier) = match.destructured
    val sum = body.reversed().mapIndexed { index, digit -> (digit - '0') * (2 + index % 6) }.sum()
    val expected = when (val remainder = 11 - sum % 11) {
        11 -> "0"
        10 -> "K"
        else -> remainder.toString()
    }
    return verifier == expected
}

@Composable
internal fun CameraEvidenceSection(
    onEvidenceCaptured: (Uri, String, Int, String) -> Unit,
    onDismiss: () -> Unit,
    onPrivatePhoto: ((ByteArray) -> Unit)? = null,
) {
    val context = LocalContext.current
    var permitted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permitted = it
    }

    if (!permitted) {
        Text("Para capturar una foto, permite el acceso a la cámara.")
        Button(
            onClick = { requestPermission.launch(Manifest.permission.CAMERA) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("Permitir cámara") }
        TextButton(onClick = onDismiss) { Text("Cancelar") }
        return
    }

    val owner = LocalLifecycleOwner.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val previewView = remember(context) {
        PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    DisposableEffect(owner, previewView) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val capture = ImageCapture.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(Size(1024, 768), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                ).build(),
            )
            .setJpegQuality(70)
            .build()
        var provider: ProcessCameraProvider? = null
        var disposed = false
        providerFuture.addListener({
            if (!disposed) {
                try {
                    val readyProvider = providerFuture.get()
                    readyProvider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                    provider = readyProvider
                    imageCapture = capture
                } catch (_: Exception) {
                    error = "No se pudo abrir la cámara."
                }
            }
        }, mainExecutor)
        onDispose {
            disposed = true
            provider?.unbind(preview, capture)
        }
    }

    if (error == null || imageCapture != null) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxWidth().height(240.dp),
        )
    }
    error?.let { InspectionMessage(it, error = true) }
    if (capturing || (imageCapture == null && error == null)) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    Button(
        onClick = {
            val camera = imageCapture ?: return@Button
            capturing = true
            error = null
            if (onPrivatePhoto != null) {
                val content = ByteArrayOutputStream()
                val output = ImageCapture.OutputFileOptions.Builder(content).build()
                camera.takePicture(output, Dispatchers.IO.asExecutor(), object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                        val bytes = content.toByteArray()
                        mainExecutor.execute {
                            capturing = false
                            if (bytes.size in 1..SyncRepository.MAX_EVIDENCE_BYTES) onPrivatePhoto(bytes)
                            else error = "La foto supera 500 KB. Intenta otra captura."
                        }
                    }
                    override fun onError(exception: ImageCaptureException) {
                        mainExecutor.execute {
                            capturing = false
                            error = "No se pudo capturar la foto. Inténtalo de nuevo."
                        }
                    }
                })
                return@Button
            }
            val fileName = "evidence_${UUID.randomUUID()}.jpg"
            val directory = File(context.filesDir, "evidencias").apply { mkdirs() }
            if (!directory.isDirectory) {
                capturing = false
                error = "No se pudo abrir la carpeta de evidencias."
                return@Button
            }
            val file = File(directory, fileName)
            val output = ImageCapture.OutputFileOptions.Builder(file).build()
            camera.takePicture(output, Dispatchers.IO.asExecutor(), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    val size = file.length()
                    val hash = if (size in 1L..SyncRepository.MAX_EVIDENCE_BYTES.toLong()) {
                        runCatching { photoSha256(file) }.getOrNull()
                    } else null
                    val photoError = when {
                        size > SyncRepository.MAX_EVIDENCE_BYTES -> "La foto supera 500 KB. Intenta otra captura."
                        hash == null -> "No se pudo leer la foto."
                        else -> null
                    }
                    if (photoError != null) file.delete()
                    mainExecutor.execute {
                        capturing = false
                        error = photoError
                        if (hash != null) {
                            onEvidenceCaptured(Uri.fromFile(file), fileName, size.toInt(), hash)
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    file.delete()
                    mainExecutor.execute {
                        capturing = false
                        error = "No se pudo capturar la foto. Inténtalo de nuevo."
                    }
                }
            })
        },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        enabled = imageCapture != null && !capturing,
    ) { Text(if (capturing) "Guardando foto…" else "Capturar foto") }
    TextButton(onClick = onDismiss, enabled = !capturing) { Text("Cerrar cámara") }
}

private fun photoSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var read = input.read(buffer)
        while (read != -1) {
            digest.update(buffer, 0, read)
            read = input.read(buffer)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
