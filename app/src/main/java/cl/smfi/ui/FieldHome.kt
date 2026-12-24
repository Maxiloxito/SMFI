package cl.smfi.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DirectionsBoat
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.SetMeal
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cl.smfi.SmfiApplication
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.inspectionRequiredFields
import cl.smfi.demo.DemoData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val todayFormat = DateTimeFormatter.ofPattern("EEEE d 'de' MMMM", Locale.forLanguageTag("es-CL"))

internal fun missingSummary(missing: List<String>): String {
    val words = missing.map { if (it == it.uppercase()) it else it.lowercase() }
    val shown = if (words.size > 3) words.take(3) + "${words.size - 3} más" else words
    return if (shown.size <= 1) shown.joinToString() else shown.dropLast(1).joinToString(", ") + " y " + shown.last()
}

@Composable
internal fun FieldHomeScreen(
    state: AuthUiState,
    reports: List<InspectionInboxItem>?,
    onNewInspection: () -> Unit,
    onNewRecord: (String) -> Unit,
    onOpenRecord: (InspectionInboxItem) -> Unit,
    onOpenPending: () -> Unit,
    onOpenRecords: () -> Unit,
    onOpenCatalogs: () -> Unit,
) {
    val session = state.session
    var choosing by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf(false) }
    val drafts = reports.orEmpty().filter { it.group() == RecordGroup.UNFINISHED }.sortedByDescending { instantOrNull(it.createdAt) }
    val pending = reports.orEmpty().count { it.group() == RecordGroup.PENDING }
    val problems = reports.orEmpty().count { it.group() == RecordGroup.PROBLEM }
    Column(Modifier.fillMaxSize().background(Paper)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SmfiBrandHeader(online = state.online)
            Box(Modifier.fillMaxWidth().background(Chart)) {
                Isolines(Modifier.matchParentSize(), Color.White.copy(alpha = 0.16f))
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(LocalDate.now().format(todayFormat).replaceFirstChar { it.uppercase() },
                        color = Signal, style = MaterialTheme.typography.titleMedium)
                    Text("Hola, ${session?.let { it.fullName.ifBlank { it.username }.substringBefore(' ') } ?: ""}",
                        Modifier.semantics { heading() }, color = Color.White, style = MaterialTheme.typography.headlineMedium)
                    Text(if (state.online) "Con señal: lo que dejes listo se envía solo." else "Sin señal: todo queda guardado en este equipo.",
                        color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyLarge)
                }
            }
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                state.notice?.let { FieldNotice(it) }
                state.error?.let { FieldNotice(it, error = true) }
                FieldSectionTitle("Sin terminar")
                when {
                    reports == null -> Text("Leyendo los registros del equipo…")
                    drafts.isEmpty() -> Text("No tienes registros sin terminar.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> drafts.take(3).forEach { item -> DraftCard(item) { onOpenRecord(item) } }
                }
                if (drafts.size > 3) TextButton(onClick = onOpenRecords, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Ver los ${drafts.size} en Mis registros")
                }
                if (pending > 0) InfoRow(Icons.Outlined.CloudUpload, if (pending == 1) "1 registro por enviar" else "$pending registros por enviar",
                    "Se envían solos cuando haya señal.", SmfiStatus.info, onOpenPending)
                if (problems > 0) InfoRow(Icons.Outlined.ErrorOutline, if (problems == 1) "1 registro con problemas" else "$problems registros con problemas",
                    "Revísalos para poder enviarlos.", SmfiStatus.error, onOpenPending)
                FieldSectionTitle("Consultar en terreno")
                Column {
                    HorizontalDivider(thickness = 2.dp, color = Ink)
                    MenuActionButton("Guía de especies", Icons.Outlined.SetMeal, { guide = true }, Modifier.fillMaxWidth())
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    MenuActionButton("Vedas y catálogos", Icons.AutoMirrored.Outlined.MenuBook, onOpenCatalogs, Modifier.fillMaxWidth())
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
        ActionBar {
            OutlinedButton(
                onClick = { choosing = true },
                modifier = Modifier.weight(1f).heightIn(min = 64.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Otro registro", textAlign = TextAlign.Center) }
            SignalButton("Nueva inspección", onNewInspection, Modifier.weight(1.5f).heightIn(min = 64.dp), icon = Icons.Outlined.Add)
        }
    }
    if (choosing) NewRecordChooser({ choosing = false }) { type ->
        choosing = false
        if (type == "INSPECCION") onNewInspection() else onNewRecord(type)
    }
    if (guide) {
        val container = (LocalContext.current.applicationContext as SmfiApplication).container
        val species by produceState(emptyList<CatalogSpeciesEntity>()) {
            value = runCatching { container.catalogRepository.getActiveSpecies() }.getOrDefault(emptyList())
        }
        SpeciesPicker(species, emptyList(), multiple = false, onDismiss = { guide = false }, onConfirm = null)
    }
}

@Composable
private fun DraftCard(item: InspectionInboxItem, onContinue: () -> Unit) {
    val missing = item.missing
    FieldPanel {
        ChipRow {
            ToneChip(inspectionType(item.documentType))
            StatusChip(item.status)
        }
        Text(item.lugar.ifBlank { "Lugar por completar" }, color = Ink, style = MaterialTheme.typography.titleMedium)
        Text("Creación: ${createdLabel(item.createdAt)}", color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
        if (missing != null) {
            val total = inspectionRequiredFields.size
            Text(if (missing.isEmpty()) "Datos completos" else "Falta: ${missingSummary(missing)}", style = MaterialTheme.typography.bodyLarge)
            LinearProgressIndicator(
                progress = { (total - missing.size).toFloat() / total },
                modifier = Modifier.fillMaxWidth().height(8.dp),
                color = Ink,
                trackColor = MaterialTheme.colorScheme.outlineVariant,
            )
            Text("${total - missing.size} de $total datos", style = MaterialTheme.typography.bodyMedium)
        }
        Button(
            onClick = onContinue,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
            colors = ButtonDefaults.buttonColors(containerColor = Chart, contentColor = Color.White),
        ) { Text("Continuar") }
    }
}

@Composable
private fun InfoRow(icon: ImageVector, title: String, detail: String, tone: StatusTone, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        shape = MaterialTheme.shapes.small,
        color = tone.container,
        contentColor = tone.content,
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, contentDescription = null, Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(detail, style = MaterialTheme.typography.bodyMedium)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null)
        }
    }
}

private data class RecordOption(val type: String, val title: String, val detail: String, val icon: ImageVector)

@Composable
internal fun NewRecordChooser(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val options = listOf(
        RecordOption("INSPECCION", "Inspección", "Fiscalización en caleta, planta o transporte. Es lo más común.",
            Icons.AutoMirrored.Outlined.FactCheck),
        RecordOption(FIELD_LANDING, "Control de desembarque", "Revisión de la descarga de una embarcación.", Icons.Outlined.DirectionsBoat),
        RecordOption(FIELD_CAPTURE, "Registro de captura", "Especie, cantidad y peso capturados.", Icons.Outlined.SetMeal),
        RecordOption(FIELD_CITATION, "Citación", "Va ligada a una inspección. Si estás en una inspección, créala desde ahí.",
            Icons.Outlined.Description),
        RecordOption(FIELD_COMETIDO, "Informe de cometido", "Salida a terreno: actividades, horario y participantes.", Icons.Outlined.EditNote),
    )
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Paper) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FieldScreenHeader("¿Qué vas a registrar?", onDismiss)
                options.forEachIndexed { index, option ->
                    val first = index == 0
                    Surface(
                        onClick = { onPick(option.type) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = if (first) Signal else Sheet,
                        contentColor = Ink,
                        border = BorderStroke(if (first) 2.dp else 1.dp, if (first) Ink else MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Icon(option.icon, contentDescription = null, Modifier.size(28.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(option.title, style = MaterialTheme.typography.titleMedium)
                                Text(option.detail, style = MaterialTheme.typography.bodyMedium)
                            }
                            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null)
                        }
                    }
                }
                Text("Todo se guarda solo mientras escribes.", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun FieldMoreScreen(
    onCitations: () -> Unit,
    onCaptureHistory: () -> Unit,
    onOcr: () -> Unit,
    onGallery: () -> Unit,
    onCatalogs: () -> Unit,
    onExport: () -> Unit,
    onSettings: () -> Unit,
    session: LocalSession? = null,
    online: Boolean = false,
) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FieldSectionTitle("Más opciones")
        Column {
            HorizontalDivider(thickness = 2.dp, color = Ink)
            listOf(
                Triple("Citaciones", Icons.Outlined.Description, onCitations),
                Triple("Historial de capturas", Icons.Outlined.SetMeal, onCaptureHistory),
                Triple("Escaneo con OCR", Icons.Outlined.CropFree, onOcr),
                Triple("Galería de evidencias", Icons.Outlined.Image, onGallery),
                Triple("Catálogos y vedas", Icons.AutoMirrored.Outlined.MenuBook, onCatalogs),
                Triple("Exportar informes", Icons.Outlined.Download, onExport),
                Triple("Configuración", Icons.Outlined.Settings, onSettings),
            ).forEach { (label, icon, action) ->
                MenuActionButton(label, icon, action, Modifier.fillMaxWidth())
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
        if (DemoData.available && session != null) DemoLoader(session, online)
    }
}

@Composable
private fun DemoLoader(session: LocalSession, online: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    TextButton({ confirm = true }, Modifier.heightIn(min = 48.dp), enabled = !busy) {
        Text(if (busy) "Cargando datos de demostración…" else "Cargar datos de demostración",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Datos de demostración") },
        text = { Text("Se crearán en esta cuenta inspecciones, capturas con fotos y citaciones de ejemplo. Úsalo solo con la cuenta de pruebas.") },
        confirmButton = {
            TextButton({
                confirm = false
                busy = true
                scope.launch {
                    result = try {
                        DemoData.seed(context, (context.applicationContext as SmfiApplication).container, session, online)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.message ?: "No se pudieron cargar los datos de demostración."
                    }
                    busy = false
                }
            }) { Text("Cargar") }
        },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancelar") } },
    )
}
