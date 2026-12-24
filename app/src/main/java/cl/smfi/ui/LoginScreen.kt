package cl.smfi.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cl.smfi.R

@Composable
fun LoginScreen(
    busy: Boolean,
    offlineUnlockOffered: Boolean,
    onLogin: (String, String, Boolean) -> Unit,
    online: Boolean = true,
    onUseSavedSession: (() -> Unit)? = null,
    notice: String? = null,
    error: String? = null,
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var rememberMe by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val canSubmit = !busy && username.isNotBlank() && password.isNotEmpty()
    val submit = {
        if (canSubmit) {
            focus.clearFocus()
            onLogin(username, password, rememberMe)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.White).imePadding()) {
        val photoFraction = if (LocalDensity.current.fontScale >= 1.3f) 0.22f else 0.34f
        val photoHeight = (maxHeight * photoFraction).coerceIn(100.dp, 320.dp)
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            SmfiBrandHeader(online)
            Box(Modifier.fillMaxWidth().height(photoHeight)) {
                Image(
                    painter = painterResource(R.drawable.smfi_muelle_acceso),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Canvas(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(12.dp)) {
                    val edge = Path().apply {
                        moveTo(0f, size.height)
                        quadraticTo(size.width / 2, -size.height, size.width, size.height)
                        close()
                    }
                    drawPath(edge, Color.White)
                }
            }
            Column(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 18.dp),
            ) {
                Text(
                    "Acceso a SMFI",
                    modifier = Modifier.semantics { heading() },
                    fontFamily = Condensed,
                    fontSize = 36.sp,
                    lineHeight = 41.sp,
                    fontWeight = FontWeight.Bold,
                    color = AccessNavy,
                )
                Text("Sistema Móvil de Fiscalización Integral", fontSize = 17.sp, lineHeight = 22.sp)
                Spacer(Modifier.height(18.dp))
                if (offlineUnlockOffered) {
                    Text("Puedes desbloquear la sesión guardada sin conexión con biometría o Serna Pass.")
                    Spacer(Modifier.height(8.dp))
                }
                notice?.let {
                    Text(it, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Spacer(Modifier.height(8.dp))
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
                    Spacer(Modifier.height(8.dp))
                }
                LoginField("Usuario", username, { username = it }, enabled = !busy)
                Spacer(Modifier.height(12.dp))
                LoginField("Contraseña", password, { password = it }, enabled = !busy, isPassword = true, onSubmit = submit)
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .toggleable(value = rememberMe, enabled = !busy, role = Role.Checkbox, onValueChange = { rememberMe = it }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Checkbox(checked = rememberMe, enabled = !busy, onCheckedChange = null)
                    Text("Mantener sesión iniciada hasta 7 días", style = MaterialTheme.typography.bodyMedium)
                }
                SignalButton(if (busy) "Validando…" else "Iniciar sesión", submit, Modifier.fillMaxWidth(), enabled = canSubmit)
                onUseSavedSession?.let {
                    TextButton(onClick = it, enabled = !busy) { Text("Desbloquear sesión guardada") }
                }
                Row(
                    modifier = Modifier.padding(top = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(19.dp))
                    Text("El primer acceso requiere conexión.", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun LoginField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    isPassword: Boolean = false,
    onSubmit: (() -> Unit)? = null,
) {
    Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.clearAndSetSemantics {})
    Spacer(Modifier.height(5.dp))
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        enabled = enabled,
        shape = RoundedCornerShape(5.dp),
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = if (isPassword) KeyboardType.Password else KeyboardType.Email,
            imeAction = if (isPassword) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = KeyboardActions(onDone = { onSubmit?.invoke() }),
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
    )
}
