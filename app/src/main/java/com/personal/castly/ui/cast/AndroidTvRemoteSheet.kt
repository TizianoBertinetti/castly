package com.personal.castly.ui.cast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.AndroidTvKey
import com.personal.castly.cast.AndroidTvRemoteController
import com.personal.castly.cast.AndroidTvRemotePhase
import com.personal.castly.cast.DiscoveredDevice

/**
 * Control remoto de un Google TV / Android TV: la primera vez empareja con el código que muestra la
 * tele; después, flechas, OK, Atrás, Inicio, volumen y encendido. Independiente de lo que se castea.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AndroidTvRemoteSheet(device: DiscoveredDevice, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val state by AndroidTvRemoteController.state.collectAsStateWithLifecycle()

    DisposableEffect(device.id) {
        AndroidTvRemoteController.open(device)
        onDispose { AndroidTvRemoteController.close() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "CONTROL DE GOOGLE TV",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = device.friendlyName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Cerrar")
                }
            }
            Spacer(Modifier.height(16.dp))

            when (state.phase) {
                AndroidTvRemotePhase.IDLE, AndroidTvRemotePhase.CONNECTING -> {
                    CircularProgressIndicator(modifier = Modifier.padding(24.dp))
                    Text("Conectando con la tele…", style = MaterialTheme.typography.bodyMedium)
                }

                AndroidTvRemotePhase.NEEDS_PAIRING -> {
                    Text(
                        text = "Para manejar la tele desde el celular, emparejá Castly una sola vez. " +
                            "Al tocar Emparejar, la tele muestra un código de 6 caracteres.",
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = AndroidTvRemoteController::startPairing) { Text("Emparejar") }
                }

                AndroidTvRemotePhase.WAITING_CODE -> PairingCodeInput(message = state.message)

                AndroidTvRemotePhase.ERROR -> {
                    Text(
                        text = state.message ?: "No se pudo conectar con la tele.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = AndroidTvRemoteController::retry) { Text("Reintentar") }
                        if (AndroidTvRemoteController.isPaired(device)) {
                            TextButton(onClick = { AndroidTvRemoteController.forget(device) }) { Text("Olvidar y emparejar") }
                        }
                    }
                }

                AndroidTvRemotePhase.CONNECTED -> {
                    RemotePad(
                        volumeText = state.volume?.let { v ->
                            val max = state.volumeMax
                            val base = if (max != null && max != 100) "Volumen $v/$max" else "Volumen $v"
                            if (state.muted) "$base · silenciado" else base
                        },
                        isOn = state.isOn
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { AndroidTvRemoteController.forget(device) }) {
                        Text("Olvidar esta tele")
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingCodeInput(message: String?) {
    var code by remember { mutableStateOf("") }
    val submit = { AndroidTvRemoteController.submitCode(code) }
    Text(
        text = message ?: "Escribí el código que aparece en la tele.",
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center
    )
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = code,
        onValueChange = { raw -> code = raw.uppercase().filter { it.isLetterOrDigit() }.take(6) },
        label = { Text("Código de la tele") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Done
        ),
        keyboardActions = KeyboardActions(onDone = { submit() })
    )
    Spacer(Modifier.height(12.dp))
    Button(onClick = submit, enabled = code.length == 6) { Text("Confirmar") }
}

@Composable
private fun RemotePad(volumeText: String?, isOn: Boolean?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        RemoteKey(AndroidTvKey.POWER, Icons.Filled.PowerSettingsNew)
        Text(
            text = when (isOn) {
                true -> "Tele prendida"
                false -> "Tele en reposo"
                null -> ""
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        RemoteKey(AndroidTvKey.MEDIA_PLAY_PAUSE, Icons.Filled.PlayArrow)
    }
    Spacer(Modifier.height(12.dp))

    // Cruceta con OK al centro
    RemoteKey(AndroidTvKey.DPAD_UP, Icons.Filled.KeyboardArrowUp, big = true)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RemoteKey(AndroidTvKey.DPAD_LEFT, Icons.Filled.KeyboardArrowLeft, big = true)
        OkKey()
        RemoteKey(AndroidTvKey.DPAD_RIGHT, Icons.Filled.KeyboardArrowRight, big = true)
    }
    RemoteKey(AndroidTvKey.DPAD_DOWN, Icons.Filled.KeyboardArrowDown, big = true)
    Spacer(Modifier.height(12.dp))

    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        RemoteKey(AndroidTvKey.BACK, Icons.AutoMirrored.Filled.ArrowBack)
        RemoteKey(AndroidTvKey.HOME, Icons.Filled.Home)
    }
    Spacer(Modifier.height(12.dp))

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        RemoteKey(AndroidTvKey.VOLUME_DOWN, Icons.AutoMirrored.Filled.VolumeDown)
        RemoteKey(AndroidTvKey.VOLUME_MUTE, Icons.AutoMirrored.Filled.VolumeOff)
        RemoteKey(AndroidTvKey.VOLUME_UP, Icons.AutoMirrored.Filled.VolumeUp)
    }
    if (volumeText != null) {
        Text(
            text = volumeText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}

@Composable
private fun RemoteKey(key: AndroidTvKey, icon: ImageVector, big: Boolean = false) {
    val haptics = LocalHapticFeedback.current
    FilledTonalIconButton(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            AndroidTvRemoteController.sendKey(key)
        },
        modifier = Modifier.size(if (big) 64.dp else 52.dp)
    ) {
        Icon(icon, contentDescription = key.label, modifier = Modifier.size(if (big) 32.dp else 24.dp))
    }
}

@Composable
private fun OkKey() {
    val haptics = LocalHapticFeedback.current
    Surface(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            AndroidTvRemoteController.sendKey(AndroidTvKey.DPAD_CENTER)
        },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        modifier = Modifier.size(76.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text("OK", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
    }
}
