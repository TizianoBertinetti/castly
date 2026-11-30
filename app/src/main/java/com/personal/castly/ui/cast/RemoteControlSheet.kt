package com.personal.castly.ui.cast

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeMute
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.settings.AppSettings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.ui.theme.BrandTitle
import com.personal.castly.ui.theme.themedHeader
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteControlSheet(
    sessionState: CastSessionState,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val options by CastManager.options.collectAsStateWithLifecycle()
    val choice by CastManager.choice.collectAsStateWithLifecycle()
    val queue by CastQueue.items.collectAsStateWithLifecycle()
    val subtitlesEnabled by AppSettings.subtitlesEnabled.collectAsStateWithLifecycle()
    var showChoices by remember { mutableStateOf(false) }
    val sliderColors = SliderDefaults.colors(
        thumbColor = MaterialTheme.colorScheme.onSurface,
        activeTrackColor = MaterialTheme.colorScheme.primary,
        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        disabledThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
        disabledActiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        disabledInactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        // Con scroll: con el celular acostado la hoja no entra entera
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Encabezado mitad y mitad: en qué TV se está viendo
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .themedHeader(colonBase = MaterialTheme.colorScheme.surfaceVariant, topSplit = 0.55f, bottomSplit = 0.40f)
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Reproduciendo en",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f)
                    )
                    Text(
                        (sessionState.deviceName ?: "TV").uppercase(),
                        style = BrandTitle.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize),
                        color = MaterialTheme.colorScheme.onPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = MaterialTheme.colorScheme.onPrimary)
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Text(
                text = sessionState.videoTitle ?: "Video",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface
            )
            sessionState.quality?.let { quality ->
                Text(
                    "${quality}p" + if (choice.maxHeight == null) " · automática" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            // Siguió donde se había dejado: un toque para volver al principio
            sessionState.resumedFromMs?.let { from ->
                Row(
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Siguió desde ${formatTime(from)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { CastManager.restartFromBeginning() }) { Text("Desde el principio") }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Progreso arriba de los botones (como YouTube/Spotify). Mientras se arrastra solo se
            // mueve el pulgar; el seek se manda al soltar (cada seek de HLS rearma el stream).
            if (sessionState.canSeek && sessionState.durationMs > 0) {
                var dragProgress by remember { mutableStateOf<Float?>(null) }
                val progress = dragProgress
                    ?: (sessionState.positionMs.toFloat() / sessionState.durationMs).coerceIn(0f, 1f)

                Slider(
                    value = progress,
                    onValueChange = { dragProgress = it },
                    onValueChangeFinished = {
                        dragProgress?.let { CastManager.seekTo((it * sessionState.durationMs).toLong()) }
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
                        formatTime(dragProgress?.let { (it * sessionState.durationMs).toLong() } ?: sessionState.positionMs),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(formatTime(sessionState.durationMs), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (!sessionState.canSeek && !sessionState.isBuffering) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("EN VIVO", style = BrandTitle.copy(fontSize = MaterialTheme.typography.titleMedium.fontSize), color = MaterialTheme.colorScheme.tertiary)
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // -10s / Play-Pausa / +10s (en vivo solo Play-Pausa)
            val canSkip = sessionState.canSeek && !sessionState.isBuffering
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (sessionState.canSeek) {
                    IconButton(onClick = { CastManager.skip(-CastManager.SKIP_MS) }, enabled = canSkip, modifier = Modifier.size(64.dp)) {
                        Icon(Icons.Default.Replay10, contentDescription = "Retroceder 10 segundos", modifier = Modifier.size(36.dp))
                    }
                }

                Surface(
                    onClick = { if (sessionState.isPlaying) CastManager.pause() else CastManager.play() },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    border = BorderStroke(3.dp, MaterialTheme.colorScheme.onSurface),
                    modifier = Modifier.size(88.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (sessionState.isBuffering) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 3.dp, modifier = Modifier.size(36.dp))
                        } else {
                            Icon(
                                imageVector = if (sessionState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (sessionState.isPlaying) "Pausar" else "Reproducir",
                                modifier = Modifier.size(44.dp),
                                tint = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                    }
                }

                if (sessionState.canSeek) {
                    IconButton(onClick = { CastManager.skip(CastManager.SKIP_MS) }, enabled = canSkip, modifier = Modifier.size(64.dp)) {
                        Icon(Icons.Default.Forward10, contentDescription = "Adelantar 10 segundos", modifier = Modifier.size(36.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            // Volumen del TV: barra absoluta 0-100 (sin RenderingControl queda deshabilitada)
            val volume = sessionState.volume
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = when {
                        volume == null -> Icons.AutoMirrored.Filled.VolumeOff
                        volume == 0 -> Icons.AutoMirrored.Filled.VolumeMute
                        volume < 50 -> Icons.AutoMirrored.Filled.VolumeDown
                        else -> Icons.AutoMirrored.Filled.VolumeUp
                    },
                    contentDescription = "Volumen del TV",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = (volume ?: 0).toFloat(),
                    onValueChange = { CastManager.setVolume(it.roundToInt()) },
                    valueRange = 0f..100f,
                    enabled = volume != null,
                    colors = sliderColors,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp)
                        .semantics {
                            val volVal = volume ?: 0
                            contentDescription = "Volumen del TV"
                            stateDescription = if (volume != null) "Volumen $volVal por ciento" else "Volumen no disponible"
                        }
                )
                Text(
                    text = volume?.toString() ?: "--",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(32.dp)
                )
            }

            // Calidad, audio y subtítulos mientras se ve: se rearma el stream desde donde va
            if (!options.isEmpty) {
                Spacer(modifier = Modifier.height(16.dp))
                if (showChoices) {
                    StreamChoicePicker(
                        options, choice, subtitlesEnabled,
                        onChange = { CastManager.changeChoice(it) }
                    )
                } else {
                    TextButton(onClick = { showChoices = true }) {
                        Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Calidad, audio y subtítulos")
                    }
                }
            }

            // Lo que sigue cuando termine este
            if (queue.isNotEmpty()) {
                Spacer(modifier = Modifier.height(16.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "A continuación",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { CastManager.playNext() }) {
                        Icon(Icons.Default.SkipNext, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Siguiente")
                    }
                }
                queue.forEachIndexed { index, video ->
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${index + 1}. ${video.title ?: video.displayUrl}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { CastQueue.remove(video) }) {
                            Icon(Icons.Default.Close, contentDescription = "Sacar de la cola", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            OutlinedButton(
                onClick = { CastManager.stop(); onDismiss() },
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Stop, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Detener transmisión", color = MaterialTheme.colorScheme.tertiary)
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

private fun formatTime(ms: Long): String {
    if (ms <= 0) return "00:00"
    val totalSeconds = (ms / 1000).toInt()
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}
