package com.personal.castly.ui.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderColors
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.theme.tabular

@Composable
internal fun RemoteTimelineSection(
    sessionState: CastSessionState,
    hasLiveDvr: Boolean,
    lowLatencyLive: Boolean,
    sliderColors: SliderColors
) {
    // Progreso con burbuja flotante durante el arrastre
    if (sessionState.canSeek && sessionState.durationMs > 0) {
        SeekableProgressBar(sessionState = sessionState, sliderColors = sliderColors)
    } else if (hasLiveDvr) {
        LiveDvrProgressBar(
            sessionState = sessionState,
            lowLatencyLive = lowLatencyLive,
            sliderColors = sliderColors
        )
    } else if (!sessionState.canSeek && !sessionState.isBuffering) {
        NonSeekableLiveRow(
            isScreenMirroring = sessionState.isScreenMirroring,
            lowLatencyLive = lowLatencyLive
        )
    }
}

@Composable
private fun SeekableProgressBar(
    sessionState: CastSessionState,
    sliderColors: SliderColors
) {
    val haptics = LocalHapticFeedback.current
    var dragProgress by remember { mutableStateOf<Float?>(null) }
    val progress = dragProgress
        ?: (sessionState.positionMs.toFloat() / sessionState.durationMs).coerceIn(0f, 1f)

    val activeDrag = dragProgress
    if (activeDrag != null) {
        val currentPosMs = (activeDrag * sessionState.durationMs).toLong()
        TimelineDragBubble(
            text = formatTime(currentPosMs),
            fraction = activeDrag,
            bubbleWidth = 64.dp
        )
        Spacer(modifier = Modifier.height(2.dp))
    }

    Slider(
        value = progress,
        onValueChange = { dragProgress = it },
        onValueChangeFinished = {
            dragProgress?.let {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                CastManager.seekTo((it * sessionState.durationMs).toLong())
            }
            dragProgress = null
        },
        enabled = !sessionState.isBuffering || dragProgress != null,
        colors = sliderColors,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                val currentPosMs = dragProgress?.let { (it * sessionState.durationMs).toLong() } ?: sessionState.positionMs
                contentDescription = "Posición de reproducción"
                stateDescription = "Posición ${formatTime(currentPosMs)} de ${formatTime(sessionState.durationMs)}"
            }
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = formatTime(dragProgress?.let { (it * sessionState.durationMs).toLong() } ?: sessionState.positionMs),
            style = MaterialTheme.typography.labelMedium.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = formatTime(sessionState.durationMs),
            style = MaterialTheme.typography.labelMedium.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LiveDvrProgressBar(
    sessionState: CastSessionState,
    lowLatencyLive: Boolean,
    sliderColors: SliderColors
) {
    val haptics = LocalHapticFeedback.current
    var dragLiveProgress by remember { mutableStateOf<Float?>(null) }
    val dvrMs = sessionState.liveDvrMs.coerceAtLeast(1L)
    val liveProgress = dragLiveProgress
        ?: ((dvrMs - sessionState.liveBehindMs).toFloat() / dvrMs.toFloat()).coerceIn(0f, 1f)
    val shownBehindMs = dragLiveProgress?.let {
        ((1f - it) * dvrMs).toLong().coerceIn(0L, dvrMs)
    } ?: sessionState.liveBehindMs

    val activeDrag = dragLiveProgress
    if (activeDrag != null) {
        val dragBehindMs = ((1f - activeDrag) * dvrMs).toLong().coerceIn(0L, dvrMs)
        val bubbleText = if (dragBehindMs <= 2_000L) "En vivo" else "-${formatTime(dragBehindMs)}"
        TimelineDragBubble(
            text = bubbleText,
            fraction = activeDrag,
            bubbleWidth = 72.dp
        )
        Spacer(modifier = Modifier.height(2.dp))
    }

    Slider(
        value = liveProgress,
        onValueChange = { dragLiveProgress = it },
        onValueChangeFinished = {
            dragLiveProgress?.let { fraction ->
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                val targetBehind = ((1f - fraction) * dvrMs).toLong().coerceIn(0L, dvrMs)
                if (targetBehind <= 2_000L) {
                    CastManager.goLive()
                } else {
                    CastManager.seekLiveBehind(targetBehind)
                }
            }
            dragLiveProgress = null
        },
        enabled = !sessionState.isBuffering || dragLiveProgress != null,
        colors = sliderColors,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "Línea de tiempo del vivo"
                stateDescription = if (shownBehindMs <= 2_000L) "En vivo" else "${formatTime(shownBehindMs)} detrás del vivo"
            }
    )
    LiveDvrControlsRow(
        dvrMs = dvrMs,
        shownBehindMs = shownBehindMs,
        isBuffering = sessionState.isBuffering,
        lowLatencyLive = lowLatencyLive
    )
}

@Composable
private fun LiveDvrControlsRow(
    dvrMs: Long,
    shownBehindMs: Long,
    isBuffering: Boolean,
    lowLatencyLive: Boolean
) {
    val haptics = LocalHapticFeedback.current
    val isAtLive = shownBehindMs <= 2_000L
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (isAtLive) "Inicio -${formatTime(dvrMs)}" else "-${formatTime(shownBehindMs)}",
            style = MaterialTheme.typography.labelMedium.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                onClick = {
                    if (!isBuffering) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        AppSettings.setLowLatencyLive(!lowLatencyLive)
                        CastManager.goLive()
                    }
                },
                enabled = !isBuffering,
                shape = CircleShape,
                color = if (lowLatencyLive) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = if (lowLatencyLive) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Bolt,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Baja latencia",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Surface(
                onClick = {
                    if (!isBuffering) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        CastManager.goLive()
                    }
                },
                enabled = !isBuffering,
                shape = CircleShape,
                color = if (isAtLive) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.primaryContainer,
                contentColor = if (isAtLive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onPrimaryContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(
                                if (isAtLive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onPrimaryContainer,
                                CircleShape
                            )
                    )
                    Text(
                        text = if (isAtLive) "En vivo" else "Ir al vivo",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun TimelineDragBubble(
    text: String,
    fraction: Float,
    bubbleWidth: Dp
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val xOffset = ((maxWidth - bubbleWidth) * fraction)
            .coerceIn(0.dp, (maxWidth - bubbleWidth).coerceAtLeast(0.dp))
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.primary,
            shadowElevation = 2.dp,
            modifier = Modifier
                .offset(x = xOffset)
                .widthIn(min = bubbleWidth)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.tabular(),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }
}

@Composable
private fun NonSeekableLiveRow(
    isScreenMirroring: Boolean,
    lowLatencyLive: Boolean
) {
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isScreenMirroring) {
            Box(modifier = Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Transmitiendo pantalla",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        } else {
            Surface(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    CastManager.goLive()
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.primary
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(modifier = Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                    Text(
                        text = "Ir al vivo",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    AppSettings.setLowLatencyLive(!lowLatencyLive)
                    CastManager.goLive()
                },
                shape = CircleShape,
                color = if (lowLatencyLive) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = if (lowLatencyLive) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Bolt,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "Baja latencia",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}
