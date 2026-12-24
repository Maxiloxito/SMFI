package cl.smfi.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cl.smfi.data.repository.FieldPhoto
import cl.smfi.data.repository.FieldReportError
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.repository.CitationAttachments
import cl.smfi.data.repository.LocalSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal val LocalReportError = compositionLocalOf<List<FieldReportError>> { emptyList() }

@Composable
internal fun ReportField(label: String, value: String, onChange: (String) -> Unit) {
    val errors = LocalReportError.current
    val error = errors.firstOrNull { it.field == label || label.substringBefore(" de descarga") == it.field }
    val bring = remember { BringIntoViewRequester() }
    val focus = remember { FocusRequester() }
    LaunchedEffect(error) {
        if (error != null && error == errors.first()) {
            bring.bringIntoView()
            focus.requestFocus()
        }
    }
    val keyboard = when {
        label.startsWith("Correo") -> KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Email)
        label.startsWith("Teléfono") -> KeyboardOptions(keyboardType = KeyboardType.Phone)
        label.startsWith("RUT") -> KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false)
        else -> KeyboardOptions.Default
    }
    OutlinedTextField(value, onChange, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).bringIntoViewRequester(bring).focusRequester(focus),
        label = { Text(label) }, isError = error != null, supportingText = error?.let { { Text(it.message) } }, keyboardOptions = keyboard,
        singleLine = label !in setOf("Observaciones", "Actividades", "Motivo de actualización", "Motivo de anulación o archivo"))
}

@Composable
internal fun ReportChoice(label: String, value: String, options: Map<String, String>, onChange: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val errors = LocalReportError.current
    val error = errors.firstOrNull { it.field == label }
    val bring = remember { BringIntoViewRequester() }
    LaunchedEffect(error) { if (error != null && error == errors.first()) bring.bringIntoView() }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(bring), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = options.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { contentDescription = label },
                shape = MaterialTheme.shapes.small,
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val selected = options[value] ?: value.ifBlank {
                        if (options.isEmpty()) "Catálogo sin datos" else "Seleccionar"
                    }
                    Text(selected, Modifier.weight(1f))
                    Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = null)
                }
            }
            DropdownMenu(expanded, { expanded = false }) {
                options.forEach { (key, text) ->
                    DropdownMenuItem(
                        text = { Text(text, style = MaterialTheme.typography.bodyLarge) },
                        onClick = { onChange(key); expanded = false },
                    )
                }
            }
        }
        error?.let { InspectionMessage(it.message, error = true) }
    }
}

internal suspend fun importReportPhoto(context: Context, uri: Uri, session: LocalSession? = null, documentId: String? = null): FieldPhoto = withContext(Dispatchers.IO) {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val largeSide = maxOf(info.size.width, info.size.height)
        if (largeSide > 1440) decoder.setTargetSize(
            (1440L * info.size.width / largeSide).toInt().coerceAtLeast(1),
            (1440L * info.size.height / largeSide).toInt().coerceAtLeast(1),
        )
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    val content = try {
        sequenceOf(80, 65, 50, 35).map { quality ->
            ByteArrayOutputStream().apply { check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, this)) }.toByteArray()
        }.firstOrNull { it.size in 1..SyncRepository.MAX_EVIDENCE_BYTES }
    } finally {
        bitmap.recycle()
    }
    requireNotNull(content) { "La foto supera 500 KB después de comprimirla." }
    if (session != null && documentId != null) {
        return@withContext CitationAttachments.store(context, session.userId, documentId, content, "image/jpeg")
    }
    val file = File(File(context.filesDir, "evidencias").apply { mkdirs() }, "evidence_${UUID.randomUUID()}.jpg")
    try {
        file.writeBytes(content)
    } catch (e: Exception) {
        file.delete()
        throw e
    }
    val hash = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    FieldPhoto(file.name, content.size, hash, Uri.fromFile(file).toString())
}

internal suspend fun importCitationPdf(context: Context, uri: Uri, session: LocalSession, documentId: String): FieldPhoto =
    withContext(Dispatchers.IO) {
        val input = requireNotNull(context.contentResolver.openInputStream(uri)) { "No se pudo leer el PDF." }
        val content = input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val length = stream.read(buffer)
                if (length < 0) break
                require(output.size() + length <= SyncRepository.MAX_EVIDENCE_BYTES) { "El PDF admite hasta 500 KB." }
                output.write(buffer, 0, length)
            }
            output.toByteArray()
        }
        require(content.size > 5 && content.copyOf(5).contentEquals("%PDF-".toByteArray())) { "Selecciona un documento PDF válido." }
        CitationAttachments.store(context, session.userId, documentId, content, "application/pdf")
    }
