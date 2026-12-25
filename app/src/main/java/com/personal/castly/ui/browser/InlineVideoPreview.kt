package com.personal.castly.ui.browser

import android.content.Context
import android.webkit.CookieManager
import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.personal.castly.cast.CastManager
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.core.stream.formatPreviewDuration
import com.personal.castly.ui.theme.Castly
import com.personal.castly.ui.theme.tabular
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import okhttp3.Call
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private class PreviewPlaybackState {
    var isPlaying by mutableStateOf(true)
    var playbackState by mutableIntStateOf(Player.STATE_BUFFERING)
    var hasError by mutableStateOf(false)
    var errorMessage by mutableStateOf<String?>(null)
    var isLiveStream by mutableStateOf(false)
    var currentPosMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)

    val statusText: String
        get() = when {
            hasError -> "Error"
            isLiveStream -> "EN VIVO"
            playbackState == Player.STATE_BUFFERING -> "Cargando…"
            playbackState == Player.STATE_ENDED -> "Finalizado"
            isPlaying -> "Reproduciendo"
            else -> "Pausado"
        }
}

private data class PreviewCardActions(
    val onRetry: () -> Unit,
    val onTogglePlayPause: () -> Unit,
    val onSeekForward: () -> Unit,
    val onToggleMute: () -> Unit,
    val onClose: () -> Unit,
    val onSendToTv: () -> Unit
)

/**
 * Reproductor compacto 16:9 con Media3 para comprobar el video antes de mandarlo al TV.
 * Arranca silenciado y libera el decodificador en cuanto se cierra o se envía al TV.
 */
@OptIn(UnstableApi::class)
@Composable
fun InlineVideoPreview(
    video: VideoUrl,
    onSendToTv: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (video.type == StreamType.WEBSOCKET) {
        WebSocketPreviewPlaceholder(
            onSendToTv = onSendToTv,
            onClose = onClose,
            modifier = modifier
        )
        return
    }

    val context = LocalContext.current
    var retryNonce by remember(video.url) { mutableIntStateOf(0) }
    var isMuted by remember(video.url) { mutableStateOf(true) }
    val playback = remember(video.url, retryNonce) { PreviewPlaybackState() }
    val released = remember(video.url, retryNonce) { AtomicBoolean(false) }
    val player = remember(video.url, retryNonce) {
        buildPreviewPlayer(context.applicationContext, video).apply {
            volume = if (isMuted) 0f else 1f
            playWhenReady = true
            prepare()
        }
    }

    fun releasePlayer() {
        if (released.compareAndSet(false, true)) {
            runCatching {
                player.stop()
                player.clearMediaItems()
                player.release()
            }
        }
    }

    PreviewPlayerEffects(
        player = player,
        retryNonce = retryNonce,
        playback = playback,
        released = released,
        onRelease = ::releasePlayer
    )

    val actions = buildPreviewCardActions(
        player = player,
        playback = playback,
        released = released,
        onRetry = {
            releasePlayer()
            retryNonce++
        },
        onToggleMute = {
            val nextMuted = !isMuted
            isMuted = nextMuted
            if (!released.get()) player.volume = if (nextMuted) 0f else 1f
        },
        onClose = {
            releasePlayer()
            onClose()
        },
        onSendToTv = {
            releasePlayer()
            onSendToTv()
        }
    )

    PreviewPlayerCard(
        player = player,
        released = released,
        playback = playback,
        isMuted = isMuted,
        actions = actions,
        modifier = modifier
    )
}

private fun buildPreviewCardActions(
    player: ExoPlayer,
    playback: PreviewPlaybackState,
    released: AtomicBoolean,
    onRetry: () -> Unit,
    onToggleMute: () -> Unit,
    onClose: () -> Unit,
    onSendToTv: () -> Unit
): PreviewCardActions = PreviewCardActions(
    onRetry = onRetry,
    onTogglePlayPause = {
        if (!released.get()) {
            when {
                playback.playbackState == Player.STATE_ENDED -> {
                    player.seekTo(0L)
                    player.play()
                }
                player.isPlaying -> player.pause()
                else -> player.play()
            }
        }
    },
    onSeekForward = {
        if (!released.get()) {
            val next = playback.currentPosMs + 15_000L
            val clamped = if (playback.durationMs > 0L) next.coerceAtMost(playback.durationMs) else next
            player.seekTo(clamped)
            playback.currentPosMs = clamped
        }
    },
    onToggleMute = onToggleMute,
    onClose = onClose,
    onSendToTv = onSendToTv
)

@Composable
private fun PreviewPlayerEffects(
    player: ExoPlayer,
    retryNonce: Int,
    playback: PreviewPlaybackState,
    released: AtomicBoolean,
    onRelease: () -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(player, lifecycleOwner) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                playback.playbackState = state
                playback.isLiveStream = player.isCurrentMediaItemLive
                if (state == Player.STATE_READY) {
                    playback.hasError = false
                    playback.errorMessage = null
                    playback.durationMs = player.duration.takeIf { it > 0L } ?: 0L
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                playback.isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                playback.hasError = true
                playback.errorMessage = error.localizedMessage ?: "No se pudo reproducir el preview"
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && !released.get()) {
                player.pause()
            }
        }
        player.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            player.removeListener(listener)
            onRelease()
        }
    }

    LaunchedEffect(player, retryNonce, playback.hasError) {
        while (isActive && !playback.hasError && !released.get()) {
            playback.currentPosMs = player.currentPosition.coerceAtLeast(0L)
            playback.durationMs = player.duration.takeIf { it > 0L } ?: 0L
            playback.isLiveStream = player.isCurrentMediaItemLive
            delay(if (playback.isPlaying) 250L else 600L)
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PreviewPlayerCard(
    player: ExoPlayer,
    released: AtomicBoolean,
    playback: PreviewPlaybackState,
    isMuted: Boolean,
    actions: PreviewCardActions,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            PreviewVideoStage(
                player = player,
                released = released,
                playback = playback,
                onRetry = actions.onRetry,
                onClose = actions.onClose
            )

            if (!playback.isLiveStream && playback.durationMs > 0L) {
                LinearProgressIndicator(
                    progress = { (playback.currentPosMs.toFloat() / playback.durationMs.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = Castly.colors.divider
                )
            }

            PreviewTransportControls(
                playback = playback,
                isMuted = isMuted,
                onTogglePlayPause = actions.onTogglePlayPause,
                onSeekForward = actions.onSeekForward,
                onToggleMute = actions.onToggleMute
            )

            PreviewActionButtons(
                onClose = actions.onClose,
                onSendToTv = actions.onSendToTv,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
            )
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PreviewVideoStage(
    player: ExoPlayer,
    released: AtomicBoolean,
    playback: PreviewPlaybackState,
    onRetry: () -> Unit,
    onClose: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
            .background(Color.Black)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    keepScreenOn = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                }
            },
            update = { view ->
                val target = if (released.get()) null else player
                if (view.player !== target) view.player = target
            },
            onRelease = { view ->
                view.player = null
            }
        )

        PreviewStageTopBar(
            statusText = playback.statusText,
            isLiveStream = playback.isLiveStream,
            onClose = onClose,
            modifier = Modifier.align(Alignment.TopCenter)
        )

        if (playback.playbackState == Player.STATE_BUFFERING && !playback.hasError) {
            CircularProgressIndicator(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(32.dp),
                color = Color.White,
                strokeWidth = 3.dp
            )
        }

        if (playback.hasError) {
            PreviewErrorOverlay(
                errorMessage = playback.errorMessage,
                onRetry = onRetry
            )
        }
    }
}

@Composable
private fun PreviewStageTopBar(
    statusText: String,
    isLiveStream: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Degradado superior mínimo para legibilidad de los indicadores de preview
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)
                )
            )
            .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.primary
        ) {
            Text(
                text = "PREVIEW",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (isLiveStream) MaterialTheme.colorScheme.error else Color.Black.copy(alpha = 0.6f)
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = onClose,
            modifier = Modifier.size(36.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Cerrar preview",
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun PreviewErrorOverlay(
    errorMessage: String?,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.78f))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = errorMessage ?: "No se pudo cargar el preview",
            style = MaterialTheme.typography.bodySmall,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onRetry,
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.5f))
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Reintentar", color = Color.White)
        }
    }
}

@Composable
private fun PreviewTransportControls(
    playback: PreviewPlaybackState,
    isMuted: Boolean,
    onTogglePlayPause: () -> Unit,
    onSeekForward: () -> Unit,
    onToggleMute: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        IconButton(
            onClick = onTogglePlayPause,
            modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
        ) {
            Icon(
                imageVector = if (playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (playback.isPlaying) "Pausar preview" else "Reproducir preview",
                tint = MaterialTheme.colorScheme.onSurface
            )
        }

        if (!playback.isLiveStream && !playback.hasError) {
            TextButton(
                onClick = onSeekForward,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text("+15s", style = MaterialTheme.typography.labelLarge.tabular())
            }
        }

        val clockLabel = when {
            playback.isLiveStream -> "En vivo"
            playback.durationMs > 0L -> "${formatPreviewDuration(playback.currentPosMs)} / ${formatPreviewDuration(playback.durationMs)}"
            playback.currentPosMs > 0L -> formatPreviewDuration(playback.currentPosMs)
            else -> ""
        }
        if (clockLabel.isNotEmpty()) {
            Text(
                text = clockLabel,
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.weight(1f))

        FilterChip(
            selected = !isMuted,
            onClick = onToggleMute,
            label = { Text(if (isMuted) "Mudo" else "Sonido", style = MaterialTheme.typography.labelMedium) },
            leadingIcon = {
                Icon(
                    imageVector = if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            shape = CircleShape,
            colors = FilterChipDefaults.filterChipColors(
                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
            )
        )
    }
}

@Composable
private fun PreviewActionButtons(
    onClose: () -> Unit,
    onSendToTv: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(onClick = onClose, modifier = Modifier.weight(1f)) {
            Text("Ocultar")
        }
        Button(onClick = onSendToTv, modifier = Modifier.weight(1.4f)) {
            Icon(
                imageVector = Icons.Filled.Cast,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text("Enviar al TV")
        }
    }
}

@Composable
private fun WebSocketPreviewPlaceholder(
    onSendToTv: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, Castly.colors.divider)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            WebSocketPreviewStage(onClose = onClose)
            PreviewActionButtons(
                onClose = onClose,
                onSendToTv = onSendToTv,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
            )
        }
    }
}

@Composable
private fun WebSocketPreviewStage(onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
            .background(Color(0xFF101319))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.error
            ) {
                Text(
                    text = "PREVIEW · VIVO WS",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onError,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Cerrar preview",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.LiveTv,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.85f),
                modifier = Modifier.size(32.dp)
            )
            Text(
                text = "Stream en vivo por WebSocket — envialo al TV para verlo",
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.88f),
                textAlign = TextAlign.Center
            )
        }
    }
}

@OptIn(UnstableApi::class)
private fun buildPreviewPlayer(appContext: Context, video: VideoUrl): ExoPlayer {
    val rawHeaders = CastManager.upstreamHeadersForPreview(video)
    val dropped = UpstreamClient.droppedRequestHeaders
    var userAgent: String? = null
    val extraHeaders = LinkedHashMap<String, String>()
    for ((key, value) in rawHeaders) {
        if (value.isBlank()) continue
        if (key.equals("User-Agent", ignoreCase = true)) {
            userAgent = value
        } else if (key.lowercase(Locale.ROOT) !in dropped) {
            extraHeaders[key] = value
        }
    }
    val resolvedUa = userAgent ?: BrowserIdentity.userAgent(appContext)
    val baseClient = UpstreamClient.publicOnlyOkHttpClient()
    val callFactory = Call.Factory { request ->
        val builder = request.newBuilder()
        val urlStr = request.url.toString()
        for ((key, value) in extraHeaders) {
            if (request.header(key) == null) {
                builder.header(key, value)
            }
        }
        if (request.header("Cookie") == null) {
            val cookie = runCatching { CookieManager.getInstance().getCookie(urlStr) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            if (cookie != null) {
                builder.header("Cookie", cookie)
            }
        }
        baseClient.newCall(builder.build())
    }

    val httpFactory = OkHttpDataSource.Factory(callFactory).setUserAgent(resolvedUa)
    val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)
    val exo = ExoPlayer.Builder(appContext)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        .build()

    val split = video.split
    if (split != null) {
        val progressiveFactory = ProgressiveMediaSource.Factory(dataSourceFactory)
        val videoSource = progressiveFactory.createMediaSource(MediaItem.fromUri(split.video.url))
        val audioUrl = split.audio?.url
        if (audioUrl != null) {
            val audioSource = progressiveFactory.createMediaSource(MediaItem.fromUri(audioUrl))
            exo.setMediaSource(MergingMediaSource(true, videoSource, audioSource))
        } else {
            exo.setMediaSource(videoSource)
        }
    } else {
        val itemBuilder = MediaItem.Builder().setUri(video.url)
        when (video.type) {
            StreamType.HLS -> itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            StreamType.DASH -> itemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
            else -> Unit
        }
        exo.setMediaItem(itemBuilder.build())
    }
    return exo
}
