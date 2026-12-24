package cl.smfi.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cl.smfi.auth.BiometricOutcome
import cl.smfi.auth.LockManager
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.api.ApiFailure
import cl.smfi.data.repository.AuthRepository
import cl.smfi.data.repository.AuthState
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.repository.PendingSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

enum class Screen { Loading, Login, Unlock, Home, Settings, Security, Inspections, NewInspection, PendingReports, EvidenceGallery, Export, Catalogs, Citations, CaptureHistory, Ocr, Audit, More }

data class AuthUiState(
    val screen: Screen = Screen.Loading,
    val session: LocalSession? = null,
    val online: Boolean = false,
    val busy: Boolean = false,
    val notice: String? = null,
    val error: String? = null,
    val sernaPassEnabled: Boolean = false,
    val pendingRevocations: Int = 0,
    val offlineUnlockOffered: Boolean = false,
    val logoutWithPending: Boolean = false,
    val pendingSummary: List<String> = emptyList(),
    val confirmLogout: Boolean = false,
    val newRecordType: String? = null,
    val openDocument: Pair<String, String>? = null,
)

class AuthViewModel(
    private val repository: AuthRepository,
    private val lockManager: LockManager,
    private val connectivity: Connectivity,
    private val syncRepository: SyncRepository,
    private val appVersion: String,
    private val replenishFolios: suspend (LocalSession) -> Unit = {},
    private val refreshCatalogs: suspend (LocalSession) -> Unit = {},
) : ViewModel() {

    private val _state = MutableStateFlow(AuthUiState())
    val state: StateFlow<AuthUiState> = _state.asStateFlow()
    private val loggingOut = MutableStateFlow(false)

    init {
        viewModelScope.launch {
            connectivity.changes().collect { online -> _state.update { it.copy(online = online) } }
        }
        viewModelScope.launch {
            var lastToken: String? = null
            combine(state, loggingOut) { current, leaving ->
                current.session?.takeIf {
                    current.online && current.screen in authenticatedScreens && !it.locked && !leaving
                }
            }.distinctUntilChanged().collectLatest { active ->
                if (active == null) return@collectLatest
                val session = repository.currentSession()?.takeIf {
                    it.userId == active.userId && it.deviceId == active.deviceId && !it.locked
                } ?: return@collectLatest
                if (!SessionPolicy.canUnlockOffline(
                        session.expiresAt, session.absoluteExpiresAt, Instant.now(),
                    )) return@collectLatest
                val trigger = if (lastToken == session.token) "RECONEXION" else "ACCESO"
                lastToken = session.token
                syncRepository.syncAll(session.userId, session.deviceId, session.token, appVersion, this, trigger)
                try {
                    refreshCatalogs(session)
                    syncRepository.flushClientAudit(session.userId, session.deviceId, session.token, appVersion)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                if (session.role in setOf("FISCALIZADOR", "ADMINISTRADOR")) replenishFolios(session)
            }
        }
    }

    fun onStart() {
        if (_state.value.busy) return
        viewModelScope.launch {
            val online = connectivity.isOnline()
            if (online) repository.flushPendingRevocations()
            val session = repository.currentSession()
            val pending = repository.pendingRevocationCount()
            when {
                session == null -> _state.update {
                    it.copy(screen = Screen.Login, session = null, online = online, pendingRevocations = pending, busy = false)
                }
                !SessionPolicy.canUnlockOffline(session.expiresAt, session.absoluteExpiresAt, Instant.now()) -> _state.update {
                    it.copy(screen = Screen.Login, session = null, online = online, pendingRevocations = pending,
                        error = "La sesión venció. Inicia sesión con conexión.", offlineUnlockOffered = false, busy = false)
                }
                else -> {
                    val renewed = if (online) repository.silentRenew() else AuthState.Locked(session)
                    when (renewed) {
                        is AuthState.Rejected -> _state.update {
                            it.copy(
                                screen = Screen.Login,
                                session = null,
                                online = online,
                                pendingRevocations = pending,
                                error = renewed.message,
                            )
                        }
                        is AuthState.Locked -> {
                            repository.lockLocalSession()
                            lockManager.lock()
                            _state.update {
                                it.copy(
                                    screen = Screen.Unlock,
                                    session = renewed.session.copy(locked = true),
                                    online = online,
                                    pendingRevocations = pending,
                                    sernaPassEnabled = repository.localSernaPass()?.enabled == true,
                                    offlineUnlockOffered = !online,
                                    busy = false,
                                )
                            }
                        }
                        is AuthState.Authenticated -> openHome(renewed.session, online, pending)
                        AuthState.NoSession -> _state.update { it.copy(screen = Screen.Login, online = online) }
                    }
                }
            }
        }
    }

    fun onUserInteraction() {
        lockManager.touch()
    }

    fun refreshLock() {
        val online = connectivity.isOnline()
        _state.update { if (it.online == online) it else it.copy(online = online) }
        val current = _state.value
        val session = current.session
        if (session != null && (current.screen in authenticatedScreens || current.screen == Screen.Unlock) &&
            !SessionPolicy.canUnlockOffline(session.expiresAt, session.absoluteExpiresAt, Instant.now())) {
            lockManager.lock()
            _state.update {
                if (it.session?.token != session.token) it else it.copy(screen = Screen.Login, session = null,
                    error = "La sesión venció. Inicia sesión con conexión.", offlineUnlockOffered = false,
                    logoutWithPending = false, confirmLogout = false)
            }
            viewModelScope.launch { repository.lockLocalSession(session.token) }
            return
        }
        if (current.screen in authenticatedScreens && lockManager.isLocked()) {
            viewModelScope.launch {
                repository.lockLocalSession()
                _state.update { it.copy(screen = Screen.Unlock, notice = "Sesión bloqueada por inactividad.") }
            }
        }
    }

    fun lockNow() {
        viewModelScope.launch {
            repository.lockLocalSession()
            lockManager.lock()
            _state.update { it.copy(screen = Screen.Unlock, notice = "Bloqueo manual activado.") }
        }
    }

    fun login(username: String, password: String, rememberMe: Boolean) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null, notice = null) }
            val online = connectivity.isOnline()
            if (!online) {
                val session = repository.currentSession()
                val canUnlock = session != null && session.username == username.trim().lowercase() &&
                    SessionPolicy.canUnlockOffline(session.expiresAt, session.absoluteExpiresAt, Instant.now())
                if (canUnlock) repository.lockLocalSession()
                _state.update {
                    it.copy(
                        busy = false,
                        online = false,
                        offlineUnlockOffered = canUnlock,
                        error = if (canUnlock) null else "Se requiere conexión para autenticación inicial",
                        screen = if (canUnlock) Screen.Unlock else Screen.Login,
                        session = if (canUnlock) session else null,
                        sernaPassEnabled = repository.localSernaPass()?.enabled == true,
                    )
                }
                return@launch
            }
            try {
                when (val result = repository.loginOnline(username, password, rememberMe)) {
                    is AuthState.Authenticated -> {
                        lockManager.unlock()
                        openHome(result.session, online = true, pending = repository.pendingRevocationCount())
                    }
                    is AuthState.Rejected -> _state.update { it.copy(busy = false, error = result.message) }
                    else -> _state.update { it.copy(busy = false, error = "No fue posible iniciar sesión.") }
                }
            } catch (failure: ApiFailure) {
                _state.update { it.copy(busy = false, error = failure.message, online = !failure.isConnectionProblem) }
            }
        }
    }

    fun unlock(username: String, code: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null, notice = null) }
            when (val result = repository.unlockWithSernaPass(username, code)) {
                is AuthState.Authenticated -> {
                    lockManager.unlock()
                    openHome(result.session, online = connectivity.isOnline(), pending = repository.pendingRevocationCount())
                }
                is AuthState.Rejected -> _state.update { it.copy(busy = false, error = result.message) }
                else -> _state.update { it.copy(busy = false, error = "No fue posible desbloquear la sesión.") }
            }
        }
    }

    fun usePassword() = _state.update { it.copy(screen = Screen.Login, error = null, notice = null) }

    fun useSavedSession() = _state.update { it.copy(screen = Screen.Unlock, error = null, notice = null) }

    internal fun useBiometrics(launchPrompt: ((BiometricOutcome) -> Unit) -> Unit) {
        val current = _state.value
        val session = current.session ?: return
        if (current.busy || current.screen != Screen.Unlock) return
        _state.update { it.copy(busy = true, error = null, notice = null) }
        launchPrompt { outcome ->
            viewModelScope.launch {
                try {
                    val online = connectivity.isOnline()
                    val result = repository.completeBiometric(session, outcome, online)
                    if (outcome == BiometricOutcome.NOT_RECOGNIZED) return@launch
                    when (result) {
                        is AuthState.Authenticated -> {
                            lockManager.unlock()
                            openHome(result.session, online, repository.pendingRevocationCount())
                        }
                        is AuthState.Rejected -> {
                            val needsLogin = repository.currentSession() == null || result.code == "SESSION_EXPIRED" ||
                                result.code == "BIOMETRIC_SESSION_CHANGED"
                            _state.update {
                                it.copy(
                                    busy = false, error = result.message,
                                    screen = if (needsLogin) Screen.Login else Screen.Unlock,
                                    session = if (needsLogin) null else it.session,
                                    offlineUnlockOffered = !needsLogin && !online,
                                )
                            }
                        }
                        else -> _state.update { it.copy(busy = false, error = "No fue posible desbloquear la sesión.") }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (outcome != BiometricOutcome.NOT_RECOGNIZED) {
                        _state.update { it.copy(busy = false, error = "No fue posible desbloquear la sesión.") }
                    }
                }
            }
        }
    }

    fun logout() {
        if (_state.value.busy) return
        viewModelScope.launch {
            val session = _state.value.session
            if (session == null) return@launch
            val pending = syncRepository.hasPending(session.userId, session.deviceId)
            val summary = if (pending) pendingLines(syncRepository.pendingSummary(session.userId, session.deviceId)) else emptyList()
            _state.update { if (it.session?.token != session.token) it else it.copy(confirmLogout = true, logoutWithPending = pending, pendingSummary = summary, error = null) }
        }
    }

    fun dismissLogout() {
        if (!_state.value.busy) _state.update { it.copy(confirmLogout = false, logoutWithPending = false, error = null) }
    }

    fun confirmLogout(syncFirst: Boolean) {
        if (_state.value.busy || !_state.value.confirmLogout) return
        viewModelScope.launch {
            if (syncFirst) {
                val session = _state.value.session ?: return@launch
                if (!connectivity.isOnline()) {
                    _state.update { it.copy(error = "Recupera la conexión para sincronizar antes de cerrar.") }
                    return@launch
                }
                _state.update { it.copy(busy = true, error = null) }
                syncRepository.syncAll(session.userId, session.deviceId, session.token, appVersion, this, "CIERRE_SESION")
                if (syncRepository.hasPending(session.userId, session.deviceId)) {
                    _state.update { it.copy(busy = false, error = "Quedan envíos pendientes. Corrígelos o cierra sin sincronizar.") }
                    return@launch
                }
            }
            finishLogout()
        }
    }

    private suspend fun finishLogout() {
        loggingOut.value = true
        try {
            _state.update { it.copy(busy = true, error = null) }
            val result = syncRepository.afterCurrentRun { repository.logout() }
            val message = (result as? AuthState.Rejected)?.message
            _state.update {
                it.copy(
                    screen = Screen.Login,
                    session = null,
                    busy = false,
                    notice = message,
                    sernaPassEnabled = false,
                    offlineUnlockOffered = false,
                    logoutWithPending = false,
                    confirmLogout = false,
                )
            }
        } finally {
            loggingOut.value = false
        }
    }

    fun openSecurity() = _state.update { it.copy(screen = Screen.Security, error = null, notice = null) }

    fun openSettings() = _state.update { it.copy(screen = Screen.Settings, error = null, notice = null) }

    fun openNewInspection() = _state.update {
        if (it.screen == Screen.Home && it.session?.role == "FISCALIZADOR")
            it.copy(screen = Screen.NewInspection, newRecordType = null, error = null, notice = null) else it
    }

    fun openNewRecord(type: String) = _state.update {
        if (it.screen == Screen.Home && it.session?.role == "FISCALIZADOR")
            it.copy(screen = Screen.NewInspection, newRecordType = type, error = null, notice = null) else it
    }

    fun openRecord(type: String, documentId: String) = _state.update {
        if (it.screen == Screen.Home && it.session?.role == "FISCALIZADOR")
            it.copy(screen = Screen.Inspections, openDocument = type to documentId, online = connectivity.isOnline(), error = null, notice = null)
        else it
    }

    fun documentOpened() = _state.update { it.copy(openDocument = null) }

    fun openMore() = _state.update { it.copy(screen = Screen.More, error = null, notice = null) }

    fun openPendingReports() = _state.update { it.copy(screen = Screen.PendingReports, error = null, notice = null) }

    fun backHome() = _state.update { it.copy(screen = Screen.Home, error = null) }

    fun openInspections() = _state.update {
        if (it.screen in authenticatedScreens)
            it.copy(screen = Screen.Inspections, online = connectivity.isOnline(), error = null, notice = null)
        else it
    }

    fun openEvidenceGallery() = _state.update {
        it.copy(screen = Screen.EvidenceGallery, error = null, notice = null)
    }

    fun openExport() = _state.update {
        it.copy(screen = Screen.Export, error = null, notice = null)
    }

    fun openCatalogs() = _state.update { it.copy(screen = Screen.Catalogs, error = null, notice = null) }
    fun openCitations() = _state.update { it.copy(screen = Screen.Citations, error = null, notice = null) }
    fun openCaptureHistory() = _state.update { it.copy(screen = Screen.CaptureHistory, error = null, notice = null) }
    fun openOcr() = _state.update {
        if (it.session?.role in setOf("FISCALIZADOR", "ADMINISTRADOR")) it.copy(screen = Screen.Ocr, error = null, notice = null) else it
    }
    fun openAudit() = _state.update {
        if (it.session?.role == "ADMINISTRADOR") it.copy(screen = Screen.Audit, error = null, notice = null) else it
    }

    fun createSernaPass(password: String, code: String, confirmation: String) {
        runSecurityAction("Serna Pass creado. Ya puedes usarlo para tus próximos accesos.") {
            repository.createSernaPass(password, code, confirmation)
        }
    }

    fun changeSernaPass(password: String, code: String, confirmation: String) {
        runSecurityAction("Tu código personal ha sido actualizado correctamente.") {
            repository.changeSernaPass(password, code, confirmation)
        }
    }

    fun disableSernaPass(password: String) {
        runSecurityAction(
            "Tu Serna Pass fue deshabilitado. No podrás usarlo para iniciar sesión o desbloquear sin conexión. " +
                "Podrás reactivarlo creando un nuevo código; el anterior no es reutilizable por 24 horas.",
        ) {
            repository.disableSernaPass(password)
        }
    }

    private fun runSecurityAction(successMessage: String, action: suspend () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null, notice = null) }
            try {
                action()
                val session = repository.currentSession()
                val enabled = repository.localSernaPass()?.enabled == true
                _state.update {
                    if (it.screen !in authenticatedScreens || session?.userId != it.session?.userId) it.copy(busy = false)
                    else it.copy(busy = false, notice = successMessage, sernaPassEnabled = enabled, session = session)
                }
            } catch (failure: ApiFailure) {
                _state.update { it.copy(busy = false, error = failure.message) }
            }
        }
    }

    private suspend fun openHome(session: LocalSession, online: Boolean, pending: Int) {
        _state.update {
            it.copy(
                screen = Screen.Home,
                session = session,
                online = online,
                busy = false,
                error = null,
                pendingRevocations = pending,
                sernaPassEnabled = repository.localSernaPass()?.enabled == true,
            )
        }
    }

    private companion object {
        val authenticatedScreens = setOf(Screen.Home, Screen.Settings, Screen.Security, Screen.Inspections,
            Screen.NewInspection, Screen.PendingReports, Screen.EvidenceGallery,
            Screen.Export, Screen.Catalogs, Screen.Citations, Screen.CaptureHistory, Screen.Ocr, Screen.Audit, Screen.More)
    }
}

interface Connectivity {
    fun isOnline(): Boolean
    fun changes(): Flow<Boolean> = flowOf(isOnline())
}

class AndroidConnectivity(private val context: Context) : Connectivity {
    override fun changes(): Flow<Boolean> = callbackFlow {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (manager == null) {
            trySend(false)
            close()
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(isOnline()) }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                trySend(isOnline())
            }
            override fun onLost(network: Network) { trySend(isOnline()) }
        }
        manager.registerDefaultNetworkCallback(callback)
        trySend(isOnline())
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    override fun isOnline(): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

private val pendingLabels = mapOf(
    "INSPECCION" to "Informes de inspección", "CONTROL_DESEMBARQUE" to "Controles de desembarque",
    "COMETIDO" to "Informes de Cometido", "CAPTURA" to "Capturas", "CITACION" to "Citaciones",
    "TRANSCRIPCION" to "Transcripciones OCR", "ESPECIES" to "Cambios de catálogo", "VEDAS" to "Cambios de catálogo",
)

internal fun pendingLines(summary: PendingSummary): List<String> {
    val failed = setOf("CONFLICTO", "RECHAZADO", "ERROR", "ERROR_SINCRONIZACION")
    val lines = summary.operations.groupBy { pendingLabels[it.entityType] ?: inspectionType(it.entityType) }.map { (label, rows) ->
        val documents = rows.map { it.documentId }.distinct().size
        val errors = rows.filter { it.status in failed }.map { it.documentId }.distinct().size
        "$label · $documents" + if (errors > 0) " ($errors con error o conflicto)" else ""
    }.sorted()
    return lines + listOfNotNull("Fotos por enviar · ${summary.photos}".takeIf { summary.photos > 0 })
}
