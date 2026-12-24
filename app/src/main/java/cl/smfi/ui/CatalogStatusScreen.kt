package cl.smfi.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cl.smfi.BuildConfig
import cl.smfi.SmfiApplication
import cl.smfi.data.repository.CatalogRefreshPolicy
import cl.smfi.data.repository.LocalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.temporal.ChronoUnit

private val catalogNames = linkedMapOf(
    "ESPECIES" to "Especies", "VEDAS" to "Vedas", "UNIDADES_TERRITORIALES" to "Unidades territoriales",
    "PUERTOS" to "Puertos, lugares y unidades operativas",
)

@Composable
internal fun CatalogStatusScreen(session: LocalSession, online: Boolean, onBack: () -> Unit) {
    val container = (LocalContext.current.applicationContext as SmfiApplication).container
    val repository = container.catalogRepository
    val metadata by container.database.catalogMetadataDao().observe().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()
    val admin = session.role == "ADMINISTRADOR"
    var manager by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(catalogNames.keys.toSet()) }
    var configure by remember { mutableStateOf(false) }
    var policy by remember { mutableStateOf(CatalogRefreshPolicy()) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(Instant.now()) }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = null
        error = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error = e.message
            } catch (_: Exception) {
                error = "No se pudieron actualizar los catálogos. Puedes seguir usando la copia local."
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(session.userId) { if (admin) policy = repository.refreshPolicy(session) }
    if (manager) {
        CatalogManagementScreen(session, online) { manager = false }
        return
    }
    BackHandler(enabled = !busy, onBack = onBack)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FieldScreenHeader("Catálogos", { if (!busy) onBack() })
        if (session.role in setOf("ADMINISTRADOR", "FISCALIZADOR")) {
            Button(
                onClick = { manager = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                enabled = !busy,
                shape = RoundedCornerShape(8.dp),
            ) { Text("Consultar especies y vedas") }
        }
        if (!online) FieldNotice("Sin conexión. Se usa la última copia disponible.")
        if (busy) {
            Text("Comprobando catálogos…")
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        notice?.let { FieldNotice(it) }
        error?.let { FieldNotice(it, error = true) }
        FieldSectionTitle("Copias en este dispositivo")
        if (admin) Text("Selecciona los catálogos que quieres actualizar.")
        val stamps = metadata.associateBy { it.name }
        for ((code, title) in catalogNames) {
            val stamp = stamps[code]
            val downloaded = stamp?.downloadedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            val stale = downloaded == null || !now.isBefore(downloaded.plus((stamp?.ttlDays ?: 30).toLong(), ChronoUnit.DAYS))
            FieldPanel {
                if (admin) {
                    val selected = code in selection
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(value = selected, enabled = !busy, role = Role.Checkbox) { checked ->
                                selection = if (checked) selection + code else selection - code
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(checked = selected, onCheckedChange = null, enabled = !busy)
                        Text(title, style = MaterialTheme.typography.titleMedium)
                    }
                } else Text(title, style = MaterialTheme.typography.titleMedium)
                if (downloaded == null) {
                    Text("Pendiente de la primera descarga.")
                } else {
                    Text(if (stale) "Copia desactualizada" else "Copia vigente", style = MaterialTheme.typography.labelLarge)
                    Text("Versión ${stamp?.version} · Vigencia de ${stamp?.ttlDays} días")
                    Text("Última descarga · ${inspectionTimestamp(downloaded.toString())}")
                    if (stale) InspectionMessage("Puedes seguir consultando la copia guardada.")
                }
            }
        }
        if (admin) {
            Button(
                enabled = online && !busy && selection.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                shape = RoundedCornerShape(8.dp),
                onClick = {
                    perform {
                        repository.refreshForSession(session, force = true, selected = selection)
                        now = Instant.now()
                        notice = "Catálogos actualizados."
                        container.syncRepository.flushClientAudit(session.userId, session.deviceId, session.token, BuildConfig.VERSION_NAME)
                    }
                },
            ) { Text("Actualizar catálogos seleccionados") }
            OutlinedButton(
                onClick = { configure = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(8.dp),
            ) { Text("Configurar actualización automática") }
        }
        TextButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
            perform {
                repository.getAllCatalogMetadata()
                now = Instant.now()
                notice = "Estado local revisado."
            }
        }) { Text("Revisar copia local") }
    }

    if (configure) {
        var automatic by remember(policy) { mutableStateOf(policy.automatic) }
        var start by remember(policy) { mutableStateOf(policy.fromHour.toString()) }
        var end by remember(policy) { mutableStateOf(policy.throughHour.toString()) }
        var ttl by remember(policy) { mutableStateOf(policy.ttlDays.toString()) }
        AlertDialog(
            onDismissRequest = { configure = false },
            title = { Text("Actualización de catálogos") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = automatic, onCheckedChange = { automatic = it })
                        Text("Refresco automático")
                    }
                    Text("Horario de Chile continental")
                    ReportField("Desde la hora (0–23)", start) { start = it }
                    ReportField("Hasta la hora (0–23)", end) { end = it }
                    ReportField("Vigencia de la copia (días)", ttl) { ttl = it }
                }
            },
            confirmButton = {
                Button(
                    enabled = start.toIntOrNull() in 0..23 && end.toIntOrNull() in 0..23 && ttl.toIntOrNull() in 1..365,
                    onClick = {
                        configure = false
                        perform {
                            val updated = CatalogRefreshPolicy(automatic, start.toInt(), end.toInt(), ttl.toInt())
                            repository.saveRefreshPolicy(session, updated)
                            policy = updated
                            notice = "Configuración guardada."
                        }
                    },
                ) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = { configure = false }) { Text("Cancelar") } },
        )
    }
}
