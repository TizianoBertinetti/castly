package com.personal.castly.ui.cast

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.cast.PhoneAudioDrift
import com.personal.castly.cast.PhoneAudioState
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.WEB_PLAYBACK_RATES
import com.personal.castly.core.stream.WebAspectFit
import com.personal.castly.core.stream.WebReceiverDisplayPrefs
import com.personal.castly.core.stream.WebSubtitleBackground
import com.personal.castly.core.stream.WebSubtitleColor
import com.personal.castly.core.stream.WebSubtitleSize
import com.personal.castly.data.history.CastQueue
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import kotlin.math.abs

@Composable
internal fun JumpsDockPanel(
    sessionState: CastSessionState,
    jump: JumpCapabilities
) {
    val haptics = LocalHapticFeedback.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
        ) {
            listOf(
                "-1m" to -60_000L,
                "-30s" to -30_000L,
                "+30s" to 30_000L,
                "+1m" to 60_000L
            ).forEach { (label, deltaMs) ->
                val jumpEnabled = if (deltaMs < 0) jump.canRewind else jump.canForward
                OutlinedButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        CastManager.skip(deltaMs)
                    },
                    enabled = jumpEnabled,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 36.dp)
                ) {
                    Text(label, style = MaterialTheme.typography.labelMedium.tabular())
                }
            }
        }
        if (jump.hasLiveDvr && sessionState.liveBehindMs > 0L) {
            Button(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    CastManager.goLive()
                },
                enabled = !sessionState.isBuffering,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                modifier = Modifier.defaultMinSize(minHeight = 36.dp)
            ) {
                Text("Volver al vivo", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun SleepTimerDockPanel(
    sessionState: CastSessionState,
    pickedSleepMin: Int?,
    onPickSleepMin: (Int?) -> Unit
) {
    val timerColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
    )
    val timerOff = !sessionState.sleepAfterCurrent && sessionState.sleepTimerEndMs == null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        FilterChip(
            selected = timerOff,
            onClick = {
                onPickSleepMin(null)
                CastManager.setSleepTimerMinutes(null)
            },
            label = { Text("Apagado") },
            shape = CircleShape,
            colors = timerColors
        )
        listOf(15, 30, 45, 60).forEach { mins ->
            FilterChip(
                selected = !sessionState.sleepAfterCurrent && sessionState.sleepTimerEndMs != null && pickedSleepMin == mins,
                onClick = {
                    onPickSleepMin(mins)
                    CastManager.setSleepTimerMinutes(mins)
                },
                label = { Text("$mins min") },
                shape = CircleShape,
                colors = timerColors
            )
        }
        if (!sessionState.isScreenMirroring) {
            FilterChip(
                selected = sessionState.sleepAfterCurrent,
                onClick = {
                    onPickSleepMin(null)
                    CastManager.setSleepAfterCurrentVideo()
                },
                label = { Text("Al terminar") },
                shape = CircleShape,
                colors = timerColors
            )
        }
    }
}

@Composable
internal fun QueueDockPanel(queue: List<VideoUrl>) {
    if (queue.isEmpty()) {
        Text(
            text = "No quedan videos en la cola",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
        )
    } else {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "A continuación",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { CastQueue.clear() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                ) {
                    Text("Vaciar")
                }
                TextButton(
                    onClick = { CastManager.playNext() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = Castly.colors.accentText)
                ) {
                    Icon(Icons.Default.SkipNext, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Siguiente")
                }
            }
            queue.forEachIndexed { index, video ->
                QueueItemRow(
                    index = index,
                    count = queue.size,
                    video = video,
                    onPlay = { CastManager.playFromQueue(video) },
                    onMoveUp = { CastQueue.move(index, index - 1) },
                    onMoveDown = { CastQueue.move(index, index + 1) },
                    onRemove = { CastQueue.remove(video) }
                )
            }
        }
    }
}

@Composable
internal fun WebDockControls(
    canSeek: Boolean,
    isScreenMirroring: Boolean,
    display: WebReceiverDisplayPrefs,
    modifier: Modifier = Modifier
) {
    val chipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
    )
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (canSeek && !isScreenMirroring) {
            WebChipRow(title = "Velocidad") {
                WEB_PLAYBACK_RATES.forEach { rate ->
                    val label = when {
                        abs(rate - 1.0f) < 0.01f -> "1x"
                        abs(rate - 1.5f) < 0.01f -> "1.5x"
                        abs(rate - 2.0f) < 0.01f -> "2x"
                        else -> "${rate}x"
                    }
                    FilterChip(
                        selected = abs(display.playbackRate - rate) < 0.01f,
                        onClick = { CastManager.setWebPlaybackRate(rate) },
                        label = { Text(label, style = MaterialTheme.typography.labelMedium.tabular()) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                }
            }
        }
        WebChipRow(title = "Ajuste de imagen") {
            WebAspectFit.entries.forEach { fit ->
                FilterChip(
                    selected = display.aspectFit == fit,
                    onClick = { CastManager.setWebAspectFit(fit) },
                    label = { Text(fit.label, style = MaterialTheme.typography.labelMedium) },
                    shape = CircleShape,
                    colors = chipColors
                )
            }
        }
        if (!isScreenMirroring) {
            WebChipRow(title = "Subtítulos") {
                WebSubtitleSize.entries.forEach { size ->
                    FilterChip(
                        selected = display.subtitleSize == size,
                        onClick = { CastManager.setWebSubtitleStyle(subtitleSize = size) },
                        label = { Text(size.label, style = MaterialTheme.typography.labelMedium) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                }
            }
            WebChipRow(title = "Color y fondo de subtítulos") {
                WebSubtitleColor.entries.forEach { color ->
                    FilterChip(
                        selected = display.subtitleColor == color,
                        onClick = { CastManager.setWebSubtitleStyle(subtitleColor = color) },
                        label = { Text(color.label, style = MaterialTheme.typography.labelMedium) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                }
                WebSubtitleBackground.entries.forEach { bg ->
                    FilterChip(
                        selected = display.subtitleBackground == bg,
                        onClick = { CastManager.setWebSubtitleStyle(subtitleBackground = bg) },
                        label = { Text(bg.label, style = MaterialTheme.typography.labelMedium) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                }
            }
        }
    }
}

@Composable
private fun WebChipRow(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            content()
        }
    }
}

@Composable
internal fun PhoneAudioPanel(
    state: PhoneAudioState,
    canSeek: Boolean,
    volumeKeysControlTv: Boolean,
    onVolumeKeysToggle: (Boolean) -> Unit,
    onToggle: (Boolean) -> Unit,
    onAdjustOffset: (Long) -> Unit,
    onResetOffset: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        PhoneAudioToggleRow(state = state, onToggle = onToggle)

        state.error?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        if (!state.enabled) {
            VolumeKeysControlRow(
                volumeKeysControlTv = volumeKeysControlTv,
                onVolumeKeysToggle = onVolumeKeysToggle
            )
        }

        if (state.enabled) {
            Text(
                text = "El volumen del Bluetooth se controla con las teclas físicas del celular.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (canSeek) {
                PhoneAudioSyncRow(
                    offsetMs = state.offsetMs,
                    onAdjustOffset = onAdjustOffset,
                    onResetOffset = onResetOffset
                )
            }
        }
    }
}

@Composable
private fun PhoneAudioToggleRow(
    state: PhoneAudioState,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "Audio en celular / Bluetooth",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            val subtitle = when {
                state.enabled && state.isBuffering -> "Conectando audio por ${state.outputLabel}…"
                state.enabled -> "Sonando por ${state.outputLabel} · TV silenciado"
                state.isBluetoothConnected -> "Dispositivo Bluetooth listo · silencia el TV al activar"
                else -> "Silencia el TV y saca el sonido por el celular o tu Bluetooth"
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (state.enabled && state.isBuffering) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Switch(
            checked = state.enabled,
            onCheckedChange = onToggle
        )
    }
}

@Composable
private fun VolumeKeysControlRow(
    volumeKeysControlTv: Boolean,
    onVolumeKeysToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "Botones de volumen para el TV",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = if (volumeKeysControlTv) "Los botones del celular suben y bajan el TV" else "Los botones del celular manejan solo el celular",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = volumeKeysControlTv, onCheckedChange = onVolumeKeysToggle)
    }
}

@Composable
private fun PhoneAudioSyncRow(
    offsetMs: Long,
    onAdjustOffset: (Long) -> Unit,
    onResetOffset: () -> Unit
) {
    val chipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
    )
    WebChipRow("Sincronización con la imagen") {
        FilterChip(
            selected = false,
            onClick = { onAdjustOffset(-500L) },
            enabled = offsetMs > PhoneAudioDrift.MIN_OFFSET_MS,
            label = { Text("-0.5s", style = MaterialTheme.typography.labelMedium.tabular()) },
            shape = CircleShape,
            colors = chipColors
        )
        FilterChip(
            selected = false,
            onClick = { onAdjustOffset(-100L) },
            enabled = offsetMs > PhoneAudioDrift.MIN_OFFSET_MS,
            label = { Text("-0.1s", style = MaterialTheme.typography.labelMedium.tabular()) },
            shape = CircleShape,
            colors = chipColors
        )
        FilterChip(
            selected = offsetMs != 0L,
            onClick = { if (offsetMs != 0L) onResetOffset() },
            label = { Text(PhoneAudioDrift.formatOffset(offsetMs), style = MaterialTheme.typography.labelMedium.tabular()) },
            shape = CircleShape,
            colors = chipColors
        )
        FilterChip(
            selected = false,
            onClick = { onAdjustOffset(100L) },
            enabled = offsetMs < PhoneAudioDrift.MAX_OFFSET_MS,
            label = { Text("+0.1s", style = MaterialTheme.typography.labelMedium.tabular()) },
            shape = CircleShape,
            colors = chipColors
        )
        FilterChip(
            selected = false,
            onClick = { onAdjustOffset(500L) },
            enabled = offsetMs < PhoneAudioDrift.MAX_OFFSET_MS,
            label = { Text("+0.5s", style = MaterialTheme.typography.labelMedium.tabular()) },
            shape = CircleShape,
            colors = chipColors
        )
    }
}
