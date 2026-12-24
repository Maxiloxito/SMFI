package cl.smfi.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cl.smfi.SmfiApplication
import cl.smfi.data.export.ExportDownload
import cl.smfi.data.export.ExportError
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.ExportRepository
import cl.smfi.data.export.ExportType
import cl.smfi.data.export.PeriodReportType
import cl.smfi.data.repository.LocalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun ExportScreen(
    session: LocalSession,
    online: Boolean,
    onBack: () -> Unit,
    documentType: String? = null,
    documentId: String? = null,
) {
    val context = LocalContext.current
    val repository = remember(context) { ExportRepository(context.applicationContext as SmfiApplication) }
    val scope = rememberCoroutineScope()
    var customName by remember(session.userId) { mutableStateOf("") }
    var busy by remember(session.userId) { mutableStateOf(false) }
    var download by remember(session.userId) { mutableStateOf<ExportDownload?>(null) }
    var error by remember(session.userId) { mutableStateOf<String?>(null) }
    var activeType by remember(session.userId, documentId) { mutableStateOf<ExportType?>(null) }
    var periodType by remember(session.userId, documentId) { mutableStateOf<PeriodReportType?>(null) }

    periodType?.let {
        PeriodReportScreen(session, online, it, repository) { periodType = null }
        return
    }

    fun export(type: ExportType, format: ExportFormat) {
        if (busy) return
        activeType = type
        busy = true
        error = null
        download = null
        scope.launch {
            try {
                download = repository.export(session, type, format, online, customName, documentId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExportError) {
                error = e.message
            } catch (_: Exception) {
                error = "No se pudo generar el archivo."
            } finally {
                busy = false
            }
            if (online) {
                try {
                    repository.flushAudit(session)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    BackHandler(onBack = onBack)
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FieldScreenHeader(
            title = if (documentId == null) "Exportar datos" else "Exportar documento",
            onBack = onBack,
            subtitle = "Elige el formato. El archivo se guardará en Descargas.",
        )
        if (!online) FieldNotice("Sin conexión. El reporte incluirá solo los registros disponibles en este dispositivo.")
        FieldPanel {
            OutlinedTextField(
                value = customName,
                onValueChange = { customName = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                label = { Text("Nombre de archivo (opcional)") },
                singleLine = true,
            )
        }
        if (documentType == null) FieldSectionTitle("Documentos")
        for (type in ExportType.entries.filter {
            if (documentType != null) it.code == documentType
            else it !in setOf(ExportType.CITATION, ExportType.OCR) && (it != ExportType.CAPTURE || session.role == "FISCALIZADOR")
        }) {
            FieldPanel {
                Text(type.title, style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (format in ExportFormat.entries) {
                        OutlinedButton(
                            onClick = { export(type, format) },
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                                .semantics { contentDescription = "Exportar ${type.title} en ${format.name}" },
                            enabled = !busy,
                            shape = RoundedCornerShape(8.dp),
                        ) { Text(format.name) }
                    }
                }
                if (type == activeType) {
                    if (busy) {
                        Text("Generando archivo…")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    download?.let { file -> ExportDownloadSummary(file, onError = { error = it }) }
                    error?.let { FieldNotice(it, error = true) }
                }
            }
        }
        if (documentId == null && documentType == null) {
            val reports = PeriodReportType.entries.filter { it.allowed(session.role) }
            if (reports.isNotEmpty()) {
                FieldSectionTitle("Reportes por período")
                reports.forEach { type ->
                    OutlinedButton(
                        onClick = { periodType = type },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                        enabled = !busy,
                        shape = RoundedCornerShape(8.dp),
                    ) { Text(type.title) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExportDownloadSummary(file: ExportDownload, onError: (String) -> Unit) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Archivo guardado en Descargas", style = MaterialTheme.typography.titleMedium)
        val count = if (file.count == 1) "1 registro." else "${file.count} registros."
        Text(count + if (file.partial) " Reporte parcial con datos locales." else " Reporte completo.")
        SelectionContainer { Text(file.name, style = MaterialTheme.typography.bodyMedium) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    if (!openDownload(context, file, share = false)) onError("No hay una aplicación para abrir este archivo.")
                },
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(8.dp),
            ) { Text("Abrir archivo") }
            OutlinedButton(
                onClick = {
                    if (!openDownload(context, file, share = true)) onError("No hay una aplicación para compartir este archivo.")
                },
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(8.dp),
            ) { Text("Compartir") }
        }
    }
}

private fun openDownload(context: Context, file: ExportDownload, share: Boolean): Boolean {
    val intent = if (share) {
        Intent(Intent.ACTION_SEND).setType(file.mimeType).putExtra(Intent.EXTRA_STREAM, file.uri)
    } else {
        Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, file.mimeType)
    }
    intent.clipData = ClipData.newRawUri(file.name, file.uri)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(if (share) Intent.createChooser(intent, "Compartir reporte") else intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
