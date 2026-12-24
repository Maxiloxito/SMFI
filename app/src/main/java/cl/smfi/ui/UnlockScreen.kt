package cl.smfi.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun UnlockScreen(
    busy: Boolean,
    username: String,
    onUnlock: (String, String) -> Unit,
    onBiometricUnlock: () -> Unit,
    onUsePassword: () -> Unit,
) {
    var user by remember(username) { mutableStateOf(username) }
    var code by remember { mutableStateOf("") }
    val canUnlock = !busy && code.length == 5 && user.isNotBlank()
    val submit: () -> Unit = { if (canUnlock) onUnlock(user, code) }

    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FieldSectionTitle("Desbloquear sesión")
        if (username.isNotBlank()) {
            Text("Cuenta guardada: $username", style = MaterialTheme.typography.bodyLarge)
        }
        FieldPanel {
            FieldSectionTitle("Serna Pass")
            OutlinedTextField(
                value = user,
                onValueChange = { user = it },
                label = { Text("Usuario") },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            )
            OutlinedTextField(
                value = code,
                onValueChange = { input -> code = input.filter(Char::isDigit).take(5) },
                label = { Text("Serna Pass") },
                supportingText = { Text("Ingresa tu código de 5 dígitos.") },
                singleLine = true,
                enabled = !busy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            )
            Button(
                onClick = submit,
                enabled = canUnlock,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text(if (busy) "Verificando sesión…" else "Desbloquear con Serna Pass") }
        }
        OutlinedButton(
            onClick = onBiometricUnlock,
            enabled = !busy && username.isNotBlank(),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text("Usar huella o rostro") }
        TextButton(
            onClick = onUsePassword,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("Iniciar sesión con contraseña") }
    }
}
