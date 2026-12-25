package com.personal.castly.ui.cast

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.CastSessionState
import com.personal.castly.cast.PhoneAudioState
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.WebReceiverDisplayPrefs
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular

internal enum class RemoteDockPanel {
    JUMPS,
    TRACKS,
    PHONE_AUDIO,
    WEB,
    TIMER,
    QUEUE
}

internal data class RemoteDockData(
    val sessionState: CastSessionState,
    val jump: JumpCapabilities,
    val options: StreamOptions,
    val choice: StreamChoice,
    val queue: List<VideoUrl>,
    val webDisplay: WebReceiverDisplayPrefs,
    val phoneAudio: PhoneAudioState,
    val volumeKeysControlTv: Boolean,
    val subtitlesEnabled: Boolean
)

@Composable
internal fun RemoteDockSection(
    data: RemoteDockData,
    activeDock: RemoteDockPanel?,
    sleepNowMs: Long,
    pickedSleepMin: Int?,
    onSelectDock: (RemoteDockPanel?) -> Unit,
    onPickSleepMin: (Int?) -> Unit,
    onPickLocalSubtitle: () -> Unit
) {
    val sessionState = data.sessionState
    val canShowTracks = !sessionState.isScreenMirroring && (!data.options.isEmpty || data.choice.subtitleUrl != null || sessionState.canSeek ||
        (!sessionState.isWebReceiver && CastManager.canConvertForCurrentTv()))
    val canShowPhoneAudio = !sessionState.isScreenMirroring
    val effectiveDock = when {
        activeDock == RemoteDockPanel.JUMPS && !data.jump.canJump -> null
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

    RemoteDockBar(
        data = data,
        effectiveDock = effectiveDock,
        canShowTracks = canShowTracks,
        canShowPhoneAudio = canShowPhoneAudio,
        timerBadge = timerBadge,
        onSelectDock = onSelectDock
    )

    RemoteDockPanelContainer(
        data = data,
        effectiveDock = effectiveDock,
        pickedSleepMin = pickedSleepMin,
        onPickSleepMin = onPickSleepMin,
        onPickLocalSubtitle = onPickLocalSubtitle
    )
}

@Composable
private fun RemoteDockBar(
    data: RemoteDockData,
    effectiveDock: RemoteDockPanel?,
    canShowTracks: Boolean,
    canShowPhoneAudio: Boolean,
    timerBadge: String,
    onSelectDock: (RemoteDockPanel?) -> Unit
) {
    val sessionState = data.sessionState
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (data.jump.canJump) {
            DockButton(
                icon = Icons.Default.Forward10,
                label = "Saltos",
                selected = effectiveDock == RemoteDockPanel.JUMPS,
                onClick = { onSelectDock(if (effectiveDock == RemoteDockPanel.JUMPS) null else RemoteDockPanel.JUMPS) },
                modifier = Modifier.weight(1f)
            )
        }
        if (canShowTracks) {
            val tracksLabel = when {
                data.options.heights.size > 1 -> "Calidad"
                data.options.audios.size > 1 -> "Audio"
                else -> "Pistas"
            }
            DockButton(
                icon = Icons.Default.Tune,
                label = tracksLabel,
                selected = effectiveDock == RemoteDockPanel.TRACKS,
                onClick = { onSelectDock(if (effectiveDock == RemoteDockPanel.TRACKS) null else RemoteDockPanel.TRACKS) },
                modifier = Modifier.weight(1f)
            )
        }
        if (canShowPhoneAudio) {
            DockButton(
                icon = if (data.phoneAudio.isBluetoothConnected) Icons.Default.BluetoothAudio else Icons.Default.Headphones,
                label = if (data.phoneAudio.isBluetoothConnected) "Bluetooth" else "Audio",
                selected = effectiveDock == RemoteDockPanel.PHONE_AUDIO || data.phoneAudio.enabled,
                onClick = { onSelectDock(if (effectiveDock == RemoteDockPanel.PHONE_AUDIO) null else RemoteDockPanel.PHONE_AUDIO) },
                modifier = Modifier.weight(1f)
            )
        }
        if (sessionState.isWebReceiver) {
            DockButton(
                icon = Icons.Default.AspectRatio,
                label = "Pantalla",
                selected = effectiveDock == RemoteDockPanel.WEB,
                onClick = { onSelectDock(if (effectiveDock == RemoteDockPanel.WEB) null else RemoteDockPanel.WEB) },
                modifier = Modifier.weight(1f)
            )
        }
        DockButton(
            icon = Icons.Default.Timer,
            label = timerBadge,
            selected = effectiveDock == RemoteDockPanel.TIMER || sessionState.sleepTimerEndMs != null || sessionState.sleepAfterCurrent,
            onClick = { onSelectDock(if (effectiveDock == RemoteDockPanel.TIMER) null else RemoteDockPanel.TIMER) },
            modifier = Modifier.weight(1f)
        )
        if (!sessionState.isScreenMirroring) {
            DockButton(
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                label = "Cola (${data.queue.size})",
                selected = effectiveDock == RemoteDockPanel.QUEUE,
                onClick = { onSelectDock(if (effectiveDock == RemoteDockPanel.QUEUE) null else RemoteDockPanel.QUEUE) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun RemoteDockPanelContainer(
    data: RemoteDockData,
    effectiveDock: RemoteDockPanel?,
    pickedSleepMin: Int?,
    onPickSleepMin: (Int?) -> Unit,
    onPickLocalSubtitle: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val sessionState = data.sessionState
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
                    RemoteDockPanel.JUMPS -> JumpsDockPanel(
                        sessionState = sessionState,
                        jump = data.jump
                    )
                    RemoteDockPanel.TRACKS -> {
                        val highestQuality = data.options.heights.maxOrNull()
                        val canResetAutoQuality = data.choice.maxHeight == null && highestQuality != null &&
                            sessionState.quality != null && sessionState.quality < highestQuality
                        StreamChoicePicker(
                            options = data.options,
                            choice = data.choice,
                            subtitlesDefault = data.subtitlesEnabled,
                            onChange = { CastManager.changeChoice(it) },
                            canResetAutoQuality = canResetAutoQuality,
                            onPickLocalSubtitle = onPickLocalSubtitle,
                            videoTitle = sessionState.videoTitle.orEmpty(),
                            canConvert = !sessionState.isWebReceiver && CastManager.canConvertForCurrentTv()
                        )
                    }
                    RemoteDockPanel.PHONE_AUDIO -> PhoneAudioPanel(
                        state = data.phoneAudio,
                        canSeek = sessionState.canSeek,
                        volumeKeysControlTv = data.volumeKeysControlTv,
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
                    RemoteDockPanel.TIMER -> SleepTimerDockPanel(
                        sessionState = sessionState,
                        pickedSleepMin = pickedSleepMin,
                        onPickSleepMin = onPickSleepMin
                    )
                    RemoteDockPanel.WEB -> WebDockControls(
                        canSeek = sessionState.canSeek,
                        isScreenMirroring = sessionState.isScreenMirroring,
                        display = data.webDisplay
                    )
                    RemoteDockPanel.QUEUE -> QueueDockPanel(queue = data.queue)
                    null -> Unit
                }
            }
        }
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
