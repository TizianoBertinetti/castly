package com.personal.castly.ui.cast

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.DiscoveredDevice
import com.personal.castly.cast.LanNetwork
import com.personal.castly.cast.LastTv
import com.personal.castly.cast.WebReceiverController
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.VideoPreviewMeta
import com.personal.castly.core.stream.VideoThumbnailFetcher
import com.personal.castly.core.stream.formatPreviewDuration
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

/**
 * Hoja inferior para elegir calidad/audio/subtítulos y seleccionar el Smart TV destino en la LAN.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastDeviceSheet(
    videoUrl: VideoUrl?,
    pageTitle: String?,
    onDeviceSelected: (deviceId: String, choice: StreamChoice) -> Unit,
    onDismiss: () -> Unit,
    title: String = "Enviar al TV",
    detectedVideos: List<VideoUrl> = emptyList(),
    onSelectVideo: ((VideoUrl) -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showVideoSwitcher by remember { mutableStateOf(false) }
    var showWebReceiverSheet by remember { mutableStateOf(false) }
    var remoteForDevice by remember { mutableStateOf<DiscoveredDevice?>(null) }
    val webState by CastManager.webReceiverState.collectAsStateWithLifecycle()
    val connectedWebDevice = remember(webState.connected) { WebReceiverController.activeDevice() }

    // Con el título de la página se reconoce la serie y se recupera lo elegido en el capítulo anterior
    val titledVideo = remember(videoUrl, pageTitle) {
        videoUrl?.titledAs(pageTitle)
    }
    val choiceState = rememberStreamChoiceState(titledVideo)
    val (options, probingOptions) = rememberProbedStreamOptions(videoUrl)
    val videoMeta = rememberVideoPreviewMeta(videoUrl)
    val discovery = rememberTvDiscoveryState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentWindowInsets = { WindowInsets(0) }
    ) {
        CastSheetBody(
            view = CastSheetViewState(
                title = title,
                videoPreview = videoUrl?.let {
                    VideoPreviewState(it, pageTitle, videoMeta, detectedVideos, detectedVideos.size > 1 && onSelectVideo != null)
                },
                titledVideo = titledVideo,
                showVideoSwitcher = showVideoSwitcher,
                options = options,
                probingOptions = probingOptions,
                choiceState = choiceState,
                isSearching = discovery.isSearching,
                searchRound = discovery.searchRound,
                lastLocation = discovery.lastLocation,
                sortedDevices = discovery.sortedDevices,
                connectedWebDevice = connectedWebDevice
            ),
            callbacks = CastSheetCallbacks(
                onRefresh = discovery.onRefresh,
                onRetrySearch = discovery.onRetry,
                onToggleVideoSwitcher = { showVideoSwitcher = !showVideoSwitcher },
                onSelectCandidate = { candidate ->
                    if (candidate.url != videoUrl?.url) choiceState.resetFor(candidate.titledAs(pageTitle))
                    onSelectVideo?.invoke(candidate)
                    showVideoSwitcher = false
                },
                onDeviceSelected = { device ->
                    onDeviceSelected(device.id, choiceState.resolveChoiceFor(device, titledVideo))
                },
                onDisconnectWeb = { scope.launch(Dispatchers.IO) { CastManager.disconnectWebReceiver() } },
                onOpenRemote = { remoteForDevice = it },
                onOpenWebReceiver = { showWebReceiverSheet = true }
            )
        )
    }

    remoteForDevice?.let { tv ->
        AndroidTvRemoteSheet(device = tv, onDismiss = { remoteForDevice = null })
    }
    if (showWebReceiverSheet) {
        WebReceiverSheet(
            onDismiss = { showWebReceiverSheet = false },
            onConnected = { webDevice ->
                onDeviceSelected(webDevice.id, choiceState.resolveChoiceFor(webDevice, titledVideo))
            }
        )
    }
}

private fun VideoUrl.titledAs(pageTitle: String?): VideoUrl =
    copy(title = pageTitle?.takeIf(String::isNotBlank) ?: title)

private data class TvDiscoveryState(
    val sortedDevices: List<DiscoveredDevice>,
    val isSearching: Boolean,
    val searchRound: Int,
    val lastLocation: String?,
    val onRefresh: () -> Unit,
    val onRetry: () -> Unit
)

@Composable
private fun rememberTvDiscoveryState(): TvDiscoveryState {
    var devices by remember { mutableStateOf<List<DiscoveredDevice>>(emptyList()) }
    var isSearching by remember { mutableStateOf(true) }
    var searchRound by remember { mutableIntStateOf(0) }
    // La TV de este uso de la app (vence a los 30 min o al cerrarla) primero: es la que casi siempre se elige
    val lastLocation = remember { LastTv.current()?.location }
    val sortedDevices = remember(devices) {
        devices.sortedByDescending { it.locationUrl == lastLocation }
    }
    LaunchedEffect(searchRound) {
        isSearching = true
        withContext(Dispatchers.IO) { CastManager.pruneWebReceiverIfExpired() }
        CastManager.startDiscovery { found, searching ->
            devices = found
            isSearching = searching
        }
    }
    return TvDiscoveryState(
        sortedDevices = sortedDevices,
        isSearching = isSearching,
        searchRound = searchRound,
        lastLocation = lastLocation,
        onRefresh = { if (!isSearching) searchRound++ },
        onRetry = { searchRound++ }
    )
}

private class StreamChoiceState(
    initialChoice: StreamChoice,
    val subtitlesDefault: Boolean,
    val pickLocalSubtitle: () -> Unit
) {
    var choice by mutableStateOf(initialChoice)
    var qualityTouched by mutableStateOf(false)
    var audioTouched by mutableStateOf(false)
    var subtitlesTouched by mutableStateOf(false)
    var conversionTouched by mutableStateOf(false)

    fun onLocalSubtitlePicked(uri: String, label: String) {
        choice = choice.copy(subtitles = true, subtitleUrl = uri, subtitleLabel = label, subtitleOffsetMs = 0L)
        subtitlesTouched = true
    }

    fun applyChange(next: StreamChoice, lastLocation: String?) {
        if (next.maxHeight != choice.maxHeight ||
            (next == choice && next.maxHeight == null && lastLocation != null)
        ) {
            qualityTouched = true
        }
        if (next.audioKey != choice.audioKey) audioTouched = true
        if (next.conversion != choice.conversion) conversionTouched = true
        if (next.subtitles != choice.subtitles ||
            next.subtitleUrl != choice.subtitleUrl ||
            next.subtitleLabel != choice.subtitleLabel ||
            next.subtitleOffsetMs != choice.subtitleOffsetMs
        ) {
            subtitlesTouched = true
        }
        choice = next
    }

    fun resetFor(titledVideo: VideoUrl?) {
        choice = CastManager.savedChoiceForLastTv(titledVideo)
        qualityTouched = false
        audioTouched = false
        subtitlesTouched = false
        conversionTouched = false
    }

    fun resolveChoiceFor(device: DiscoveredDevice, titledVideo: VideoUrl?): StreamChoice {
        val saved = CastManager.savedChoiceFor(device, titledVideo)
        val effective = StreamChoice(
            maxHeight = if (qualityTouched) choice.maxHeight else saved.maxHeight,
            audioKey = if (audioTouched) choice.audioKey else saved.audioKey,
            subtitles = if (subtitlesTouched) choice.subtitles else saved.subtitles,
            subtitleUrl = if (subtitlesTouched) choice.subtitleUrl else saved.subtitleUrl,
            subtitleLabel = if (subtitlesTouched) choice.subtitleLabel else saved.subtitleLabel,
            subtitleOffsetMs = if (subtitlesTouched) choice.subtitleOffsetMs else saved.subtitleOffsetMs,
            conversion = if (conversionTouched && CastManager.canConvertFor(device.locationUrl)) choice.conversion else saved.conversion
        )
        if (qualityTouched || audioTouched || subtitlesTouched || conversionTouched) {
            CastManager.rememberChoice(device, titledVideo, effective)
        }
        return effective
    }
}

@Composable
private fun rememberStreamChoiceState(titledVideo: VideoUrl?): StreamChoiceState {
    // Banderas independientes: evitan sobrescribir preferencias guardadas de otro TV al abrir la hoja
    val subtitlesDefault = remember { AppSettings.subtitlesEnabled.value }
    var stateRef by remember { mutableStateOf<StreamChoiceState?>(null) }
    val pickLocalSubtitle = rememberLocalSubtitlePicker { uri, label ->
        stateRef?.onLocalSubtitlePicked(uri, label)
    }
    return remember {
        StreamChoiceState(
            initialChoice = CastManager.savedChoiceForLastTv(titledVideo),
            subtitlesDefault = subtitlesDefault,
            pickLocalSubtitle = pickLocalSubtitle
        ).also { stateRef = it }
    }
}

@Composable
private fun rememberProbedStreamOptions(videoUrl: VideoUrl?): Pair<StreamOptions, Boolean> {
    var options by remember { mutableStateOf(StreamOptions()) }
    var probingOptions by remember { mutableStateOf(false) }

    LaunchedEffect(videoUrl?.url, videoUrl?.pageUrl, videoUrl?.split, videoUrl?.subtitles) {
        options = StreamOptions()
        if (videoUrl != null) {
            probingOptions = true
            try {
                options = withContext(Dispatchers.IO) { CastManager.probeOptionsForSheet(videoUrl) }
            } finally {
                probingOptions = false
            }
        } else {
            probingOptions = false
        }
    }
    return options to probingOptions
}

@Composable
private fun rememberVideoPreviewMeta(videoUrl: VideoUrl?): VideoPreviewMeta? {
    val context = LocalContext.current
    var videoMeta by remember(videoUrl?.url) {
        mutableStateOf(videoUrl?.url?.let { VideoThumbnailFetcher.peek(it) })
    }
    LaunchedEffect(videoUrl?.url) {
        if (videoUrl != null && videoMeta == null) {
            val headers = withContext(Dispatchers.IO) { CastManager.upstreamHeadersForPreview(videoUrl) }
            videoMeta = VideoThumbnailFetcher.load(context, videoUrl, headers)
        }
    }
    return videoMeta
}

private data class CastSheetViewState(
    val title: String,
    val videoPreview: VideoPreviewState?,
    val titledVideo: VideoUrl?,
    val showVideoSwitcher: Boolean,
    val options: StreamOptions,
    val probingOptions: Boolean,
    val choiceState: StreamChoiceState,
    val isSearching: Boolean,
    val searchRound: Int,
    val lastLocation: String?,
    val sortedDevices: List<DiscoveredDevice>,
    val connectedWebDevice: DiscoveredDevice?
)

private data class CastSheetCallbacks(
    val onRefresh: () -> Unit,
    val onRetrySearch: () -> Unit,
    val onToggleVideoSwitcher: () -> Unit,
    val onSelectCandidate: (VideoUrl) -> Unit,
    val onDeviceSelected: (DiscoveredDevice) -> Unit,
    val onDisconnectWeb: () -> Unit,
    val onOpenRemote: (DiscoveredDevice) -> Unit,
    val onOpenWebReceiver: () -> Unit
)

@Composable
private fun CastSheetBody(
    view: CastSheetViewState,
    callbacks: CastSheetCallbacks
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CastSheetHeader(
            title = view.title,
            isSearching = view.isSearching,
            onRefresh = callbacks.onRefresh
        )

        if (view.videoPreview != null) {
            VideoPreviewCard(
                preview = view.videoPreview,
                showVideoSwitcher = view.showVideoSwitcher,
                onToggleVideoSwitcher = callbacks.onToggleVideoSwitcher,
                onSelectCandidate = callbacks.onSelectCandidate
            )
            PlaybackOptionsCard(
                state = PlaybackOptionsState(
                    options = view.options,
                    probing = view.probingOptions,
                    choice = view.choiceState.choice,
                    subtitlesDefault = view.choiceState.subtitlesDefault,
                    canResetAutoQuality = view.lastLocation != null,
                    videoTitle = view.titledVideo?.title.orEmpty(),
                    canConvert = view.lastLocation == null ||
                        CastManager.canConvertFor(view.lastLocation) ||
                        view.sortedDevices.any { CastManager.canConvertFor(it.locationUrl) }
                ),
                onChange = { next -> view.choiceState.applyChange(next, view.lastLocation) },
                onPickLocalSubtitle = view.choiceState.pickLocalSubtitle
            )
        }

        val totalDestinations = view.sortedDevices.size + if (view.connectedWebDevice != null) 1 else 0
        DestinationsSectionHeader(totalDestinations = totalDestinations)

        if (view.connectedWebDevice != null) {
            val savedWeb = remember(view.connectedWebDevice.locationUrl, view.titledVideo) {
                CastManager.savedChoiceFor(view.connectedWebDevice, view.titledVideo)
            }
            ConnectedWebCard(
                device = view.connectedWebDevice,
                savedQuality = if (view.choiceState.qualityTouched) null else savedWeb.maxHeight,
                onClick = { callbacks.onDeviceSelected(view.connectedWebDevice) },
                onDisconnect = callbacks.onDisconnectWeb
            )
        }

        when {
            view.isSearching && view.sortedDevices.isEmpty() -> {
                SearchingTvSkeletons(showSecondCard = view.connectedWebDevice == null)
            }
            !view.isSearching && view.sortedDevices.isEmpty() && view.connectedWebDevice == null -> {
                NoTvFoundCard(searchRound = view.searchRound, onRetry = callbacks.onRetrySearch)
            }
            view.sortedDevices.isNotEmpty() -> {
                DiscoveredDevicesList(
                    devices = view.sortedDevices,
                    lastLocation = view.lastLocation,
                    titledVideo = view.titledVideo,
                    qualityTouched = view.choiceState.qualityTouched,
                    onSelectDevice = callbacks.onDeviceSelected,
                    onOpenRemote = callbacks.onOpenRemote
                )
            }
        }

        OpenWebReceiverCard(
            hasConnected = view.connectedWebDevice != null,
            onClick = callbacks.onOpenWebReceiver
        )
    }
}

@Composable
private fun CastSheetHeader(
    title: String,
    isSearching: Boolean,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )

        OutlinedButton(
            onClick = onRefresh,
            enabled = !isSearching,
            shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            modifier = Modifier.defaultMinSize(minHeight = 36.dp)
        ) {
            if (isSearching) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(6.dp))
                Text("Buscando", style = MaterialTheme.typography.labelLarge)
            } else {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Buscar", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

private data class VideoPreviewState(
    val videoUrl: VideoUrl,
    val pageTitle: String?,
    val videoMeta: VideoPreviewMeta?,
    val detectedVideos: List<VideoUrl>,
    val canSwitchVideo: Boolean
)

@Composable
private fun VideoPreviewCard(
    preview: VideoPreviewState,
    showVideoSwitcher: Boolean,
    onToggleVideoSwitcher: () -> Unit,
    onSelectCandidate: (VideoUrl) -> Unit
) {
    val videoUrl = preview.videoUrl
    val isLive = preview.videoMeta?.isLive == true || videoUrl.type == StreamType.WEBSOCKET
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MiniThumb(
                    bitmap = preview.videoMeta?.thumbnail,
                    isLive = isLive,
                    modifier = Modifier.size(width = 76.dp, height = 44.dp)
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        // En un sitio con resolver el título de la pestaña puede ser todavía el del video anterior
                        text = videoUrl.title?.takeIf { PageVideoResolver.siteOf(videoUrl.pageUrl) != null }
                            ?: preview.pageTitle?.trim()?.takeIf { it.isNotEmpty() }
                            ?: videoUrl.title?.trim()?.takeIf { it.isNotEmpty() }
                            ?: "Video listo para enviar",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    VideoPreviewMetaRow(
                        subtitle = videoSubtitle(videoUrl, isLive),
                        durationLabel = formatPreviewDuration(preview.videoMeta?.durationMs ?: 0L)
                    )
                }

                if (preview.canSwitchVideo) {
                    val currentIndex = preview.detectedVideos
                        .indexOfFirst { it.url == videoUrl.url }
                        .takeIf { it >= 0 } ?: 0
                    VideoSwitcherChip(
                        currentIndex = currentIndex,
                        totalCount = preview.detectedVideos.size,
                        expanded = showVideoSwitcher,
                        onClick = onToggleVideoSwitcher
                    )
                }
            }

            DetectedVideosDropdown(
                visible = showVideoSwitcher && preview.canSwitchVideo,
                detectedVideos = preview.detectedVideos,
                currentUrl = videoUrl.url,
                onSelectCandidate = onSelectCandidate
            )
        }
    }
}

@Composable
private fun VideoPreviewMetaRow(subtitle: String, durationLabel: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (durationLabel.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest
            ) {
                Text(
                    text = durationLabel,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }
    }
}

@Composable
private fun VideoSwitcherChip(
    currentIndex: Int,
    totalCount: Int,
    expanded: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(
                role = Role.Button,
                onClickLabel = "Cambiar video detectado",
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "Cambiar (${currentIndex + 1}/$totalCount)",
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun DetectedVideosDropdown(
    visible: Boolean,
    detectedVideos: List<VideoUrl>,
    currentUrl: String,
    onSelectCandidate: (VideoUrl) -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HorizontalDivider(
                color = Castly.colors.divider,
                modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
            )
            detectedVideos.forEachIndexed { idx, candidate ->
                InlineVideoCandidateRow(
                    candidate = candidate,
                    index = idx,
                    selected = candidate.url == currentUrl,
                    onClick = { onSelectCandidate(candidate) }
                )
            }
        }
    }
}

private data class PlaybackOptionsState(
    val options: StreamOptions,
    val probing: Boolean,
    val choice: StreamChoice,
    val subtitlesDefault: Boolean,
    val canResetAutoQuality: Boolean,
    val videoTitle: String,
    val canConvert: Boolean
)

@Composable
private fun PlaybackOptionsCard(
    state: PlaybackOptionsState,
    onChange: (StreamChoice) -> Unit,
    onPickLocalSubtitle: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Opciones de reproducción",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (state.probing && state.options.isEmpty) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Cargando calidad y audio…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            StreamChoicePicker(
                options = state.options,
                choice = state.choice,
                subtitlesDefault = state.subtitlesDefault,
                onChange = onChange,
                canResetAutoQuality = state.canResetAutoQuality,
                onPickLocalSubtitle = onPickLocalSubtitle,
                videoTitle = state.videoTitle,
                canConvert = state.canConvert
            )
        }
    }
}

@Composable
private fun DestinationsSectionHeader(totalDestinations: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "Televisores y pantallas",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (totalDestinations > 0) {
            Text(
                text = if (totalDestinations == 1) "1 disponible" else "$totalDestinations disponibles",
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SearchingTvSkeletons(showSecondCard: Boolean) {
    val context = LocalContext.current
    val animationsDisabled = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        }.getOrDefault(false)
    }
    val skeletonAlpha = if (animationsDisabled) {
        0.6f
    } else {
        val transition = rememberInfiniteTransition(label = "tv_skeleton")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 0.8f,
            animationSpec = infiniteRepeatable(
                animation = tween(750),
                repeatMode = RepeatMode.Reverse
            ),
            label = "tv_skeleton_alpha"
        ).value
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TvSkeletonCard(alpha = skeletonAlpha)
        if (showSecondCard) TvSkeletonCard(alpha = skeletonAlpha)
    }
}

@Composable
private fun NoTvFoundCard(searchRound: Int, onRetry: () -> Unit) {
    val advice = remember(searchRound) {
        NoTvHelp.advise(
            LanNetwork.status(),
            AppSettings.knownTvLocations().mapNotNull { runCatching { URI(it).host }.getOrNull() }
        )
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.WifiOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = advice.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            advice.tips.forEach { tip ->
                Text(
                    text = "• $tip",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Volver a buscar")
            }
        }
    }
}

@Composable
private fun DiscoveredDevicesList(
    devices: List<DiscoveredDevice>,
    lastLocation: String?,
    titledVideo: VideoUrl?,
    qualityTouched: Boolean,
    onSelectDevice: (DiscoveredDevice) -> Unit,
    onOpenRemote: (DiscoveredDevice) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        devices.forEach { device ->
            val saved = remember(device.locationUrl, titledVideo) {
                CastManager.savedChoiceFor(device, titledVideo)
            }
            DeviceCard(
                device = device,
                lastUsed = device.locationUrl == lastLocation,
                savedQuality = if (qualityTouched) null else saved.maxHeight,
                onClick = { onSelectDevice(device) },
                onRemote = if (device.androidTvRemote) {
                    { onOpenRemote(device) }
                } else {
                    null
                }
            )
        }
    }
}
