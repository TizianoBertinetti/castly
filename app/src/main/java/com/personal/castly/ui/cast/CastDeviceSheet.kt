package com.personal.castly.ui.cast

import android.graphics.Bitmap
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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.personal.castly.cast.CastManager
import com.personal.castly.cast.ChromecastController
import com.personal.castly.cast.DiscoveredDevice
import com.personal.castly.cast.LanNetwork
import com.personal.castly.cast.LastTv
import com.personal.castly.cast.WebReceiverController
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.VideoThumbnailFetcher
import com.personal.castly.core.stream.formatPreviewDuration
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.ui.browser.streamBadgeLabel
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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var devices by remember { mutableStateOf<List<DiscoveredDevice>>(emptyList()) }
    var isSearching by remember { mutableStateOf(true) }
    var searchRound by remember { mutableIntStateOf(0) }
    var showVideoSwitcher by remember { mutableStateOf(false) }
    var showWebReceiverSheet by remember { mutableStateOf(false) }
    var remoteForDevice by remember { mutableStateOf<DiscoveredDevice?>(null) }
    val webState by CastManager.webReceiverState.collectAsStateWithLifecycle()
    val connectedWebDevice = remember(webState.connected) { WebReceiverController.activeDevice() }

    // Banderas independientes: evitan sobrescribir preferencias guardadas de otro TV al abrir la hoja
    var options by remember { mutableStateOf(StreamOptions()) }
    var probingOptions by remember { mutableStateOf(false) }
    // Con el título de la página se reconoce la serie y se recupera lo elegido en el capítulo anterior
    val titledVideo = remember(videoUrl, pageTitle) {
        videoUrl?.let { it.copy(title = pageTitle?.takeIf(String::isNotBlank) ?: it.title) }
    }
    var choice by remember { mutableStateOf(CastManager.savedChoiceForLastTv(titledVideo)) }
    var qualityTouched by remember { mutableStateOf(false) }
    var audioTouched by remember { mutableStateOf(false) }
    var subtitlesTouched by remember { mutableStateOf(false) }
    var conversionTouched by remember { mutableStateOf(false) }
    val subtitlesDefault = remember { AppSettings.subtitlesEnabled.value }
    val pickLocalSubtitle = rememberLocalSubtitlePicker { uri, label ->
        choice = choice.copy(subtitles = true, subtitleUrl = uri, subtitleLabel = label, subtitleOffsetMs = 0L)
        subtitlesTouched = true
    }

    fun resolveChoiceFor(device: DiscoveredDevice): StreamChoice {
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
        if (qualityTouched || audioTouched || subtitlesTouched || conversionTouched) CastManager.rememberChoice(device, titledVideo, effective)
        return effective
    }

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

    var videoMeta by remember(videoUrl?.url) {
        mutableStateOf(videoUrl?.url?.let { VideoThumbnailFetcher.peek(it) })
    }
    LaunchedEffect(videoUrl?.url) {
        if (videoUrl != null && videoMeta == null) {
            val headers = withContext(Dispatchers.IO) { CastManager.upstreamHeadersForPreview(videoUrl) }
            videoMeta = VideoThumbnailFetcher.load(context, videoUrl, headers)
        }
    }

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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentWindowInsets = { WindowInsets(0) }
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
                    onClick = { if (!isSearching) searchRound++ },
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

            if (videoUrl != null) {
                val isLive = videoMeta?.isLive == true || videoUrl.type == StreamType.WEBSOCKET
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
                                bitmap = videoMeta?.thumbnail,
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
                                        ?: pageTitle?.trim()?.takeIf { it.isNotEmpty() }
                                        ?: videoUrl.title?.trim()?.takeIf { it.isNotEmpty() }
                                        ?: "Video listo para enviar",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = videoSubtitle(videoUrl, isLive),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    val durationLabel = formatPreviewDuration(videoMeta?.durationMs ?: 0L)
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

                            if (detectedVideos.size > 1 && onSelectVideo != null) {
                                val currentIndex = detectedVideos
                                    .indexOfFirst { it.url == videoUrl.url }
                                    .takeIf { it >= 0 } ?: 0
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = "Cambiar video detectado",
                                            onClick = { showVideoSwitcher = !showVideoSwitcher }
                                        )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = "Cambiar (${currentIndex + 1}/${detectedVideos.size})",
                                            style = MaterialTheme.typography.labelMedium.tabular(),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                        Icon(
                                            imageVector = if (showVideoSwitcher) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = showVideoSwitcher && detectedVideos.size > 1 && onSelectVideo != null,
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
                                    val selected = candidate.url == videoUrl.url
                                    InlineVideoCandidateRow(
                                        candidate = candidate,
                                        index = idx,
                                        selected = selected,
                                        onClick = {
                                            if (!selected) {
                                                choice = CastManager.savedChoiceForLastTv(titledVideo)
                                                qualityTouched = false
                                                audioTouched = false
                                                subtitlesTouched = false
                                                conversionTouched = false
                                            }
                                            onSelectVideo?.invoke(candidate)
                                            showVideoSwitcher = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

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
                            if (probingOptions && options.isEmpty) {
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
                            options = options,
                            choice = choice,
                            subtitlesDefault = subtitlesDefault,
                            onChange = { next ->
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
                            },
                            canResetAutoQuality = lastLocation != null,
                            onPickLocalSubtitle = pickLocalSubtitle,
                            videoTitle = titledVideo?.title.orEmpty(),
                            canConvert = lastLocation == null || CastManager.canConvertFor(lastLocation) ||
                                sortedDevices.any { CastManager.canConvertFor(it.locationUrl) }
                        )
                    }
                }
            }

            val totalDestinations = sortedDevices.size + if (connectedWebDevice != null) 1 else 0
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

            if (connectedWebDevice != null) {
                val savedWeb = remember(connectedWebDevice.locationUrl) { CastManager.savedChoiceFor(connectedWebDevice, titledVideo) }
                ConnectedWebCard(
                    device = connectedWebDevice,
                    savedQuality = if (qualityTouched) null else savedWeb.maxHeight,
                    onClick = { onDeviceSelected(connectedWebDevice.id, resolveChoiceFor(connectedWebDevice)) },
                    onDisconnect = {
                        scope.launch(Dispatchers.IO) { CastManager.disconnectWebReceiver() }
                    }
                )
            }

            when {
                isSearching && sortedDevices.isEmpty() -> {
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
                        if (connectedWebDevice == null) TvSkeletonCard(alpha = skeletonAlpha)
                    }
                }

                !isSearching && sortedDevices.isEmpty() && connectedWebDevice == null -> {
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
                                onClick = { searchRound++ },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Volver a buscar")
                            }
                        }
                    }
                }

                sortedDevices.isNotEmpty() -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        sortedDevices.forEach { device ->
                            val saved = remember(device.locationUrl, titledVideo) { CastManager.savedChoiceFor(device, titledVideo) }
                            DeviceCard(
                                device = device,
                                lastUsed = device.locationUrl == lastLocation,
                                savedQuality = if (qualityTouched) null else saved.maxHeight,
                                onClick = { onDeviceSelected(device.id, resolveChoiceFor(device)) },
                                onRemote = if (device.androidTvRemote) {
                                    { remoteForDevice = device }
                                } else {
                                    null
                                }
                            )
                        }
                    }
                }
            }

            OpenWebReceiverCard(
                hasConnected = connectedWebDevice != null,
                onClick = { showWebReceiverSheet = true }
            )
        }
    }

    remoteForDevice?.let { tv ->
        AndroidTvRemoteSheet(device = tv, onDismiss = { remoteForDevice = null })
    }

    if (showWebReceiverSheet) {
        WebReceiverSheet(
            onDismiss = { showWebReceiverSheet = false },
            onConnected = { webDevice ->
                onDeviceSelected(webDevice.id, resolveChoiceFor(webDevice))
            }
        )
    }
}

@Composable
private fun InlineVideoCandidateRow(
    candidate: VideoUrl,
    index: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var meta by remember(candidate.url) { mutableStateOf(VideoThumbnailFetcher.peek(candidate.url)) }
    LaunchedEffect(candidate.url) {
        if (meta == null) {
            val headers = withContext(Dispatchers.IO) { CastManager.upstreamHeadersForPreview(candidate) }
            meta = VideoThumbnailFetcher.load(context, candidate, headers)
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else Castly.colors.divider
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MiniThumb(
                bitmap = meta?.thumbnail,
                isLive = meta?.isLive == true || candidate.type == StreamType.WEBSOCKET,
                modifier = Modifier.size(width = 56.dp, height = 32.dp)
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "#${index + 1} · ${streamBadgeLabel(candidate.type)}",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = candidate.title?.trim()?.takeIf { it.isNotEmpty() } ?: candidate.displayUrl,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (selected) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = "Seleccionado",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun MiniThumb(
    bitmap: Bitmap?,
    isLive: Boolean,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF131720)),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = if (isLive) Icons.Filled.LiveTv else Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun DeviceCard(
    device: DiscoveredDevice,
    lastUsed: Boolean,
    savedQuality: Int?,
    onClick: () -> Unit,
    onRemote: (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 68.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "Enviar a ${device.friendlyName}",
                onClick = onClick
            ),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (lastUsed) 1.5.dp else 1.dp,
            color = if (lastUsed) MaterialTheme.colorScheme.primary else Castly.colors.divider
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val isCast = ChromecastController.isChromecast(device)
            Surface(
                modifier = Modifier.size(44.dp),
                shape = RoundedCornerShape(12.dp),
                color = if (lastUsed) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isCast) Icons.Filled.Cast else Icons.Filled.Tv,
                        contentDescription = null,
                        tint = if (lastUsed) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = device.friendlyName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isCast) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                text = ChromecastController.kindLabel(device),
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (lastUsed) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "Último usado",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val subtitle = listOfNotNull(
                        device.manufacturer.takeIf { it.isNotBlank() },
                        device.modelName.takeIf { it.isNotBlank() } ?: device.address.takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                    if (subtitle.isNotEmpty()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                    if (savedQuality != null) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Text(
                                text = "${savedQuality}p",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp).tabular(),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
            }

            if (onRemote != null) {
                IconButton(onClick = onRemote) {
                    Icon(
                        imageVector = Icons.Filled.SettingsRemote,
                        contentDescription = "Control remoto de ${device.friendlyName}",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TvSkeletonCard(alpha: Float) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(alpha),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .height(14.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.35f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                )
            }
        }
    }
}

@Composable
private fun ConnectedWebCard(
    device: DiscoveredDevice,
    savedQuality: Int?,
    onClick: () -> Unit,
    onDisconnect: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 68.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "Enviar a ${device.friendlyName}",
                onClick = onClick
            ),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(44.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Language,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = device.friendlyName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = "Conectado",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Navegador web · ${device.address}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (savedQuality != null) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest
                        ) {
                            Text(
                                text = "${savedQuality}p",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp).tabular(),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
            }

            IconButton(onClick = onDisconnect) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Desconectar navegador",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun OpenWebReceiverCard(
    hasConnected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "Abrir en navegador con QR",
                onClick = onClick
            ),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                modifier = Modifier.size(42.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.QrCode2,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (hasConnected) "Vincular otro navegador (QR)" else "Abrir en navegador (QR / TV / PC)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Escaneá el QR o entrá por IP en otro Smart TV, PC o tablet",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun videoSubtitle(videoUrl: VideoUrl, isLive: Boolean): String {
    val kind = if (isLive) "Video en vivo" else "Video"
    val domain = (videoUrl.pageUrl ?: videoUrl.url).let {
        runCatching { URI(it).host }.getOrNull()
    }?.removePrefix("www.")?.removePrefix("m.")
    return listOfNotNull(domain, kind).joinToString(" · ").ifEmpty { kind }
}
