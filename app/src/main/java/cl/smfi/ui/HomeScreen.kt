package cl.smfi.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.SetMeal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val todayFormat = DateTimeFormatter.ofPattern("EEEE d 'de' MMMM", Locale.forLanguageTag("es-CL"))

@Composable
fun HomeScreen(
    state: AuthUiState,
    pending: HomePendingCounts?,
    onNewInspection: () -> Unit,
    onOpenPending: () -> Unit,
    onOpenInspections: () -> Unit,
    onOpenEvidenceGallery: () -> Unit,
    onOpenCitations: () -> Unit,
    onOpenCaptureHistory: () -> Unit,
    onOpenOcr: () -> Unit,
    onOpenAudit: () -> Unit,
) {
    val session = state.session
    val role = session?.role
    Column(Modifier.fillMaxSize().background(Paper)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SmfiBrandHeader(online = state.online)
            Box(Modifier.fillMaxWidth().background(Chart)) {
                Isolines(Modifier.matchParentSize(), Color.White.copy(alpha = 0.16f))
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column {
                        Text(LocalDate.now().format(todayFormat).replaceFirstChar { it.uppercase() },
                            color = Signal, style = MaterialTheme.typography.titleMedium)
                        Text(session?.let { it.fullName.ifBlank { it.username } } ?: "Sin sesión",
                            Modifier.semantics { heading() }, color = Color.White, style = MaterialTheme.typography.headlineMedium)
                        if (role != null) {
                            Text(role.lowercase().replaceFirstChar { it.uppercase() }, color = Color.White.copy(alpha = 0.85f),
                                style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    PendingCounters(pending, onOpenPending)
                }
            }
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.notice?.let { FieldNotice(it) }
                    state.error?.let { FieldNotice(it, error = true) }
                }
                FieldSectionTitle("Módulos", Modifier.padding(horizontal = 16.dp))
                val modules = buildList {
                    add(MenuEntry("Mis fiscalizaciones", Icons.AutoMirrored.Outlined.Assignment, onOpenInspections))
                    if (role == "FISCALIZADOR" || role == "CERTIFICADOR") {
                        add(MenuEntry("Historial de capturas", Icons.Outlined.SetMeal, onOpenCaptureHistory))
                    }
                    if (role == "FISCALIZADOR" || role == "ADMINISTRADOR") {
                        add(MenuEntry("Citaciones", Icons.Outlined.Description, onOpenCitations))
                        add(MenuEntry("Escaneo con OCR", Icons.Outlined.CropFree, onOpenOcr))
                    }
                    add(MenuEntry("Galería de evidencias", Icons.Outlined.Image, onOpenEvidenceGallery))
                    if (role == "ADMINISTRADOR") {
                        add(MenuEntry("Auditoría", Icons.AutoMirrored.Outlined.FactCheck, onOpenAudit))
                    }
                }
                Column {
                    HorizontalDivider(thickness = 2.dp, color = Ink)
                    modules.forEach { entry ->
                        MenuActionButton(entry.title, entry.icon, entry.onClick, Modifier.fillMaxWidth())
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
        if (role == "FISCALIZADOR") ActionBar {
            SignalButton("Nueva inspección", onNewInspection, Modifier.fillMaxWidth().heightIn(min = 64.dp), icon = Icons.Outlined.Add)
        }
    }
}

private data class MenuEntry(val title: String, val icon: ImageVector, val onClick: () -> Unit)

@Composable
private fun PendingCounters(pending: HomePendingCounts?, onClick: () -> Unit) {
    val total = pending?.let { it.incomplete + it.awaitingSync + it.needsAttention }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Counter("Por completar", pending?.incomplete, SmfiStatus.neutral, onClick, Modifier.weight(1f).fillMaxHeight())
            Counter("Por sincronizar", pending?.awaitingSync, SmfiStatus.info.copy(border = Color.White), onClick, Modifier.weight(1f).fillMaxHeight())
            Counter("Por revisar", pending?.needsAttention, SmfiStatus.error.copy(border = Color.White), onClick, Modifier.weight(1f).fillMaxHeight())
        }
        Text(when (total) {
            null -> "Leyendo pendientes del equipo…"
            0 -> "Todo al día en este equipo."
            else -> "Toca un contador para ver los pendientes."
        }, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Counter(label: String, value: Int?, active: StatusTone, onClick: () -> Unit, modifier: Modifier) {
    val tone = if ((value ?: 0) > 0) active else StatusTone(Sheet, Ink, Ink)
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 88.dp).semantics { contentDescription = "$label: ${value ?: "—"}" },
        color = tone.container, contentColor = tone.content, shape = MaterialTheme.shapes.small,
        border = tone.border?.let { BorderStroke(2.dp, it) },
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text(value?.toString() ?: "—", style = MaterialTheme.typography.displaySmall)
            Text(label.uppercase(), style = MaterialTheme.typography.labelMedium.copy(fontFamily = Condensed),
                textAlign = TextAlign.Start, maxLines = 2)
        }
    }
}

@Composable
internal fun MenuActionButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tile: Boolean = false,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = if (tile) 72.dp else 64.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = if (enabled) Ink else MaterialTheme.colorScheme.outline,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Surface(color = Paper, shape = MaterialTheme.shapes.small, border = BorderStroke(1.5.dp, Ink)) {
                Icon(icon, contentDescription = null, Modifier.padding(8.dp).size(24.dp))
            }
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, Modifier.size(26.dp))
        }
    }
}
