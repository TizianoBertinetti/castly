package com.personal.castly.ui.cast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeMute
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.ui.theme.tabular
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal data class JumpCapabilities(
    val hasLiveDvr: Boolean,
    val canJump: Boolean,
    val canRewind: Boolean,
    val canForward: Boolean
)

@Composable
internal fun RemoteTransportRow(
    sessionState: CastSessionState,
    jump: JumpCapabilities,
    hasPrevious: Boolean,
    hasQueue: Boolean
) {
    val haptics = LocalHapticFeedback.current
    // Fila principal de transporte: Anterior / -10s / Play-Pausa / +10s / Siguiente
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (hasPrevious) {
            TransportTrackButton(
                icon = Icons.Default.SkipPrevious,
                contentDescription = "Volver al video anterior",
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    CastManager.playPrevious()
                }
            )
        }

        if (jump.canJump) {
            TransportSkipButton(
                icon = Icons.Default.Replay10,
                contentDescription = "Retroceder 10 segundos",
                enabled = jump.canRewind,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    CastManager.skip(-CastManager.SKIP_MS)
                }
            )
        }

        TransportPlayPauseButton(
            isPlaying = sessionState.isPlaying,
            isBuffering = sessionState.isBuffering,
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                if (sessionState.isPlaying) CastManager.pause() else CastManager.play()
            }
        )

        if (jump.canJump) {
            TransportSkipButton(
                icon = Icons.Default.Forward10,
                contentDescription = "Adelantar 10 segundos",
                enabled = jump.canForward,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    CastManager.skip(CastManager.SKIP_MS)
                }
            )
        }

        if (hasQueue || sessionState.hasNextEpisode) {
            TransportTrackButton(
                icon = Icons.Default.SkipNext,
                contentDescription = if (hasQueue) "Pasar al siguiente stream de la cola" else "Pasar al próximo episodio",
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    CastManager.playNext()
                }
            )
        }
    }
}

@Composable
private fun TransportTrackButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.size(44.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
private fun TransportSkipButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(48.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(24.dp))
        }
    }
}

@Composable
private fun TransportPlayPauseButton(
    isPlaying: Boolean,
    isBuffering: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shadowElevation = 4.dp,
        modifier = Modifier
            .size(66.dp)
            .semantics {
                contentDescription = when {
                    isBuffering -> "Cargando"
                    isPlaying -> "Pausar"
                    else -> "Reproducir"
                }
            }
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (isBuffering) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(30.dp)
                )
            } else {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(34.dp)
                )
            }
        }
    }
}

@Composable
internal fun RemoteVolumeBar(
    volume: Int?,
    isMuted: Boolean,
    sliderColors: SliderColors
) {
    val haptics = LocalHapticFeedback.current
    var dragVolume by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(volume == null) { if (volume == null) dragVolume = null }
    val shownVolume = dragVolume?.roundToInt() ?: volume
    // Al conectar tarda un momento en llegar: recién después se da por hecho que la tele no lo informa
    var volumeUnknown by remember { mutableStateOf(false) }
    LaunchedEffect(volume == null) {
        volumeUnknown = false
        if (volume == null) {
            delay(5_000)
            volumeUnknown = true
        }
    }
    if (volumeUnknown) {
        Text(
            "Esta tele no deja cambiar el volumen desde el celular: usá su control.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
        )
    } else {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VolumeMuteButton(
                    shownVolume = shownVolume,
                    isMuted = isMuted,
                    enabled = volume != null,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        CastManager.toggleMute()
                    }
                )
                Slider(
                    value = dragVolume ?: (volume ?: 0).toFloat(),
                    onValueChange = {
                        dragVolume = it
                        CastManager.setVolume(it.roundToInt())
                    },
                    onValueChangeFinished = { dragVolume = null },
                    valueRange = 0f..100f,
                    enabled = volume != null,
                    colors = sliderColors,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                        .semantics {
                            val volVal = shownVolume ?: 0
                            contentDescription = "Volumen del TV"
                            stateDescription = if (shownVolume != null) "Volumen $volVal por ciento" else "Volumen no disponible"
                        }
                )
                Text(
                    text = if (isMuted) "Mudo" else shownVolume?.let { "$it%" } ?: "--",
                    style = MaterialTheme.typography.labelLarge.tabular(),
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.widthIn(min = 42.dp).padding(end = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun VolumeMuteButton(
    shownVolume: Int?,
    isMuted: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(40.dp)
    ) {
        Icon(
            imageVector = when {
                shownVolume == null || isMuted -> Icons.AutoMirrored.Filled.VolumeOff
                shownVolume == 0 -> Icons.AutoMirrored.Filled.VolumeMute
                shownVolume < 50 -> Icons.AutoMirrored.Filled.VolumeDown
                else -> Icons.AutoMirrored.Filled.VolumeUp
            },
            contentDescription = if (isMuted) "Activar sonido del TV" else "Silenciar TV",
            tint = if (isMuted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
