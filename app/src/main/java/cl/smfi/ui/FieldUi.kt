package cl.smfi.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

@Composable
internal fun FieldScreenHeader(title: String, onBack: () -> Unit, subtitle: String? = null) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Volver", tint = Ink)
            }
            Text(title, Modifier.weight(1f).semantics { heading() }, color = Ink,
                style = MaterialTheme.typography.headlineSmall)
        }
        if (subtitle != null) {
            Text(subtitle, Modifier.padding(start = 48.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun FieldSectionTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier.semantics { heading() }, color = Ink, style = MaterialTheme.typography.titleLarge)
}

@Composable
internal fun FieldPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
internal fun FieldNotice(text: String, error: Boolean = false) {
    val tone = if (error) SmfiStatus.error else SmfiStatus.info
    Surface(
        Modifier.fillMaxWidth().semantics { liveRegion = if (error) LiveRegionMode.Assertive else LiveRegionMode.Polite },
        color = tone.container,
        contentColor = tone.content,
        shape = MaterialTheme.shapes.small,
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (error) Icons.Outlined.ErrorOutline else Icons.Outlined.Info, contentDescription = null, Modifier.size(22.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun SignalButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 56.dp),
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(2.dp, if (enabled) Ink else MaterialTheme.colorScheme.outlineVariant),
        colors = ButtonDefaults.buttonColors(containerColor = Signal, contentColor = Ink),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, Modifier.size(24.dp).padding(end = 2.dp))
        Text(label.uppercase(), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

internal fun statusTone(status: String): Pair<StatusTone, ImageVector> = when (status) {
    "SINCRONIZADO", "CERRADA", "CUMPLIDA" -> SmfiStatus.success to Icons.Outlined.CheckCircle
    "LISTO_PARA_SINCRONIZAR", "PENDIENTE" -> SmfiStatus.info to Icons.Outlined.CloudUpload
    "EN_SINCRONIZACION" -> SmfiStatus.info to Icons.Outlined.Sync
    "ERROR_SINCRONIZACION", "CONFLICTO", "RECHAZADO" -> SmfiStatus.error to Icons.Outlined.ErrorOutline
    "ANULADO", "ANULADA" -> SmfiStatus.closed to Icons.Outlined.Block
    "ARCHIVADO", "ARCHIVADA" -> SmfiStatus.closed to Icons.Outlined.Inventory2
    else -> SmfiStatus.neutral to Icons.Outlined.EditNote
}

@Composable
internal fun StatusChip(status: String, label: String = inspectionStatus(status)) {
    val (tone, icon) = statusTone(status)
    ToneChip(label, tone, icon)
}

@Composable
internal fun ToneChip(label: String, tone: StatusTone = SmfiStatus.neutral, icon: ImageVector? = null) {
    Surface(
        Modifier.heightIn(min = 32.dp).clearAndSetSemantics { contentDescription = label },
        color = tone.container, contentColor = tone.content, shape = MaterialTheme.shapes.small,
        border = tone.border?.let { BorderStroke(1.5.dp, it) },
    ) {
        Row(Modifier.padding(horizontal = 9.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (icon != null) Icon(icon, contentDescription = null, Modifier.size(18.dp))
            Text(label.uppercase(), style = MaterialTheme.typography.labelLarge.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 240.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChipRow(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}

@Composable
internal fun DetailRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Text(label.uppercase(), style = MaterialTheme.typography.labelMedium.copy(fontFamily = Condensed),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value.ifBlank { "—" }, style = MaterialTheme.typography.bodyLarge, color = Ink)
    }
}

@Composable
internal fun ActionBar(content: @Composable RowScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = Sheet) {
        Column {
            HorizontalDivider(thickness = 2.dp, color = Ink)
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}

@Composable
internal fun Isolines(modifier: Modifier, color: Color, lines: Int = 7) {
    Canvas(modifier) {
        val step = size.height / (lines + 1)
        for (line in 1..lines) {
            val path = Path()
            val base = step * line
            val amplitude = step * (0.35f + 0.08f * (line % 3))
            val phase = line * 0.9f
            var x = 0f
            path.moveTo(0f, base)
            while (x <= size.width) {
                val t = x / size.width
                val y = base + amplitude * sin((t * 2.3f * PI + phase).toFloat()) + amplitude * 0.4f * sin((t * 5.1f * PI + phase * 1.7f).toFloat())
                path.lineTo(x, y)
                x += 6f
            }
            drawPath(path, color, style = Stroke(width = if (line % 4 == 0) 2.2f else 1.2f))
        }
        drawCircle(color, radius = step * 0.18f, center = Offset(size.width * 0.82f, step * 2.2f), style = Stroke(1.2f))
    }
}
