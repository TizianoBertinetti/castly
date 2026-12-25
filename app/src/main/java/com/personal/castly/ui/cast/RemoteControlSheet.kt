package com.personal.castly.ui.cast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.components.REMOTE_PANEL_WIDTH
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import java.util.Locale
import kotlinx.coroutines.delay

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

private data class RemoteSheetUiState(
    val activeDock: RemoteDockPanel?,
    val hasPrevious: Boolean,
    val prevRemainingSec: Long,
    val sleepNowMs: Long,
    val pickedSleepMin: Int?,
    val lowLatencyLive: Boolean,
    val showTvRemoteButton: Boolean
)

private data class RemoteSheetActions(
    val onDismiss: () -> Unit,
    val onChangeTv: (() -> Unit)?,
    val onOpenTvRemote: () -> Unit,
    val onSelectDock: (RemoteDockPanel?) -> Unit,
    val onPickSleepMin: (Int?) -> Unit,
    val onPickLocalSubtitle: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class)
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
    var activeDock by remember { mutableStateOf<RemoteDockPanel?>(null) }
    // Si se está mandando a un Google TV, ofrecer también el control de la tele (flechas, Inicio, encendido).
    val googleTv = remember(sessionState.deviceName) { CastManager.currentDevice()?.takeIf { it.androidTvRemote } }
    var showTvRemote by remember { mutableStateOf(false) }

    val pickLocalSubtitle = rememberLocalSubtitlePicker { uri, label ->
        CastManager.changeChoice(choice.copy(subtitles = true, subtitleUrl = uri, subtitleLabel = label, subtitleOffsetMs = 0L))
    }

    val prevRemainingSec = rememberPreviousVideoRemainingSec(sessionState.previousVideoExpiresAtMs)
    val hasPrevious = sessionState.previousVideoTitle != null && prevRemainingSec > 0L

    var sleepNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var pickedSleepMin by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(sessionState.sleepTimerEndMs) {
        if (sessionState.sleepTimerEndMs == null) {
            pickedSleepMin = null
        } else {
            sleepNowMs = System.currentTimeMillis()
            while (true) {
                delay(15_000L)
                sleepNowMs = System.currentTimeMillis()
            }
        }
    }

    val hasLiveDvr = sessionState.isLive && sessionState.liveDvrMs > 0L && !sessionState.isScreenMirroring
    val canJump = sessionState.canSeek || hasLiveDvr
    val jump = JumpCapabilities(
        hasLiveDvr = hasLiveDvr,
        canJump = canJump,
        canRewind = canJump && !sessionState.isBuffering && (!hasLiveDvr || sessionState.liveBehindMs < sessionState.liveDvrMs),
        canForward = canJump && !sessionState.isBuffering && (!hasLiveDvr || sessionState.liveBehindMs > 0L)
    )
    val dockData = RemoteDockData(
        sessionState = sessionState, jump = jump, options = options, choice = choice, queue = queue,
        webDisplay = webDisplay, phoneAudio = phoneAudio, volumeKeysControlTv = volumeKeysControlTv,
        subtitlesEnabled = subtitlesEnabled
    )
    val ui = RemoteSheetUiState(
        activeDock = activeDock, hasPrevious = hasPrevious, prevRemainingSec = prevRemainingSec,
        sleepNowMs = sleepNowMs, pickedSleepMin = pickedSleepMin, lowLatencyLive = lowLatencyLive,
        showTvRemoteButton = googleTv != null
    )
    val actions = RemoteSheetActions(
        onDismiss = onDismiss, onChangeTv = onChangeTv, onOpenTvRemote = { showTvRemote = true },
        onSelectDock = { activeDock = it }, onPickSleepMin = { pickedSleepMin = it },
        onPickLocalSubtitle = pickLocalSubtitle
    )

    RemoteFrame(docked, onDismiss) {
        RemoteSheetBody(dockData = dockData, ui = ui, actions = actions)
    }
    googleTv?.let { tv ->
        if (showTvRemote) AndroidTvRemoteSheet(device = tv, onDismiss = { showTvRemote = false })
    }
}

@Composable
private fun RemoteSheetBody(
    dockData: RemoteDockData,
    ui: RemoteSheetUiState,
    actions: RemoteSheetActions
) {
    val sessionState = dockData.sessionState
    val sliderColors = remoteSliderColors()
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            RemoteDeviceHeader(
                deviceName = sessionState.deviceName,
                onChangeTv = actions.onChangeTv?.takeIf { !sessionState.isScreenMirroring },
                showTvRemoteButton = ui.showTvRemoteButton,
                onOpenTvRemote = actions.onOpenTvRemote,
                onDismiss = actions.onDismiss
            )
            Spacer(modifier = Modifier.height(18.dp))
            RemoteVideoTitleAndQuality(
                videoTitle = sessionState.videoTitle,
                quality = sessionState.quality,
                isScreenMirroring = sessionState.isScreenMirroring,
                hasStreamOptions = !dockData.options.isEmpty,
                isAutoQuality = dockData.choice.maxHeight == null,
                tracksSelected = ui.activeDock == RemoteDockPanel.TRACKS,
                onToggleTracks = { actions.onSelectDock(if (ui.activeDock == RemoteDockPanel.TRACKS) null else RemoteDockPanel.TRACKS) }
            )
            RemoteSessionChips(
                sessionState = sessionState,
                queue = dockData.queue,
                hasPrevious = ui.hasPrevious,
                prevRemainingSec = ui.prevRemainingSec
            )
            Spacer(modifier = Modifier.height(16.dp))
            RemoteTimelineSection(
                sessionState = sessionState,
                hasLiveDvr = dockData.jump.hasLiveDvr,
                lowLatencyLive = ui.lowLatencyLive,
                sliderColors = sliderColors
            )
            Spacer(modifier = Modifier.height(16.dp))
            if (!sessionState.isScreenMirroring) {
                RemoteTransportRow(
                    sessionState = sessionState,
                    jump = dockData.jump,
                    hasPrevious = ui.hasPrevious,
                    hasQueue = dockData.queue.isNotEmpty()
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
            RemoteVolumeBar(
                volume = sessionState.volume,
                isMuted = sessionState.isMuted,
                sliderColors = sliderColors
            )
            Spacer(modifier = Modifier.height(12.dp))
            RemoteDockSection(
                data = dockData,
                activeDock = ui.activeDock,
                sleepNowMs = ui.sleepNowMs,
                pickedSleepMin = ui.pickedSleepMin,
                onSelectDock = actions.onSelectDock,
                onPickSleepMin = actions.onPickSleepMin,
                onPickLocalSubtitle = actions.onPickLocalSubtitle
            )
            Spacer(modifier = Modifier.height(16.dp))
        }
        RemoteStopFooter(onDismiss = actions.onDismiss)
    }
}

@Composable
private fun rememberPreviousVideoRemainingSec(expiresAtMs: Long?): Long {
    var prevNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAtMs) {
        val expiresAt = expiresAtMs ?: return@LaunchedEffect
        prevNowMs = System.currentTimeMillis()
        while (System.currentTimeMillis() < expiresAt) {
            delay(1_000L)
            prevNowMs = System.currentTimeMillis()
        }
    }
    return expiresAtMs?.let { ((it - prevNowMs + 999L) / 1000L).coerceAtLeast(0L) } ?: 0L
}

@Composable
private fun remoteSliderColors(): SliderColors = SliderDefaults.colors(
    thumbColor = MaterialTheme.colorScheme.primary,
    activeTrackColor = MaterialTheme.colorScheme.primary,
    inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    disabledThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledActiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    disabledInactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant
)

@Composable
private fun RemoteDeviceHeader(
    deviceName: String?,
    onChangeTv: (() -> Unit)?,
    showTvRemoteButton: Boolean,
    onOpenTvRemote: () -> Unit,
    onDismiss: () -> Unit
) {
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
                    text = deviceName ?: "TV",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (onChangeTv != null) {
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
            if (showTvRemoteButton) {
                IconButton(onClick = onOpenTvRemote) {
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
}

@Composable
private fun RemoteVideoTitleAndQuality(
    videoTitle: String?,
    quality: Int?,
    isScreenMirroring: Boolean,
    hasStreamOptions: Boolean,
    isAutoQuality: Boolean,
    tracksSelected: Boolean,
    onToggleTracks: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    Text(
        text = videoTitle ?: "Video",
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        color = MaterialTheme.colorScheme.onSurface
    )

    val qualityDesc = buildString {
        quality?.let { q ->
            append("${q}p")
            if (!isScreenMirroring && isAutoQuality) append(" · automática")
        }
    }
    if (!isScreenMirroring && hasStreamOptions) {
        Spacer(modifier = Modifier.height(6.dp))
        Surface(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onToggleTracks()
            },
            shape = CircleShape,
            color = if (tracksSelected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            contentColor = if (tracksSelected) {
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteSessionChips(
    sessionState: CastSessionState,
    queue: List<VideoUrl>,
    hasPrevious: Boolean,
    prevRemainingSec: Long
) {
    val haptics = LocalHapticFeedback.current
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
}

@Composable
private fun RemoteStopFooter(onDismiss: () -> Unit) {
    val haptics = LocalHapticFeedback.current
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

internal fun formatTime(ms: Long): String {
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
