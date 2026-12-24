package cl.smfi.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cl.smfi.SmfiApplication
import cl.smfi.data.repository.InspectionInboxItem
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppRoot(
    state: AuthUiState,
    onLogin: (String, String, Boolean) -> Unit,
    onUnlock: (String, String) -> Unit,
    onBiometricUnlock: () -> Unit,
    onUsePassword: () -> Unit,
    onUseSavedSession: () -> Unit,
    onLockNow: () -> Unit,
    onLogout: () -> Unit,
    onOpenSecurity: () -> Unit,
    onOpenSettings: () -> Unit,
    onNewInspection: () -> Unit,
    onOpenPending: () -> Unit,
    onBackHome: () -> Unit,
    onOpenInspections: () -> Unit,
    onOpenEvidenceGallery: () -> Unit,
    onOpenExport: () -> Unit,
    onOpenCatalogs: () -> Unit,
    onOpenCitations: () -> Unit,
    onOpenCaptureHistory: () -> Unit,
    onOpenOcr: () -> Unit,
    onOpenAudit: () -> Unit,
    onNewRecord: (String) -> Unit,
    onOpenRecord: (String, String) -> Unit,
    onDocumentOpened: () -> Unit,
    onOpenMore: () -> Unit,
    onCreateSernaPass: (String, String, String) -> Unit,
    onChangeSernaPass: (String, String, String) -> Unit,
    onDisableSernaPass: (String) -> Unit,
    onConfirmLogout: (Boolean) -> Unit,
    onDismissLogout: () -> Unit,
) {
    val destination = state.screen
    val edgeLayout = destination in setOf(Screen.Loading, Screen.Login, Screen.Home, Screen.Settings)
    val inbox = destination in setOf(Screen.Inspections, Screen.NewInspection, Screen.PendingReports)
    val tabs = destination in setOf(Screen.Home, Screen.Settings, Screen.Catalogs, Screen.Export, Screen.More)
    val field = state.session?.role == "FISCALIZADOR"
    val back = if (field) onOpenMore else onBackHome
    BackHandler(enabled = tabs && destination != Screen.Home) { if (destination == Screen.More) onBackHome() else back() }
    BackHandler(enabled = destination == Screen.Security) { onOpenSettings() }
    val navigation: @Composable () -> Unit = {
        if (field) FieldNavigation(when {
            inbox -> Screen.Inspections
            destination == Screen.Home -> Screen.Home
            else -> Screen.More
        }, onBackHome, onOpenInspections, onOpenMore)
        else HomeNavigation(if (inbox) Screen.Inspections else destination, onOpenCatalogs, onOpenInspections,
            onBackHome, onOpenExport, onOpenSettings)
    }
    val session = state.session
    val reportResult = if (session != null && (destination == Screen.Home || destination == Screen.PendingReports)) {
        key(session.userId, session.deviceId) {
            val container = (LocalContext.current.applicationContext as SmfiApplication).container
            val flow = remember(session.userId, session.deviceId, session.role) { container.observeHomeReports(session) }
            val items by flow.collectAsState<Result<List<InspectionInboxItem>>, Result<List<InspectionInboxItem>>?>(initial = null)
            items
        }
    } else null
    val reports = reportResult?.getOrNull()
    val reportError = if (reportResult?.isFailure == true) "No se pudieron leer los informes del dispositivo." else null
    val surface = when (destination) {
        Screen.Loading -> Color(0xFF032840)
        Screen.Home, Screen.Login -> Color.White
        else -> MaterialTheme.colorScheme.background
    }
    Surface(modifier = Modifier.fillMaxSize(), color = surface) {
        Column(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
            if (destination == Screen.Settings || !edgeLayout) {
                SmfiBrandHeader(state.online)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).then(if (edgeLayout) Modifier else Modifier.padding(16.dp)),
                verticalArrangement = Arrangement.spacedBy(if (edgeLayout) 0.dp else 12.dp),
            ) {
                if (destination !in setOf(Screen.Login, Screen.Home)) {
                    state.notice?.let { FieldNotice(it) }
                    (state.error ?: reportError)?.let { FieldNotice(it, error = true) }
                }
                when (state.screen) {
                    Screen.Loading -> LoadingScreen()
                    Screen.Login -> LoginScreen(state.busy, state.offlineUnlockOffered, onLogin,
                        online = state.online, onUseSavedSession = onUseSavedSession.takeIf { state.session != null },
                        notice = state.notice, error = state.error)
                    Screen.Unlock -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        UnlockScreen(
                            busy = state.busy,
                            username = state.session?.username ?: "",
                            onUnlock = onUnlock,
                            onBiometricUnlock = onBiometricUnlock,
                            onUsePassword = onUsePassword,
                        )
                    }
                    Screen.Home -> if (field) FieldHomeScreen(
                        state = if (reportError == null) state else state.copy(error = state.error ?: reportError),
                        reports = reports,
                        onNewInspection = onNewInspection,
                        onNewRecord = onNewRecord,
                        onOpenRecord = { onOpenRecord(it.documentType, it.documentId) },
                        onOpenPending = onOpenPending,
                        onOpenRecords = onOpenInspections,
                        onOpenCatalogs = onOpenCatalogs,
                    ) else HomeScreen(
                        state = if (reportError == null) state else state.copy(error = state.error ?: reportError),
                        pending = reports?.homeCounts(),
                        onNewInspection = onNewInspection,
                        onOpenPending = onOpenPending,
                        onOpenInspections = onOpenInspections,
                        onOpenEvidenceGallery = onOpenEvidenceGallery,
                        onOpenCitations = onOpenCitations,
                        onOpenCaptureHistory = onOpenCaptureHistory,
                        onOpenOcr = onOpenOcr,
                        onOpenAudit = onOpenAudit,
                    )
                    Screen.Settings -> SettingsScreen(state, onOpenSecurity, onLockNow, onLogout)
                    Screen.Security -> SecurityScreen(
                        busy = state.busy,
                        sernaPassEnabled = state.sernaPassEnabled,
                        onBack = onOpenSettings,
                        onCreate = onCreateSernaPass,
                        onChange = onChangeSernaPass,
                        onDisable = onDisableSernaPass,
                    )
                    Screen.Inspections, Screen.PendingReports, Screen.NewInspection -> state.session?.let { session ->
                        InspectionScreen(
                            online = state.online,
                            userId = session.userId,
                            username = session.username,
                            role = session.role,
                            session = session,
                            onBack = onBackHome,
                            entry = destination,
                            onOpenInbox = onOpenInspections,
                            homeReports = reports,
                            navigation = navigation,
                            newRecordType = state.newRecordType,
                            openDocument = state.openDocument,
                            onDocumentOpened = onDocumentOpened,
                        )
                    }
                    Screen.More -> FieldMoreScreen(onOpenCitations, onOpenCaptureHistory, onOpenOcr, onOpenEvidenceGallery,
                        onOpenCatalogs, onOpenExport, onOpenSettings, state.session, state.online)
                    Screen.EvidenceGallery -> state.session?.let { session ->
                        key(session.userId) {
                            EvidenceGalleryScreen(userId = session.userId, onBack = back)
                        }
                    }
                    Screen.Export -> state.session?.let { session ->
                        key(session.userId) { ExportScreen(session, state.online, back) }
                    }
                    Screen.Catalogs -> state.session?.let { session ->
                        key(session.userId, session.deviceId) { CatalogStatusScreen(session, state.online, back) }
                    }
                    Screen.Citations -> state.session?.let { session ->
                        key(session.userId, session.deviceId) { CitationScreen(session, state.online, back) }
                    }
                    Screen.CaptureHistory -> state.session?.let { session ->
                        key(session.userId, session.deviceId) { CaptureHistoryScreen(session, state.online, back) }
                    }
                    Screen.Ocr -> state.session?.let { session ->
                        key(session.userId, session.deviceId) { OcrScreen(session, state.online, back) }
                    }
                    Screen.Audit -> state.session?.let { session ->
                        key(session.userId, session.deviceId) { AuditScreen(session, state.online, onBackHome) }
                    }
                }
            }
            if (tabs) navigation()
        }
    }
    if (state.confirmLogout) AlertDialog(
        onDismissRequest = onDismissLogout,
        title = { Text(if (state.logoutWithPending) "Hay envíos pendientes" else "Cerrar sesión") },
        text = {
            if (state.logoutWithPending) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                state.pendingSummary.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
                Text("Si cierras sin sincronizar, quedan guardados y cifrados en este equipo, y solo los verás al volver a entrar con esta cuenta.")
                if (!state.online) Text("Sin conexión: para sincronizar antes de salir, recupera la red.", color = MaterialTheme.colorScheme.error)
            } else Text("¿Estás seguro de que deseas cerrar sesión?")
        },
        confirmButton = {
            Button(onClick = { onConfirmLogout(state.logoutWithPending) }, enabled = (!state.logoutWithPending || state.online) && !state.busy) {
                Text(if (state.logoutWithPending) "Sincronizar y cerrar" else "Cerrar sesión")
            }
        },
        dismissButton = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onDismissLogout, enabled = !state.busy) { Text("Cancelar") }
                if (state.logoutWithPending) TextButton(onClick = { onConfirmLogout(false) }, enabled = !state.busy) {
                    Text("Cerrar sin sincronizar")
                }
            }
        },
    )
}
