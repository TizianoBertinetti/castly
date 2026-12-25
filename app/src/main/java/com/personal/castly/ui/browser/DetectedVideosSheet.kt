package com.personal.castly.ui.browser

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistAddCheck
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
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
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.InlinePlaylists
import com.personal.castly.core.stream.VideoThumbnailFetcher
import com.personal.castly.core.stream.formatPreviewDuration
import com.personal.castly.data.history.CastQueue
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DetectedVideoCardState(
    val video: VideoUrl,
    val index: Int,
    val isSelected: Boolean,
    val isPreviewing: Boolean,
    val inQueue: Boolean,
    val isProbing: Boolean,
    val probeSummary: String?
)

private data class DetectedVideoCardActions(
    val onTogglePreview: () -> Unit,
    val onSelectAndAct: () -> Unit,
    val onAddToQueue: () -> Unit,
    val onProbe: (() -> Unit)?,
    val onOpenExternal: (() -> Unit)?,
    val onCopyUrl: (() -> Unit)?,
    val onRemove: (() -> Unit)?
)

/**
 * Hoja modal que muestra todos los videos capturados en la pestaña activa con miniaturas 16:9,
 * preview inline opcional con Media3 y acciones rápidas visibles.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetectedVideosSheet(
    videos: List<VideoUrl>,
    selectedUrl: String?,
    onSelectAndAct: (VideoUrl) -> Unit,
    onDismiss: () -> Unit,
    onAddToQueue: (VideoUrl) -> Unit,
    onOpenExternal: ((VideoUrl) -> Unit)? = null,
    onCopyUrl: ((VideoUrl) -> Unit)? = null,
    onProbeVideo: (suspend (VideoUrl) -> String)? = null,
    onRemoveVideo: ((VideoUrl) -> Unit)? = null,
    onClearAll: (() -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val queue by CastQueue.items.collectAsStateWithLifecycle()
    // No se reinicia al sumarse nuevos streams para no cortar un preview en curso.
    var previewingUrl by remember { mutableStateOf<String?>(null) }
    var probeResults by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var probingUrls by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(videos) {
        if (previewingUrl != null && videos.none { it.url == previewingUrl }) {
            previewingUrl = null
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
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        ) {
            DetectedVideosSheetHeader(
                videoCount = videos.size,
                onClearAll = onClearAll?.let { cb ->
                    {
                        previewingUrl = null
                        cb()
                    }
                }
            )

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(videos, key = { _, item -> item.url }) { index, video ->
                    val isPreviewing = video.url == previewingUrl
                    val inQueue = remember(video, queue) { CastQueue.contains(video) }
                    val cardState = DetectedVideoCardState(
                        video = video,
                        index = index,
                        isSelected = video.url == selectedUrl,
                        isPreviewing = isPreviewing,
                        inQueue = inQueue,
                        isProbing = video.url in probingUrls,
                        probeSummary = probeResults[video.url]
                    )
                    val cardActions = buildDetectedVideoCardActions(
                        video = video,
                        isPreviewing = isPreviewing,
                        onTogglePreview = { previewingUrl = if (isPreviewing) null else video.url },
                        onSelectAndAct = {
                            if (isPreviewing) previewingUrl = null
                            onSelectAndAct(video)
                        },
                        onAddToQueue = { onAddToQueue(video) },
                        onProbe = onProbeVideo?.let { probe ->
                            {
                                if (video.url !in probingUrls) {
                                    probingUrls = probingUrls + video.url
                                    scope.launch {
                                        val summary = runCatching { probe(video) }
                                            .getOrElse { it.message ?: "No se pudo verificar el stream" }
                                        probeResults = probeResults + (video.url to summary)
                                        probingUrls = probingUrls - video.url
                                    }
                                }
                            }
                        },
                        externalCallbacks = DetectedVideoExternalCallbacks(
                            onOpenExternal = onOpenExternal,
                            onCopyUrl = onCopyUrl,
                            onRemoveVideo = onRemoveVideo,
                            onClearPreview = { if (isPreviewing) previewingUrl = null }
                        )
                    )
                    DetectedVideoCard(state = cardState, actions = cardActions)
                }
            }
        }
    }
}

private data class DetectedVideoExternalCallbacks(
    val onOpenExternal: ((VideoUrl) -> Unit)?,
    val onCopyUrl: ((VideoUrl) -> Unit)?,
    val onRemoveVideo: ((VideoUrl) -> Unit)?,
    val onClearPreview: () -> Unit
)

private fun buildDetectedVideoCardActions(
    video: VideoUrl,
    isPreviewing: Boolean,
    onTogglePreview: () -> Unit,
    onSelectAndAct: () -> Unit,
    onAddToQueue: () -> Unit,
    onProbe: (() -> Unit)?,
    externalCallbacks: DetectedVideoExternalCallbacks
): DetectedVideoCardActions = DetectedVideoCardActions(
    onTogglePreview = onTogglePreview,
    onSelectAndAct = onSelectAndAct,
    onAddToQueue = onAddToQueue,
    onProbe = onProbe,
    // Un playlist armado en memoria tiene una dirección que solo entiende Castly
    onOpenExternal = externalCallbacks.onOpenExternal?.takeUnless { InlinePlaylists.isInline(video.url) }?.let { cb -> { cb(video) } },
    onCopyUrl = externalCallbacks.onCopyUrl?.takeUnless { InlinePlaylists.isInline(video.url) }?.let { cb -> { cb(video) } },
    onRemove = externalCallbacks.onRemoveVideo?.let { cb ->
        {
            if (isPreviewing) externalCallbacks.onClearPreview()
            cb(video)
        }
    }
)

@Composable
private fun DetectedVideosSheetHeader(
    videoCount: Int,
    onClearAll: (() -> Unit)?
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Videos detectados",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Text(
                    text = "$videoCount",
                    style = MaterialTheme.typography.labelLarge.tabular(),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
                )
            }
        }
        if (onClearAll != null) {
            TextButton(
                onClick = onClearAll,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text("Limpiar")
            }
        }
    }

    Spacer(Modifier.height(4.dp))
    Text(
        text = "Tocá Preview o la miniatura para ver el inicio antes de mandarlo al TV.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp)
    )

    Spacer(Modifier.height(14.dp))
}

@Composable
private fun DetectedVideoCard(
    state: DetectedVideoCardState,
    actions: DetectedVideoCardActions
) {
    val context = LocalContext.current
    var previewMeta by remember(state.video.url) { mutableStateOf(VideoThumbnailFetcher.peek(state.video.url)) }

    LaunchedEffect(state.video.url) {
        if (previewMeta == null) {
            val headers = withContext(Dispatchers.IO) { CastManager.upstreamHeadersForPreview(state.video) }
            previewMeta = VideoThumbnailFetcher.load(context, state.video, headers)
        }
    }

    val border = if (state.isSelected || state.isPreviewing) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, Castly.colors.divider)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = border
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top
            ) {
                VideoThumbBox(
                    bitmap = previewMeta?.thumbnail,
                    durationMs = previewMeta?.durationMs,
                    isLive = previewMeta?.isLive == true || state.video.type == StreamType.WEBSOCKET,
                    isPlayingPreview = state.isPreviewing,
                    onClick = actions.onTogglePreview,
                    modifier = Modifier.size(width = 96.dp, height = 54.dp)
                )
                DetectedVideoMetadata(
                    state = state,
                    onRemove = actions.onRemove,
                    modifier = Modifier.weight(1f)
                )
            }

            if (state.probeSummary != null) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = state.probeSummary,
                        style = MaterialTheme.typography.bodySmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            AnimatedVisibility(
                visible = state.isPreviewing,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                InlineVideoPreview(
                    video = state.video,
                    onSendToTv = actions.onSelectAndAct,
                    onClose = actions.onTogglePreview,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }

            Spacer(Modifier.height(10.dp))
            DetectedVideoActionChips(state = state, actions = actions)
        }
    }
}

@Composable
private fun DetectedVideoMetadata(
    state: DetectedVideoCardState,
    onRemove: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        DetectedVideoBadgesRow(
            video = state.video,
            index = state.index,
            isSelected = state.isSelected,
            onRemove = onRemove
        )
        Text(
            text = readableStreamTitle(state.video),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = readableStreamOrigin(state.video),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DetectedVideoBadgesRow(
    video: VideoUrl,
    index: Int,
    isSelected: Boolean,
    onRemove: (() -> Unit)?
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest
        ) {
            Text(
                text = streamBadgeLabel(video),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Text(
            text = "#${index + 1}",
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (isSelected) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = "Activo",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
        }
        if (video.subtitles.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    text = "${video.subtitles.size} sub",
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
        if (onRemove != null) {
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = onRemove,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Quitar de la lista",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun DetectedVideoActionChips(
    state: DetectedVideoCardState,
    actions: DetectedVideoCardActions
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DetectedVideoPrimaryChips(
            isPreviewing = state.isPreviewing,
            inQueue = state.inQueue,
            onTogglePreview = actions.onTogglePreview,
            onSelectAndAct = actions.onSelectAndAct,
            onAddToQueue = actions.onAddToQueue
        )
        DetectedVideoSecondaryChips(
            isProbing = state.isProbing,
            onProbe = actions.onProbe,
            onOpenExternal = actions.onOpenExternal,
            onCopyUrl = actions.onCopyUrl
        )
    }
}

@Composable
private fun DetectedVideoPrimaryChips(
    isPreviewing: Boolean,
    inQueue: Boolean,
    onTogglePreview: () -> Unit,
    onSelectAndAct: () -> Unit,
    onAddToQueue: () -> Unit
) {
    FilterChip(
        selected = isPreviewing,
        onClick = onTogglePreview,
        label = {
            Text(
                text = if (isPreviewing) "Ocultar" else "Preview",
                style = MaterialTheme.typography.labelLarge
            )
        },
        leadingIcon = {
            Icon(
                imageVector = if (isPreviewing) Icons.Filled.VisibilityOff else Icons.Filled.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
        },
        shape = CircleShape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    )

    FilterChip(
        selected = true,
        onClick = onSelectAndAct,
        label = {
            Text(
                text = "Enviar",
                style = MaterialTheme.typography.labelLarge
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Filled.Cast,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
        },
        shape = CircleShape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primary,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
        )
    )

    FilterChip(
        selected = inQueue,
        onClick = onAddToQueue,
        label = {
            Text(
                text = if (inQueue) "En cola" else "A la cola",
                style = MaterialTheme.typography.labelLarge
            )
        },
        leadingIcon = {
            Icon(
                imageVector = if (inQueue) Icons.AutoMirrored.Filled.PlaylistAddCheck else Icons.AutoMirrored.Filled.PlaylistAdd,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
        },
        shape = CircleShape,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    )
}

@Composable
private fun DetectedVideoSecondaryChips(
    isProbing: Boolean,
    onProbe: (() -> Unit)?,
    onOpenExternal: (() -> Unit)?,
    onCopyUrl: (() -> Unit)?
) {
    if (onProbe != null) {
        AssistChip(
            onClick = onProbe,
            enabled = !isProbing,
            label = {
                Text(
                    text = if (isProbing) "Verificando…" else "Verificar",
                    style = MaterialTheme.typography.labelLarge
                )
            },
            leadingIcon = {
                if (isProbing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.NetworkCheck,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                }
            },
            shape = CircleShape,
            colors = AssistChipDefaults.assistChipColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        )
    }

    if (onOpenExternal != null) {
        AssistChip(
            onClick = onOpenExternal,
            label = { Text("Externo", style = MaterialTheme.typography.labelLarge) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            shape = CircleShape,
            colors = AssistChipDefaults.assistChipColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        )
    }

    if (onCopyUrl != null) {
        AssistChip(
            onClick = onCopyUrl,
            label = { Text("Copiar", style = MaterialTheme.typography.labelLarge) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Filled.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            shape = CircleShape,
            colors = AssistChipDefaults.assistChipColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        )
    }
}

@Composable
private fun VideoThumbBox(
    bitmap: Bitmap?,
    durationMs: Long?,
    isLive: Boolean,
    isPlayingPreview: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF131720))
            .clickable(
                role = Role.Button,
                onClickLabel = if (isPlayingPreview) "Ocultar preview" else "Ver preview",
                onClick = onClick
            )
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Black.copy(alpha = 0.1f), Color.Black.copy(alpha = 0.45f))
                        )
                    )
            )
        }

        VideoThumbPlayOverlay(
            hasBitmap = bitmap != null,
            isLive = isLive,
            isPlayingPreview = isPlayingPreview,
            modifier = Modifier.align(Alignment.Center)
        )

        val durationLabel = if (isLive) "EN VIVO" else formatPreviewDuration(durationMs ?: 0L)
        if (durationLabel.isNotEmpty()) {
            VideoThumbDurationBadge(
                label = durationLabel,
                isLive = isLive,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
            )
        }
    }
}

@Composable
private fun VideoThumbPlayOverlay(
    hasBitmap: Boolean,
    isLive: Boolean,
    isPlayingPreview: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.size(28.dp),
        shape = CircleShape,
        color = if (isPlayingPreview) {
            MaterialTheme.colorScheme.primary
        } else {
            Color.Black.copy(alpha = 0.62f)
        }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = when {
                    isPlayingPreview -> Icons.Filled.Pause
                    !hasBitmap && isLive -> Icons.Filled.LiveTv
                    else -> Icons.Filled.PlayArrow
                },
                contentDescription = if (isPlayingPreview) "Pausar preview" else "Reproducir preview",
                tint = if (isPlayingPreview) MaterialTheme.colorScheme.onPrimary else Color.White,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun VideoThumbDurationBadge(
    label: String,
    isLive: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(4.dp),
        color = if (isLive) MaterialTheme.colorScheme.error else Color.Black.copy(alpha = 0.78f)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold).tabular(),
            color = if (isLive) MaterialTheme.colorScheme.onError else Color.White,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
        )
    }
}

internal fun streamBadgeLabel(video: VideoUrl): String =
    video.alternativeContainer?.takeIf { video.type == StreamType.MP4 } ?: streamBadgeLabel(video.type)

internal fun streamBadgeLabel(type: StreamType): String = when (type) {
    StreamType.HLS -> "HLS"
    StreamType.DASH -> "DASH"
    StreamType.MP4 -> "MP4"
    StreamType.WEBSOCKET -> "VIVO WS"
    StreamType.UNKNOWN -> "VIDEO"
}

private fun readableStreamTitle(video: VideoUrl): String {
    video.title?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("http") }?.let { return it }
    if (InlinePlaylists.isInline(video.url)) return "Video de la página"
    val clean = video.url.substringBefore('?').substringBefore('#')
    val last = clean.substringAfterLast('/').trim()
    return last.ifEmpty { clean }
}

private fun readableStreamOrigin(video: VideoUrl): String {
    val streamHost = if (InlinePlaylists.isInline(video.url)) null else hostOf(video.url)
    val frameHost = video.sourceFrame?.takeIf { it.startsWith("http", ignoreCase = true) }?.let(::hostOf)
    return listOfNotNull(
        streamHost,
        frameHost?.takeIf { it != streamHost }?.let { if (streamHost == null) it else "en $it" }
    ).joinToString(" · ").ifEmpty { video.displayUrl }
}

private fun hostOf(url: String): String? = runCatching {
    URI(url.trim()).host?.removePrefix("www.")?.removePrefix("m.")?.takeIf { it.isNotEmpty() }
}.getOrNull()
