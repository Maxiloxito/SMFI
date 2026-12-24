package cl.smfi.auth

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal

internal enum class BiometricOutcome(val message: String) {
    MATCHED(""),
    NOT_RECOGNIZED("Android no reconoció la biometría. Puedes reintentar."),
    CANCELLED("Autenticación biométrica cancelada."),
    LOCKED("Android bloqueó la biometría por intentos fallidos."),
    NOT_ENROLLED("Registra tu huella o rostro en los ajustes de Android."),
    UNAVAILABLE("La biometría compatible no está disponible en este dispositivo."),
}

internal fun launchBiometricUnlock(context: Context, onResult: (BiometricOutcome) -> Unit): CancellationSignal? {
    val manager = context.getSystemService(BiometricManager::class.java)
    @Suppress("DEPRECATION")
    val available = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        manager?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
    } else {
        manager?.canAuthenticate()
    }
    if (available != BiometricManager.BIOMETRIC_SUCCESS) {
        onResult(if (available == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) BiometricOutcome.NOT_ENROLLED else BiometricOutcome.UNAVAILABLE)
        return null
    }

    val cancellation = CancellationSignal()
    val executor = context.mainExecutor
    var finished = false
    fun finish(outcome: BiometricOutcome) {
        if (finished) return
        finished = true
        onResult(outcome)
    }
    val builder = BiometricPrompt.Builder(context)
        .setTitle("Desbloquear SMFI")
        .setSubtitle("Usa la huella o el rostro que te solicite Android")
        .setNegativeButton("Usar otra opción", executor) { _, _ -> finish(BiometricOutcome.CANCELLED) }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
    }
    builder.build().authenticate(cancellation, executor, object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            finish(BiometricOutcome.MATCHED)
        }

        override fun onAuthenticationFailed() {
            if (!finished) onResult(BiometricOutcome.NOT_RECOGNIZED)
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            finish(when (errorCode) {
                BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> BiometricOutcome.CANCELLED
                BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT, BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT -> BiometricOutcome.LOCKED
                BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS -> BiometricOutcome.NOT_ENROLLED
                else -> BiometricOutcome.UNAVAILABLE
            })
        }
    })
    return cancellation
}
