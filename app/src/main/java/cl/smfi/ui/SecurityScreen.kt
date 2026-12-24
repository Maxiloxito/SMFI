package cl.smfi.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun SecurityScreen(
    busy: Boolean,
    sernaPassEnabled: Boolean,
    onBack: () -> Unit,
    onCreate: (String, String, String) -> Unit,
    onChange: (String, String, String) -> Unit,
    onDisable: (String) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var confirmDisable by remember { mutableStateOf(false) }
    var wasBusy by remember { mutableStateOf(busy) }
    LaunchedEffect(busy) {
        if (wasBusy && !busy) {
            password = ""
            code = ""
            confirmation = ""
        }
        wasBusy = busy
    }
    val mismatch = confirmation.length == 5 && confirmation != code
    val canSave = !busy && password.isNotEmpty() && code.length == 5 && code == confirmation

    Column(
        modifier = Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        FieldScreenHeader("Seguridad", onBack)
        FieldPanel {
            FieldSectionTitle("Serna Pass")
            Text(
                if (sernaPassEnabled) "Activo" else "Sin código activo",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text("Usa este código para desbloquear una sesión guardada sin conexión.")
        }
        FieldPanel {
            FieldSectionTitle(if (sernaPassEnabled) "Actualizar código" else "Crear código")
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Contraseña actual") },
                singleLine = true,
                enabled = !busy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            )
            OutlinedTextField(
                value = code,
                onValueChange = { input -> code = input.filter(Char::isDigit).take(5) },
                label = { Text("Nuevo código") },
                supportingText = { Text("Usa 5 dígitos. Evita secuencias y repeticiones.") },
                singleLine = true,
                enabled = !busy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            )
            OutlinedTextField(
                value = confirmation,
                onValueChange = { input -> confirmation = input.filter(Char::isDigit).take(5) },
                label = { Text("Confirmar código") },
                supportingText = if (mismatch) ({ Text("Los códigos deben coincidir.") }) else null,
                singleLine = true,
                enabled = !busy,
                isError = mismatch,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            )
            Button(
                onClick = {
                    if (sernaPassEnabled) onChange(password, code, confirmation)
                    else onCreate(password, code, confirmation)
                },
                enabled = canSave,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Text(if (busy) "Guardando…" else if (sernaPassEnabled) "Actualizar Serna Pass" else "Crear Serna Pass")
            }
            if (sernaPassEnabled) {
                OutlinedButton(
                    onClick = { onCreate(password, code, confirmation) },
                    enabled = canSave,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                ) { Text("Reemplazar sin cerrar otras sesiones") }
            }
        }
        if (sernaPassEnabled) {
            OutlinedButton(
                onClick = { confirmDisable = true },
                enabled = !busy && password.isNotEmpty(),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Deshabilitar Serna Pass") }
        }
    }

    if (confirmDisable) {
        AlertDialog(
            onDismissRequest = { confirmDisable = false },
            title = { Text("Deshabilitar Serna Pass") },
            text = {
                Text(
                    "El Serna Pass quedará deshabilitado de inmediato: no podrás usarlo para iniciar sesión ni para " +
                        "desbloquear sin conexión. El mismo código no podrá reutilizarse por 24 horas.",
                )
            },
            confirmButton = {
                Button(colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), onClick = {
                    confirmDisable = false
                    onDisable(password)
                }, modifier = Modifier.heightIn(min = 48.dp), shape = MaterialTheme.shapes.small) { Text("Deshabilitar") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisable = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancelar") }
            },
        )
    }
}
