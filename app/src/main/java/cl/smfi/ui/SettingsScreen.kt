package cl.smfi.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cl.smfi.auth.LockManager
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun SettingsScreen(
    state: AuthUiState,
    onOpenSecurity: () -> Unit,
    onLockNow: () -> Unit,
    onLogout: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Configuraciones", Modifier.semantics { heading() }, color = AccessNavy,
            fontFamily = Condensed, fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 36.sp)
        MenuActionButton("Seguridad", Icons.Outlined.Shield, onOpenSecurity, Modifier.fillMaxWidth())
        MenuActionButton("Bloquear sesión", Icons.Outlined.Lock, onLockNow, Modifier.fillMaxWidth())
        MenuActionButton("Cerrar sesión", Icons.AutoMirrored.Outlined.Logout, onLogout, Modifier.fillMaxWidth(), enabled = !state.busy)
        FieldPanel {
            FieldSectionTitle("Sesión actual")
            val session = state.session
            if (session != null) {
                Text(session.fullName.ifBlank { session.username }, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold)
                Text("Usuario: ${session.username}", style = MaterialTheme.typography.bodyMedium)
                Text("Rol: ${session.role.lowercase().replaceFirstChar { it.uppercase() }}", style = MaterialTheme.typography.bodyMedium)
                Text(if (session.rememberMe) "Modalidad: sesión extendida" else "Modalidad: sesión estándar")
                val expiresAt = runCatching {
                    DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm z").withZone(ZoneId.systemDefault())
                        .format(Instant.parse(session.expiresAt))
                }.getOrDefault(session.expiresAt)
                Text("Sesión vigente hasta: $expiresAt")
                Text("Bloqueo automático tras ${LockManager.DEFAULT_INACTIVITY_MILLIS / 60_000} minutos de inactividad")
            } else {
                Text("Sin sesión")
            }
            if (state.pendingRevocations > 0) {
                Text("Revocaciones de sesión pendientes: ${state.pendingRevocations}")
            }
        }
    }
}
