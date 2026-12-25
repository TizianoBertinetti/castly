package com.personal.castly.ui.cast

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import com.personal.castly.ui.components.REMOTE_PANEL_WIDTH
import androidx.compose.material3.VerticalDivider
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeMute
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.cast.PhoneAudioDrift
import com.personal.castly.cast.PhoneAudioState
import com.personal.castly.core.stream.WEB_PLAYBACK_RATES
import com.personal.castly.core.stream.WebAspectFit
import com.personal.castly.core.stream.WebReceiverDisplayPrefs
import com.personal.castly.core.stream.WebSubtitleBackground
import com.personal.castly.core.stream.WebSubtitleColor
import com.personal.castly.core.stream.WebSubtitleSize
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private enum class RemoteDockPanel {
    JUMPS,
    TRACKS,
    PHONE_AUDIO,
    WEB,
    TIMER,
    QUEUE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteFrame(docked: Boolean, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (!docked) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            content = content
        )
        return
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.width(REMOTE_PANEL_WIDTH).fillMaxHeight()) {
        Row {
            VerticalDivider(color = Castly.colors.divider)
            Column(
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.End))
                    .padding(vertical = 16.dp),
                content = content
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RemoteControlSheet(
    sessionState: CastSessionState,
    onDismiss: () -> Unit,
    onChangeTv: (() -> Unit)? = null,
    /** En una tablet queda fijo al costado en vez de tapar la pantalla. */
    docked: Boolean = false
) {
    val options by CastManager.options.collectAsStateWithLifecycle()
    val choice by CastManager.choice.collectAsStateWithLifecycle()
    val queue by CastQueue.items.collectAsStateWithLifecycle()
    val webDisplay by CastManager.webDisplayPrefs.collectAsStateWithLifecycle()
    val volumeKeysControlTv by AppSettings.volumeKeysControlTv.collectAsStateWithLifecycle()
    val phoneAudio by CastManager.phoneAudioState.collectAsStateWithLifecycle()
    val subtitlesEnabled by AppSettings.subtitlesEnabled.collectAsStateWithLifecycle()
    val lowLatencyLive by AppSettings.lowLatencyLive.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    var activeDock by remember { mutableStateOf<RemoteDockPanel?>(null) }
    // Si se está mandando a un Google TV, ofrecer también el control de la tele (flechas, Inicio, encendido).
    val googleTv = remember(sessionState.deviceName) { CastManager.currentDevice()?.takeIf { it.androidTvRemote } }
    var showTvRemote by remember { mutableStateOf(false) }

    val pickLocalSubtitle = rememberLocalSubtitlePicker { uri, label ->
        CastManager.changeChoice(choice.copy(subtitles = true, subtitleUrl = uri, subtitleLabel = label, subtitleOffsetMs = 0L))
    }

    var prevNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(sessionState.previousVideoExpiresAtMs) {
        val expiresAt = sessionState.previousVideoExpiresAtMs ?: return@LaunchedEffect
        prevNowMs = System.currentTimeMillis()
        while (System.currentTimeMillis() < expiresAt) {
            delay(1_000L)
            prevNowMs = System.currentTimeMillis()
        }
    }
    val prevRemainingSec = sessionState.previousVideoExpiresAtMs?.let {
        ((it - prevNowMs + 999L) / 1000L).coerceAtLeast(0L)
    } ?: 0L
    val hasPrevious = sessionState.previousVideoTitle != null && prevRemainingSec > 0L

    var sleepNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var pickedSleepMin by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(sessionState.sleepTimerEndMs) {
        val endMs = sessionState.sleepTimerEndMs
        if (endMs == null) {
            pickedSleepMin = null
        } else {
            sleepNowMs = System.currentTimeMillis()
            while (true) {
                delay(15_000L)
                sleepNowMs = System.currentTimeMillis()
            }
        }
    }

    val sliderColors = SliderDefaults.colors(
        thumbColor = MaterialTheme.colorScheme.primary,
        activeTrackColor = MaterialTheme.colorScheme.primary,
        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        disabledThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
        disabledActiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        disabledInactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
    )

    RemoteFrame(docked, onDismiss) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Encabezado limpio de TV en reproducción
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "REPRODUCIENDO EN",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Castly.colors.accentText
                            )
                            Text(
                                text = sessionState.deviceName ?: "TV",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (onChangeTv != null && !sessionState.isScreenMirroring) {
                            Surface(
                                onClick = onChangeTv,
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            ) {
                                Text(
                                    text = "Cambiar TV",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                        if (googleTv != null) {
                            IconButton(onClick = { showTvRemote = true }) {
                                Icon(
                                    Icons.Filled.SettingsRemote,
                                    contentDescription = "Control de la tele",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = sessionState.videoTitle ?: "Video",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )

                val qualityDesc = buildString {
                    sessionState.quality?.let { q ->
                        append("${q}p")
                        if (!sessionState.isScreenMirroring && choice.maxHeight == null) append(" · automática")
                    }
                }
                if (!sessionState.isScreenMirroring && !options.isEmpty) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Surface(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            activeDock = if (activeDock == RemoteDockPanel.TRACKS) null else RemoteDockPanel.TRACKS
                        },
                        shape = CircleShape,
                        color = if (activeDock == RemoteDockPanel.TRACKS) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = if (activeDock == RemoteDockPanel.TRACKS) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = if (qualityDesc.isNotEmpty()) "$qualityDesc · Calidad y audio" else "Calidad y audio",
                                style = MaterialTheme.typography.labelMedium.tabular(),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                } else if (qualityDesc.isNotEmpty()) {
                    Text(
                        text = qualityDesc,
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                val hasNextChip = !sessionState.isScreenMirroring && (queue.isNotEmpty() || sessionState.hasNextEpisode)
                val hasResumedChip = !sessionState.isScreenMirroring && sessionState.resumedFromMs != null
                if ((!sessionState.isScreenMirroring && hasPrevious) || hasNextChip || hasResumedChip) {
                    Spacer(modifier = Modifier.height(10.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (hasPrevious) {
                            val shortPrevTitle = sessionState.previousVideoTitle.orEmpty()
                                .trim()
                                .split(Regex("\\s+"))
                                .take(2)
                                .joinToString(" ")
                                .ifEmpty { "Anterior" }
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    CastManager.playPrevious()
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                            ) {
                                Text(
                                    text = "Volver a $shortPrevTitle (${formatTime(sessionState.previousVideoPositionMs)}) · ${formatCountdownSec(prevRemainingSec)}",
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                        if (hasNextChip) {
                            val nextLabel = queue.firstOrNull()?.let { it.title ?: it.displayUrl } ?: "próximo episodio"
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                Text(
                                    text = "Sigue: $nextLabel",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .widthIn(max = 220.dp)
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                        sessionState.resumedFromMs?.let { from ->
                            Surface(
                                onClick = { CastManager.restartFromBeginning() },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                Text(
                                    text = "Siguió desde ${formatTime(from)} · Reiniciar",
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = Castly.colors.accentText,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Progreso con burbuja flotante durante el arrastre
                val hasLiveDvr = sessionState.isLive && sessionState.liveDvrMs > 0L && !sessionState.isScreenMirroring
                val canJump = sessionState.canSeek || hasLiveDvr
                if (sessionState.canSeek && sessionState.durationMs > 0) {
                    var dragProgress by remember { mutableStateOf<Float?>(null) }
                    val progress = dragProgress
                        ?: (sessionState.positionMs.toFloat() / sessionState.durationMs).coerceIn(0f, 1f)

                    val activeDrag = dragProgress
                    if (activeDrag != null) {
                        val currentPosMs = (activeDrag * sessionState.durationMs).toLong()
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                            val bubbleWidth = 64.dp
                            val xOffset = ((maxWidth - bubbleWidth) * activeDrag)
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
                                    text = formatTime(currentPosMs),
                                    style = MaterialTheme.typography.labelMedium.tabular(),
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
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
                } else if (hasLiveDvr) {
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
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                            val bubbleWidth = 72.dp
                            val xOffset = ((maxWidth - bubbleWidth) * activeDrag)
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
                                    text = bubbleText,
                                    style = MaterialTheme.typography.labelMedium.tabular(),
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (shownBehindMs <= 2_000L) "Inicio -${formatTime(dvrMs)}" else "-${formatTime(shownBehindMs)}",
                            style = MaterialTheme.typography.labelMedium.tabular(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val isAtLive = shownBehindMs <= 2_000L
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                onClick = {
                                    if (!sessionState.isBuffering) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        AppSettings.setLowLatencyLive(!lowLatencyLive)
                                        CastManager.goLive()
                                    }
                                },
                                enabled = !sessionState.isBuffering,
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
                                    if (!sessionState.isBuffering) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        CastManager.goLive()
                                    }
                                },
                                enabled = !sessionState.isBuffering,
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
                } else if (!sessionState.canSeek && !sessionState.isBuffering) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (sessionState.isScreenMirroring) {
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

                Spacer(modifier = Modifier.height(16.dp))

                // Fila principal de transporte: Anterior / -10s / Play-Pausa / +10s / Siguiente
                val canRewind = canJump && !sessionState.isBuffering && (!hasLiveDvr || sessionState.liveBehindMs < sessionState.liveDvrMs)
                val canForward = canJump && !sessionState.isBuffering && (!hasLiveDvr || sessionState.liveBehindMs > 0L)
                if (!sessionState.isScreenMirroring) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (hasPrevious) {
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    CastManager.playPrevious()
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(44.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.SkipPrevious, contentDescription = "Volver al video anterior", modifier = Modifier.size(22.dp))
                                }
                            }
                        }

                        if (canJump) {
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    CastManager.skip(-CastManager.SKIP_MS)
                                },
                                enabled = canRewind,
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = if (canRewind) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.Replay10, contentDescription = "Retroceder 10 segundos", modifier = Modifier.size(24.dp))
                                }
                            }
                        }

                        Surface(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (sessionState.isPlaying) CastManager.pause() else CastManager.play()
                            },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            shadowElevation = 4.dp,
                            modifier = Modifier
                                .size(66.dp)
                                .semantics {
                                    contentDescription = when {
                                        sessionState.isBuffering -> "Cargando"
                                        sessionState.isPlaying -> "Pausar"
                                        else -> "Reproducir"
                                    }
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (sessionState.isBuffering) {
                                    CircularProgressIndicator(color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 3.dp, modifier = Modifier.size(30.dp))
                                } else {
                                    Icon(
                                        imageVector = if (sessionState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(34.dp)
                                    )
                                }
                            }
                        }

                        if (canJump) {
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    CastManager.skip(CastManager.SKIP_MS)
                                },
                                enabled = canForward,
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = if (canForward) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.Forward10, contentDescription = "Adelantar 10 segundos", modifier = Modifier.size(24.dp))
                                }
                            }
                        }

                        if (queue.isNotEmpty() || sessionState.hasNextEpisode) {
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    CastManager.playNext()
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(44.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.SkipNext, contentDescription = if (queue.isNotEmpty()) "Pasar al siguiente stream de la cola" else "Pasar al próximo episodio", modifier = Modifier.size(22.dp))
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                }

                // Volumen + Mute en cápsula
                val volume = sessionState.volume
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
                if (volumeUnknown) Text(
                    "Esta tele no deja cambiar el volumen desde el celular: usá su control.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                ) else Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                CastManager.toggleMute()
                            },
                            enabled = volume != null,
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                imageVector = when {
                                    shownVolume == null || sessionState.isMuted -> Icons.AutoMirrored.Filled.VolumeOff
                                    shownVolume == 0 -> Icons.AutoMirrored.Filled.VolumeMute
                                    shownVolume < 50 -> Icons.AutoMirrored.Filled.VolumeDown
                                    else -> Icons.AutoMirrored.Filled.VolumeUp
                                },
                                contentDescription = if (sessionState.isMuted) "Activar sonido del TV" else "Silenciar TV",
                                tint = if (sessionState.isMuted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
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
                            text = if (sessionState.isMuted) "Mudo" else shownVolume?.let { "$it%" } ?: "--",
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

                Spacer(modifier = Modifier.height(12.dp))

                // Dock único de herramientas
                val canShowTracks = !sessionState.isScreenMirroring && (!options.isEmpty || choice.subtitleUrl != null || sessionState.canSeek ||
                    (!sessionState.isWebReceiver && CastManager.canConvertForCurrentTv()))
                val canShowPhoneAudio = !sessionState.isScreenMirroring
                val effectiveDock = when {
                    activeDock == RemoteDockPanel.JUMPS && !canJump -> null
                    activeDock == RemoteDockPanel.TRACKS && !canShowTracks -> null
                    activeDock == RemoteDockPanel.PHONE_AUDIO && !canShowPhoneAudio -> null
                    activeDock == RemoteDockPanel.WEB && !sessionState.isWebReceiver -> null
                    activeDock == RemoteDockPanel.QUEUE && sessionState.isScreenMirroring -> null
                    else -> activeDock
                }
                val timerBadge = when {
                    sessionState.sleepAfterCurrent -> "Al fin"
                    sessionState.sleepTimerEndMs != null -> {
                        val mins = ((sessionState.sleepTimerEndMs - sleepNowMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                        "${mins}m"
                    }
                    else -> "Apagado"
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (canJump) {
                        DockButton(
                            icon = Icons.Default.Forward10,
                            label = "Saltos",
                            selected = effectiveDock == RemoteDockPanel.JUMPS,
                            onClick = { activeDock = if (effectiveDock == RemoteDockPanel.JUMPS) null else RemoteDockPanel.JUMPS },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (canShowTracks) {
                        val tracksLabel = when {
                            options.heights.size > 1 -> "Calidad"
                            options.audios.size > 1 -> "Audio"
                            else -> "Pistas"
                        }
                        DockButton(
                            icon = Icons.Default.Tune,
                            label = tracksLabel,
                            selected = effectiveDock == RemoteDockPanel.TRACKS,
                            onClick = { activeDock = if (effectiveDock == RemoteDockPanel.TRACKS) null else RemoteDockPanel.TRACKS },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (canShowPhoneAudio) {
                        DockButton(
                            icon = if (phoneAudio.isBluetoothConnected) Icons.Default.BluetoothAudio else Icons.Default.Headphones,
                            label = if (phoneAudio.isBluetoothConnected) "Bluetooth" else "Audio",
                            selected = effectiveDock == RemoteDockPanel.PHONE_AUDIO || phoneAudio.enabled,
                            onClick = { activeDock = if (effectiveDock == RemoteDockPanel.PHONE_AUDIO) null else RemoteDockPanel.PHONE_AUDIO },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (sessionState.isWebReceiver) {
                        DockButton(
                            icon = Icons.Default.AspectRatio,
                            label = "Pantalla",
                            selected = effectiveDock == RemoteDockPanel.WEB,
                            onClick = { activeDock = if (effectiveDock == RemoteDockPanel.WEB) null else RemoteDockPanel.WEB },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    DockButton(
                        icon = Icons.Default.Timer,
                        label = timerBadge,
                        selected = effectiveDock == RemoteDockPanel.TIMER || sessionState.sleepTimerEndMs != null || sessionState.sleepAfterCurrent,
                        onClick = { activeDock = if (effectiveDock == RemoteDockPanel.TIMER) null else RemoteDockPanel.TIMER },
                        modifier = Modifier.weight(1f)
                    )
                    if (!sessionState.isScreenMirroring) {
                        DockButton(
                            icon = Icons.AutoMirrored.Filled.QueueMusic,
                            label = "Cola (${queue.size})",
                            selected = effectiveDock == RemoteDockPanel.QUEUE,
                            onClick = { activeDock = if (effectiveDock == RemoteDockPanel.QUEUE) null else RemoteDockPanel.QUEUE },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                AnimatedVisibility(visible = effectiveDock != null) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(1.dp, Castly.colors.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                    ) {
                        Box(modifier = Modifier.padding(12.dp)) {
                            when (effectiveDock) {
                                RemoteDockPanel.JUMPS -> Column(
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
                                            val jumpEnabled = if (deltaMs < 0) canRewind else canForward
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
                                    if (hasLiveDvr && sessionState.liveBehindMs > 0L) {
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
                                RemoteDockPanel.TRACKS -> {
                                    val highestQuality = options.heights.maxOrNull()
                                    val canResetAutoQuality = choice.maxHeight == null && highestQuality != null &&
                                        sessionState.quality != null && sessionState.quality < highestQuality
                                    StreamChoicePicker(
                                        options = options,
                                        choice = choice,
                                        subtitlesDefault = subtitlesEnabled,
                                        onChange = { CastManager.changeChoice(it) },
                                        canResetAutoQuality = canResetAutoQuality,
                                        onPickLocalSubtitle = pickLocalSubtitle,
                                        videoTitle = sessionState.videoTitle.orEmpty(),
                                        canConvert = !sessionState.isWebReceiver && CastManager.canConvertForCurrentTv()
                                    )
                                }
                                RemoteDockPanel.PHONE_AUDIO -> PhoneAudioPanel(
                                    state = phoneAudio,
                                    canSeek = sessionState.canSeek,
                                    volumeKeysControlTv = volumeKeysControlTv,
                                    onVolumeKeysToggle = { value ->
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        AppSettings.setVolumeKeysControlTv(value)
                                    },
                                    onToggle = { enabled ->
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        CastManager.setPhoneAudioEnabled(enabled)
                                    },
                                    onAdjustOffset = { deltaMs ->
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        CastManager.adjustPhoneAudioOffset(deltaMs)
                                    },
                                    onResetOffset = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        CastManager.resetPhoneAudioOffset()
                                    }
                                )
                                RemoteDockPanel.TIMER -> {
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
                                                pickedSleepMin = null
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
                                                    pickedSleepMin = mins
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
                                                    pickedSleepMin = null
                                                    CastManager.setSleepAfterCurrentVideo()
                                                },
                                                label = { Text("Al terminar") },
                                                shape = CircleShape,
                                                colors = timerColors
                                            )
                                        }
                                    }
                                }
                                RemoteDockPanel.WEB -> WebDockControls(
                                    canSeek = sessionState.canSeek,
                                    isScreenMirroring = sessionState.isScreenMirroring,
                                    display = webDisplay
                                )
                                RemoteDockPanel.QUEUE -> {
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
                                null -> Unit
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
            }

            // Footer fijo siempre accesible para detener la transmisión
            HorizontalDivider(color = Castly.colors.divider)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Button(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        CastManager.stop()
                        onDismiss()
                    },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Detener transmisión", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
    googleTv?.let { tv ->
        if (showTvRemote) AndroidTvRemoteSheet(device = tv, onDismiss = { showTvRemote = false })
    }
}

@Composable
private fun DockButton(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 9.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.tabular(),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun WebDockControls(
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
private fun PhoneAudioPanel(
    state: PhoneAudioState,
    canSeek: Boolean,
    volumeKeysControlTv: Boolean,
    onVolumeKeysToggle: (Boolean) -> Unit,
    onToggle: (Boolean) -> Unit,
    onAdjustOffset: (Long) -> Unit,
    onResetOffset: () -> Unit
) {
    val chipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
    )
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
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

        state.error?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        if (!state.enabled) {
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

        if (state.enabled) {
            Text(
                text = "El volumen del Bluetooth se controla con las teclas físicas del celular.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (canSeek) {
                WebChipRow("Sincronización con la imagen") {
                    FilterChip(
                        selected = false,
                        onClick = { onAdjustOffset(-500L) },
                        enabled = state.offsetMs > PhoneAudioDrift.MIN_OFFSET_MS,
                        label = { Text("-0.5s", style = MaterialTheme.typography.labelMedium.tabular()) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onAdjustOffset(-100L) },
                        enabled = state.offsetMs > PhoneAudioDrift.MIN_OFFSET_MS,
                        label = { Text("-0.1s", style = MaterialTheme.typography.labelMedium.tabular()) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                    FilterChip(
                        selected = state.offsetMs != 0L,
                        onClick = { if (state.offsetMs != 0L) onResetOffset() },
                        label = { Text(PhoneAudioDrift.formatOffset(state.offsetMs), style = MaterialTheme.typography.labelMedium.tabular()) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onAdjustOffset(100L) },
                        enabled = state.offsetMs < PhoneAudioDrift.MAX_OFFSET_MS,
                        label = { Text("+0.1s", style = MaterialTheme.typography.labelMedium.tabular()) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                    FilterChip(
                        selected = false,
                        onClick = { onAdjustOffset(500L) },
                        enabled = state.offsetMs < PhoneAudioDrift.MAX_OFFSET_MS,
                        label = { Text("+0.5s", style = MaterialTheme.typography.labelMedium.tabular()) },
                        shape = CircleShape,
                        colors = chipColors
                    )
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSeconds = (ms / 1000L).toInt()
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}

private fun formatCountdownSec(totalSec: Long): String {
    val safe = totalSec.coerceAtLeast(0L)
    val m = safe / 60L
    val s = safe % 60L
    return String.format(Locale.ROOT, "%d:%02d", m, s)
}
