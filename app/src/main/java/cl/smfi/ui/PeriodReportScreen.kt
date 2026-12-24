package cl.smfi.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cl.smfi.data.export.ExportDownload
import cl.smfi.data.export.ExportError
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.ExportRepository
import cl.smfi.data.export.PeriodOptions
import cl.smfi.data.export.PeriodPreview
import cl.smfi.data.export.PeriodReportType
import cl.smfi.data.export.periodCriteria
import cl.smfi.data.repository.LocalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PeriodReportScreen(
    session: LocalSession,
    online: Boolean,
    type: PeriodReportType,
    repository: ExportRepository,
    onBack: () -> Unit,
) {
    var from by remember(session.userId, type) { mutableStateOf("") }
    var to by remember(session.userId, type) { mutableStateOf("") }
    var inspector by remember(session.userId, type) { mutableStateOf("") }
    var place by remember(session.userId, type) { mutableStateOf("") }
    var options by remember(session.userId, type) { mutableStateOf(PeriodOptions()) }
    var preview by remember(session.userId, type) { mutableStateOf<PeriodPreview?>(null) }
    var download by remember(session.userId, type) { mutableStateOf<ExportDownload?>(null) }
    var error by remember(session.userId, type) { mutableStateOf<String?>(null) }
    var progress by remember(session.userId, type) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(session.userId, session.createdAt, type, online) {
        try {
            options = repository.loadPeriodOptions(session, online)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            error = "No se pudieron verificar las opciones del reporte."
        }
    }

    fun clearResult() {
        preview = null
        download = null
        error = null
    }

    fun launch(message: String, failureMessage: String, action: suspend () -> Unit) {
        if (progress != null) return
        progress = message
        error = null
        download = null
        scope.launch {
            try {
                action()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: ExportError) {
                error = failure.message
            } catch (_: Exception) {
                error = failureMessage
            } finally {
                progress = null
            }
            if (online) {
                try {
                    repository.flushAudit(session)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                }
            }
        }
    }

    BackHandler(onBack = onBack)
    val current = preview
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { FieldScreenHeader(type.title, onBack) }
        item {
            FieldPanel {
                FieldSectionTitle("Período")
                OutlinedTextField(
                    from, { from = it; clearResult() }, Modifier.fillMaxWidth(), enabled = progress == null,
                    label = { Text("Desde (DD/MM/AAAA)") }, singleLine = true,
                )
                OutlinedTextField(
                    to, { to = it; clearResult() }, Modifier.fillMaxWidth(), enabled = progress == null,
                    label = { Text("Hasta (DD/MM/AAAA)") }, singleLine = true,
                )
            }
        }
        item {
            ReportChoice("Fiscalizador", inspector, mapOf("" to "Todos") + options.inspectors.associate { it.username to it.label }) {
                if (progress == null) { inspector = it; clearResult() }
            }
        }
        if (type == PeriodReportType.SPECIES) item {
            ReportChoice("Lugar", place, mapOf("" to "Todos") + options.places.associateWith { it }) {
                if (progress == null) { place = it; clearResult() }
            }
        }
        item {
            Button(
                onClick = {
                    clearResult()
                    launch("Consultando inspecciones…", "No se pudo preparar el reporte.") {
                        preview = repository.preview(session, type, periodCriteria(from, to, inspector, place), online)
                    }
                },
                enabled = progress == null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                shape = MaterialTheme.shapes.small,
            ) { Text("Vista previa del reporte") }
        }
        progress?.let { message ->
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(message)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        error?.let { message -> item { InspectionMessage(message, error = true) } }
        if (current != null) {
            item {
                FieldPanel {
                    FieldSectionTitle("Resultado")
                    Text("Total de inspecciones · ${current.report.count}", style = MaterialTheme.typography.titleMedium)
                    if (current.partial) Text("Vista parcial (sin conexión). Se muestran los datos disponibles en este dispositivo.")
                    if (current.report.count == 0) Text("Sin datos para los filtros indicados.")
                }
            }
            if (current.report.bars.isNotEmpty()) {
                val largest = current.report.bars.maxOf { it.second }
                item { Text("Especies con mayor frecuencia", style = MaterialTheme.typography.titleMedium) }
                items(current.report.bars) { (label, count) ->
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("$label · $count")
                        Box(Modifier.fillMaxWidth().height(7.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
                            Box(Modifier.fillMaxWidth(count.toFloat() / largest).height(7.dp).background(MaterialTheme.colorScheme.primary))
                        }
                    }
                }
            }
            current.report.sections.forEach { section ->
                section.title?.let { title -> item { FieldSectionTitle(title) } }
                items(section.rows) { row -> ReportSummaryRow(section.columns, row) }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ExportFormat.entries.forEach { format ->
                        OutlinedButton(
                            onClick = {
                                launch("Generando archivo…", "No se pudo generar el archivo.") {
                                    download = repository.exportTable(session, current.report, format, current.partial)
                                }
                            },
                            enabled = progress == null,
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                        ) { Text("Exportar ${format.name}") }
                    }
                }
            }
        }
        download?.let { file ->
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ExportDownloadSummary(file, onError = { error = it })
                }
            }
        }
    }
}

@Composable
private fun ReportSummaryRow(columns: List<String>, cells: List<String>) {
    FieldPanel {
        cells.firstOrNull()?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
        columns.zip(cells).drop(1).forEach { (label, value) ->
            Text("$label · $value")
        }
    }
}
