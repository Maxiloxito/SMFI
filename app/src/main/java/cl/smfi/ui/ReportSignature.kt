package cl.smfi.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cl.smfi.data.MAX_SIGNATURE_POINTS
import cl.smfi.data.SIGNATURE_SCALE
import cl.smfi.data.decodeSignature
import kotlin.math.roundToInt

@Composable
internal fun ReportSignature(label: String, value: String, editable: Boolean, onChange: (String) -> Unit) {
    Text(label, style = MaterialTheme.typography.titleMedium)
    val strokes = remember(value) { decodeSignature(value) }
    if (value.isNotBlank() && strokes.isEmpty()) {
        Text("Firma registrada")
        if (editable) TextButton(onClick = { onChange("") }) { Text("Borrar firma") }
        return
    }
    if (strokes.isEmpty()) Text(if (editable) "Sin firma. Toca «Firmar» para abrir el lienzo." else "Sin firma")
    else {
        val color = MaterialTheme.colorScheme.onSurface
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(SIGNATURE_ASPECT)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outline)
                .semantics { contentDescription = "Firma registrada: $label" },
        ) { strokes.forEach { drawSignatureStroke(it, color) } }
    }
    if (!editable) return
    var signing by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { signing = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (strokes.isEmpty()) "Firmar" else "Volver a firmar")
        }
        if (strokes.isNotEmpty()) TextButton(onClick = { onChange("") }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Borrar firma") }
    }
    if (signing) SignatureDialog(label, value, { onChange(it); signing = false }) { signing = false }
}

@Composable
private fun SignatureDialog(label: String, initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(initial) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, style = MaterialTheme.typography.titleLarge)
                Text("Dibuja la firma con el dedo dentro del recuadro.")
                SignaturePad(label, value, { value = it }, Modifier.fillMaxWidth().aspectRatio(SIGNATURE_ASPECT))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { value = value.substringBeforeLast('|', "") }, enabled = value.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Deshacer trazo") }
                    TextButton(onClick = { value = "" }, enabled = value.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) { Text("Limpiar") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Cancelar") }
                    Button(onClick = { onSave(value) }, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("Guardar firma") }
                }
            }
        }
    }
}

@Composable
private fun SignaturePad(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier) {
    val strokes = remember(value) { decodeSignature(value) }
    val remaining = MAX_SIGNATURE_POINTS - strokes.sumOf { it.size }
    val active = remember { mutableStateListOf<Pair<Float, Float>>() }
    val latestValue by rememberUpdatedState(value)
    val latestOnChange by rememberUpdatedState(onChange)
    val latestRemaining by rememberUpdatedState(remaining)
    val color = MaterialTheme.colorScheme.onSurface
    val gestures = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (latestRemaining <= 0 || size.width == 0 || size.height == 0) return@awaitEachGesture
            down.consume()
            val original = latestValue
            val limit = latestRemaining
            fun normalized(position: Offset): Pair<Float, Float> =
                ((position.x / size.width).coerceIn(0f, 1f) * SIGNATURE_SCALE).roundToInt().toFloat() to
                    ((position.y / size.height).coerceIn(0f, 1f) * SIGNATURE_SCALE).roundToInt().toFloat()

            active.add(normalized(down.position))
            try {
                var completed = false
                do {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    val point = normalized(change.position)
                    if (active.size < limit && active.last() != point) active.add(point)
                    change.consume()
                    completed = !change.pressed
                } while (!completed)
                if (completed && latestValue == original) {
                    val line = active.joinToString(";") { (x, y) -> "${x.toInt()},${y.toInt()}" }
                    latestOnChange(if (original.isEmpty()) line else "$original|$line")
                }
            } finally {
                active.clear()
            }
        }
    }
    Canvas(
        modifier
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.outline)
            .semantics { contentDescription = "Lienzo: $label" }
            .then(gestures),
    ) {
        strokes.forEach { drawSignatureStroke(it, color) }
        drawSignatureStroke(active, color)
    }
    if (remaining == 0) Text("Límite de trazos alcanzado. Puedes deshacer el último trazo.")
}

private const val SIGNATURE_ASPECT = 2.2f

private fun DrawScope.drawSignatureStroke(points: List<Pair<Float, Float>>, color: Color) {
    if (points.isEmpty()) return
    fun scaled(point: Pair<Float, Float>) = Offset(
        point.first / SIGNATURE_SCALE * size.width, point.second / SIGNATURE_SCALE * size.height,
    )
    var previous = scaled(points.first())
    if (points.size == 1) drawCircle(color, radius = 1.5.dp.toPx(), center = previous)
    for (index in 1 until points.size) {
        val next = scaled(points[index])
        drawLine(color, previous, next, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        previous = next
    }
}
