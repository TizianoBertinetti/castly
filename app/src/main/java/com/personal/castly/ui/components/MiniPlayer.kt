package com.personal.castly.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastSessionState
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.themedHeader

/** Barra compacta con lo que se está casteando; al tocarla se abre el control remoto. */
@Composable
fun MiniPlayer(
    sessionState: CastSessionState,
    onPlayPause: () -> Unit,
    onStop: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!sessionState.isCasting) return
    val shape = RoundedCornerShape(16.dp)
    val onHeader = MaterialTheme.colorScheme.onPrimary
    val accent = Castly.colors.headerAccent

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(shape)
            .themedHeader(colonBase = MaterialTheme.colorScheme.surfaceVariant, topSplit = 0.30f, bottomSplit = 0.18f)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.CastConnected,
                contentDescription = null,
                tint = onHeader,
                modifier = Modifier.size(26.dp)
            )
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = sessionState.videoTitle ?: "Video en reproducción",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = onHeader,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val live = !sessionState.canSeek && !sessionState.isBuffering
                    if (live) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(accent, CircleShape)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                    }
                    Text(
                        text = when {
                            sessionState.isBuffering -> "Cargando en ${sessionState.deviceName ?: "el TV"}…"
                            live -> "En vivo · ${sessionState.deviceName ?: "Smart TV"}"
                            else -> "En ${sessionState.deviceName ?: "Smart TV"}"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = onHeader.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            IconButton(onClick = onPlayPause) {
                Icon(
                    imageVector = if (sessionState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (sessionState.isPlaying) "Pausar" else "Reproducir",
                    tint = onHeader
                )
            }
            IconButton(onClick = onStop) {
                Icon(Icons.Default.Stop, contentDescription = "Detener", tint = onHeader)
            }
        }

        // Progreso: barra real si hay duración, animada mientras carga, nada en vivo
        val trackColor = onHeader.copy(alpha = if (Castly.colors.hasSplitHeader) 0.12f else 0.3f)
        when {
            sessionState.isBuffering -> LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = accent,
                trackColor = trackColor
            )
            sessionState.canSeek && sessionState.durationMs > 0 -> LinearProgressIndicator(
                progress = { (sessionState.positionMs.toFloat() / sessionState.durationMs).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = onHeader,
                trackColor = trackColor,
                drawStopIndicator = {}
            )
        }
    }
}
