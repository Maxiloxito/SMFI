package cl.smfi

import android.os.Bundle
import android.os.CancellationSignal
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.initializer
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewmodel.viewModelFactory
import cl.smfi.auth.BiometricOutcome
import cl.smfi.auth.launchBiometricUnlock
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.ui.AndroidConnectivity
import cl.smfi.ui.AppRoot
import cl.smfi.ui.AuthViewModel
import cl.smfi.ui.SmfiTheme
import cl.smfi.ui.Screen
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect

class MainActivity : ComponentActivity() {

    private var biometricCancellation: CancellationSignal? = null

    private val container get() = (application as SmfiApplication).container

    private val viewModel: AuthViewModel by viewModels {
        viewModelFactory {
            initializer {
                AuthViewModel(
                    repository = container.repository,
                    lockManager = container.lockManager,
                    connectivity = AndroidConnectivity(applicationContext),
                    syncRepository = container.syncRepository,
                    appVersion = BuildConfig.VERSION_NAME,
                    refreshCatalogs = {
                        container.catalogRepository.refreshForSession(it)
                        container.fieldReports.refreshCaptureRegulations(it)
                    },
                    replenishFolios = { session ->
                        if (session.role == "FISCALIZADOR") {
                            container.folioRepository.replenish(session.userId, session.deviceId, session.token)
                            container.folioRepository.replenish(session.userId, session.deviceId, session.token, FIELD_LANDING)
                            container.folioRepository.replenish(session.userId, session.deviceId, session.token, FIELD_CAPTURE)
                            container.folioRepository.replenish(session.userId, session.deviceId, session.token, FIELD_CITATION)
                        }
                        container.folioRepository.replenish(session.userId, session.deviceId, session.token, FIELD_COMETIDO)
                    },
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContent {
            val state by viewModel.state.collectAsState()
            val lightBars = state.screen != Screen.Loading
            LaunchedEffect(lightBars) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = lightBars
                    isAppearanceLightNavigationBars = lightBars
                }
            }
            SmfiTheme {
                AppRoot(
                    state = state,
                    onLogin = viewModel::login,
                    onUnlock = viewModel::unlock,
                    onBiometricUnlock = ::requestBiometricUnlock,
                    onUsePassword = viewModel::usePassword,
                    onUseSavedSession = viewModel::useSavedSession,
                    onLockNow = viewModel::lockNow,
                    onLogout = viewModel::logout,
                    onConfirmLogout = viewModel::confirmLogout,
                    onDismissLogout = viewModel::dismissLogout,
                    onOpenSecurity = viewModel::openSecurity,
                    onOpenSettings = viewModel::openSettings,
                    onNewInspection = viewModel::openNewInspection,
                    onOpenPending = viewModel::openPendingReports,
                    onBackHome = viewModel::backHome,
                    onOpenInspections = viewModel::openInspections,
                    onOpenEvidenceGallery = viewModel::openEvidenceGallery,
                    onOpenExport = viewModel::openExport,
                    onOpenCatalogs = viewModel::openCatalogs,
                    onOpenCitations = viewModel::openCitations,
                    onOpenCaptureHistory = viewModel::openCaptureHistory,
                    onOpenOcr = viewModel::openOcr,
                    onOpenAudit = viewModel::openAudit,
                    onNewRecord = viewModel::openNewRecord,
                    onOpenRecord = viewModel::openRecord,
                    onDocumentOpened = viewModel::documentOpened,
                    onOpenMore = viewModel::openMore,
                    onCreateSernaPass = viewModel::createSernaPass,
                    onChangeSernaPass = viewModel::changeSernaPass,
                    onDisableSernaPass = viewModel::disableSernaPass,
                )
            }
            LaunchedEffect(Unit) {
                while (true) {
                    delay(LOCK_CHECK_MILLIS)
                    viewModel.refreshLock()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onStart()
    }

    override fun onDestroy() {
        biometricCancellation?.cancel()
        super.onDestroy()
    }

    private fun requestBiometricUnlock() = viewModel.useBiometrics { onResult ->
        biometricCancellation = try {
            launchBiometricUnlock(this) { outcome ->
                if (outcome != BiometricOutcome.NOT_RECOGNIZED) biometricCancellation = null
                onResult(outcome)
            }
        } catch (_: SecurityException) {
            onResult(BiometricOutcome.UNAVAILABLE)
            null
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        viewModel.onUserInteraction()
        return super.dispatchTouchEvent(event)
    }

    private companion object {
        const val LOCK_CHECK_MILLIS = 10_000L
    }
}
