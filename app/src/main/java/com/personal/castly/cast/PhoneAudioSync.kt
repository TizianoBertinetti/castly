package com.personal.castly.cast

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import java.util.Locale
import kotlin.math.abs

/** Estado del modo «Escuchar en el celular / Bluetooth» mientras el video se reproduce en el TV. */
data class PhoneAudioState(
    val enabled: Boolean = false,
    val isBuffering: Boolean = false,
    val isPlaying: Boolean = false,
    val offsetMs: Long = 0L,
    /** Salida activa detectada en el teléfono: "Bluetooth", "Auriculares" o "Celular". */
    val outputLabel: String = "Celular",
    val isBluetoothConnected: Boolean = false,
    val error: String? = null
)

/** Lógica pura de sincronización y formato del desfase de audio, testeable en JVM sin Android. */
internal object PhoneAudioDrift {
    const val MIN_OFFSET_MS = -5_000L
    const val MAX_OFFSET_MS = 5_000L
    const val RESYNC_THRESHOLD_MS = 450L
    const val LARGE_JUMP_MS = 2_000L
    const val RESYNC_COOLDOWN_MS = 1_500L
    /** Con la pantalla apagada se le pregunta a la tele cada 4 s o más: hasta acá se calcula por dónde va. */
    const val MAX_PROJECTION_MS = 10_000L

    fun clampOffset(offsetMs: Long): Long = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)

    /** Posición objetivo en el reproductor del celular a partir de la posición reportada por el TV. */
    fun computeTargetPositionMs(
        tvPositionMs: Long,
        durationMs: Long,
        offsetMs: Long,
        elapsedSincePollMs: Long = 0L,
        tvPlaying: Boolean = true
    ): Long {
        val projected = tvPositionMs + if (tvPlaying && elapsedSincePollMs > 0L) elapsedSincePollMs.coerceAtMost(MAX_PROJECTION_MS) else 0L
        val raw = projected + offsetMs
        val maxPos = if (durationMs > 0L) durationMs else Long.MAX_VALUE
        return raw.coerceIn(0L, maxPos)
    }

    /**
     * true si el desfase acumulado amerita un seek de corrección.
     * Saltos grandes (adelantar/retroceder con la barra o ±10s/±30s/±1m) resincronizan al instante
     * sin esperar el cooldown; derivas chicas esperan [RESYNC_COOLDOWN_MS] para no entrecortar.
     */
    fun shouldResync(
        currentPlayerMs: Long,
        targetMs: Long,
        canSeek: Boolean,
        msSinceLastResync: Long
    ): Boolean {
        if (!canSeek) return false
        val drift = abs(currentPlayerMs - targetMs)
        if (drift >= LARGE_JUMP_MS) return true
        return msSinceLastResync >= RESYNC_COOLDOWN_MS && drift > RESYNC_THRESHOLD_MS
    }

    fun formatOffset(offsetMs: Long): String {
        if (offsetMs == 0L) return "0 ms"
        val sign = if (offsetMs > 0L) "+" else "-"
        val absMs = abs(offsetMs)
        return if (absMs >= 1_000L && absMs % 100L == 0L) {
            val sec = absMs / 1000.0
            if (absMs % 1_000L == 0L) "$sign${absMs / 1_000L} s"
            else String.format(Locale.US, "%s%.1f s", sign, sec)
        } else {
            "$sign$absMs ms"
        }
    }
}

/**
 * Reproduce únicamente la pista de audio del video casteado en el teléfono (y por ende en cualquier
 * auricular o parlante Bluetooth conectado al celular), silenciando el TV automáticamente y
 * manteniéndose sincronizado con Play/Pausa/Seek/cambio de video.
 */
@OptIn(UnstableApi::class)
object PhoneAudioSync {

    private const val TAG = "PhoneAudioSync"
    private const val DRIFT_CHECK_MS = 700L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var appContext: Context? = null
    private var audioManager: AudioManager? = null
    private var player: ExoPlayer? = null
    private var loadedSourceKey: String? = null
    private var mutedTvByUs = false
    /** Se sacaron los auriculares o sonó otra app: no se reanuda solo, saldría por el parlante. */
    private var pausedLocally = false
    private var lastTvPositionMs = 0L
    private var lastTvPollRealtimeMs = 0L
    private var lastResyncRealtimeMs = 0L
    private var syncJob: Job? = null
    private var driftJob: Job? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

    private val _state = MutableStateFlow(PhoneAudioState())
    val state: StateFlow<PhoneAudioState> = _state.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val savedOffset = PhoneAudioDrift.clampOffset(AppSettings.phoneAudioOffsetMs())
        val (label, bt) = detectAudioOutput()
        _state.update { it.copy(offsetMs = savedOffset, outputLabel = label, isBluetoothConnected = bt) }
    }

    fun setEnabled(enabled: Boolean) {
        scope.launch {
            if (enabled) enableLocked() else disableLocked(restoreTvMute = true)
        }
    }

    fun adjustOffset(deltaMs: Long) {
        scope.launch {
            val next = PhoneAudioDrift.clampOffset(_state.value.offsetMs + deltaMs)
            AppSettings.setPhoneAudioOffsetMs(next)
            _state.update { it.copy(offsetMs = next) }
            forceResyncNow()
        }
    }

    fun resetOffset() {
        scope.launch {
            AppSettings.setPhoneAudioOffsetMs(0L)
            _state.update { it.copy(offsetMs = 0L) }
            forceResyncNow()
        }
    }

    private fun enableLocked() {
        val ctx = appContext ?: return
        val session = CastManager.sessionState.value
        val video = CastManager.currentCastVideo()
        if (!session.isCasting || session.isScreenMirroring || video == null) {
            _state.update {
                it.copy(enabled = false, error = "No hay un video reproduciéndose en el TV")
            }
            return
        }
        if (video.type == StreamType.WEBSOCKET) {
            _state.update {
                it.copy(enabled = false, error = "El audio por celular/Bluetooth no está disponible para streams WebSocket")
            }
            return
        }

        val (label, bt) = detectAudioOutput()
        _state.update {
            it.copy(
                enabled = true,
                isBuffering = true,
                isPlaying = false,
                outputLabel = label,
                isBluetoothConnected = bt,
                error = null
            )
        }
        registerAudioDeviceCallback()

        if (!session.isMuted) {
            CastManager.setMuted(true, forPhoneAudio = true)
            mutedTvByUs = true
        }

        lastTvPositionMs = session.positionMs
        lastTvPollRealtimeMs = SystemClock.elapsedRealtime()
        lastResyncRealtimeMs = 0L

        loadSourceIfNeeded(ctx, video, CastManager.choice.value, session)
        startObservingSession(ctx)
    }

    private fun disableLocked(restoreTvMute: Boolean) {
        pausedLocally = false
        syncJob?.cancel()
        syncJob = null
        driftJob?.cancel()
        driftJob = null
        unregisterAudioDeviceCallback()
        releasePlayer()
        loadedSourceKey = null

        // Sin mirar si la tele figura muda: si el video nuevo todavía carga, hay que cancelar el mudo que venía
        if (restoreTvMute && mutedTvByUs && CastManager.sessionState.value.isCasting) CastManager.setMuted(false)
        mutedTvByUs = false

        val (label, bt) = detectAudioOutput()
        _state.update {
            it.copy(
                enabled = false,
                isBuffering = false,
                isPlaying = false,
                outputLabel = label,
                isBluetoothConnected = bt,
                error = null
            )
        }
    }

    private fun startObservingSession(ctx: Context) {
        syncJob?.cancel()
        syncJob = scope.launch {
            CastManager.sessionState.collect { session ->
                if (!_state.value.enabled) return@collect
                if (!session.isCasting || session.isScreenMirroring) {
                    disableLocked(restoreTvMute = false)
                    return@collect
                }
                if (session.positionMs != lastTvPositionMs || !session.isPlaying) {
                    lastTvPositionMs = session.positionMs
                    lastTvPollRealtimeMs = SystemClock.elapsedRealtime()
                }
                val video = CastManager.currentCastVideo()
                if (video == null || video.type == StreamType.WEBSOCKET) {
                    disableLocked(restoreTvMute = true)
                    return@collect
                }
                loadSourceIfNeeded(ctx, video, CastManager.choice.value, session)
                applySessionState(session)
            }
        }

        driftJob?.cancel()
        driftJob = scope.launch {
            while (isActive && _state.value.enabled) {
                delay(DRIFT_CHECK_MS)
                val session = CastManager.sessionState.value
                if (!session.isCasting || session.isScreenMirroring) continue
                applySessionState(session)
            }
        }
    }

    private fun loadSourceIfNeeded(
        ctx: Context,
        video: VideoUrl,
        choice: StreamChoice,
        session: CastSessionState
    ) {
        val chosenSplitAudio = video.split?.choose(null, choice.audioKey)?.audio?.url
        val targetUrl = chosenSplitAudio ?: video.url
        val key = "$targetUrl|${choice.audioKey.orEmpty()}"
        if (key == loadedSourceKey && player != null) return
        loadedSourceKey = key

        releasePlayer()
        val exo = createAudioOnlyPlayer(ctx, video, targetUrl, choice.audioKey)
        player = exo
        if (session.canSeek && session.positionMs > 0L) {
            val targetMs = PhoneAudioDrift.computeTargetPositionMs(
                tvPositionMs = session.positionMs,
                durationMs = session.durationMs,
                offsetMs = _state.value.offsetMs,
                elapsedSincePollMs = SystemClock.elapsedRealtime() - lastTvPollRealtimeMs,
                tvPlaying = session.isPlaying
            )
            exo.seekTo(targetMs)
            lastResyncRealtimeMs = SystemClock.elapsedRealtime()
        }
        exo.playWhenReady = session.isPlaying && !session.isBuffering && !pausedLocally
        exo.prepare()
    }

    private fun applySessionState(session: CastSessionState) {
        val exo = player ?: return
        if (pausedLocally) return
        val shouldPlay = session.isPlaying && !session.isBuffering
        if (exo.playWhenReady != shouldPlay) {
            exo.playWhenReady = shouldPlay
        }
        val state = exo.playbackState
        if (session.canSeek && (state == Player.STATE_READY || (state == Player.STATE_BUFFERING && session.isBuffering))) {
            val now = SystemClock.elapsedRealtime()
            val targetMs = PhoneAudioDrift.computeTargetPositionMs(
                tvPositionMs = lastTvPositionMs,
                durationMs = session.durationMs,
                offsetMs = _state.value.offsetMs,
                elapsedSincePollMs = now - lastTvPollRealtimeMs,
                tvPlaying = shouldPlay
            )
            if (PhoneAudioDrift.shouldResync(exo.currentPosition, targetMs, true, now - lastResyncRealtimeMs)) {
                exo.seekTo(targetMs)
                lastResyncRealtimeMs = now
            }
        }
    }

    private fun forceResyncNow() {
        val exo = player ?: return
        val session = CastManager.sessionState.value
        if (!session.isCasting || !session.canSeek) return
        val now = SystemClock.elapsedRealtime()
        val targetMs = PhoneAudioDrift.computeTargetPositionMs(
            tvPositionMs = lastTvPositionMs,
            durationMs = session.durationMs,
            offsetMs = _state.value.offsetMs,
            elapsedSincePollMs = now - lastTvPollRealtimeMs,
            tvPlaying = session.isPlaying && !session.isBuffering
        )
        exo.seekTo(targetMs)
        lastResyncRealtimeMs = now
    }

    private fun createAudioOnlyPlayer(ctx: Context, video: VideoUrl, targetUrl: String, audioKey: String?): ExoPlayer {
        val trackSelector = DefaultTrackSelector(ctx).apply {
            setParameters(
                buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    // El mismo idioma que suena en la tele ("es" o "es|castellano")
                    .setPreferredAudioLanguage(audioKey?.substringBefore('|'))
            )
        }
        val dataSourceFactory = buildDataSourceFactory(ctx, video)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exo = ExoPlayer.Builder(ctx)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!_state.value.enabled) return
                val buffering = playbackState == Player.STATE_BUFFERING
                _state.update {
                    it.copy(
                        isBuffering = buffering,
                        isPlaying = playbackState == Player.STATE_READY && exo.playWhenReady,
                        error = if (playbackState == Player.STATE_READY && !pausedLocally) null else it.error
                    )
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady || !_state.value.enabled) return
                if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY &&
                    reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                ) return
                pausedLocally = true
                _state.update {
                    it.copy(isPlaying = false, error = "El audio del celular quedó en pausa. Apagalo y volvé a prenderlo para seguir escuchando.")
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!_state.value.enabled) return
                _state.update { it.copy(isPlaying = isPlaying) }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Error en audio por celular/Bluetooth: ${error.errorCodeName} (${error.message})")
                if (!_state.value.enabled) return
                _state.update {
                    it.copy(
                        isBuffering = false,
                        isPlaying = false,
                        error = "No se pudo reproducir el audio en el celular (${error.errorCodeName})"
                    )
                }
            }
        })

        val isLocal = targetUrl.startsWith("content://", ignoreCase = true) ||
            targetUrl.startsWith("file://", ignoreCase = true)
        if (video.split != null && targetUrl != video.url) {
            // Video y audio separados: bajamos únicamente la pista de audio (m4a/fMP4)
            exo.setMediaSource(ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(targetUrl)))
        } else if (isLocal) {
            exo.setMediaSource(ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(targetUrl)))
        } else {
            val mime = when {
                video.type == StreamType.HLS || targetUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ->
                    MimeTypes.APPLICATION_M3U8
                video.type == StreamType.DASH || targetUrl.substringBefore('?').endsWith(".mpd", ignoreCase = true) ->
                    MimeTypes.APPLICATION_MPD
                else -> null
            }
            val itemBuilder = MediaItem.Builder().setUri(targetUrl)
            if (mime != null) itemBuilder.setMimeType(mime)
            exo.setMediaItem(itemBuilder.build())
        }
        return exo
    }

    private fun buildDataSourceFactory(ctx: Context, video: VideoUrl): DefaultDataSource.Factory {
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
        val resolvedUa = userAgent ?: BrowserIdentity.userAgent(ctx)
        val baseClient = UpstreamClient.publicOnlyOkHttpClient()
        val callFactory = Call.Factory { request ->
            val builder = request.newBuilder()
            val urlStr = request.url.toString()
            for ((key, value) in extraHeaders) {
                if (request.header(key) == null) builder.header(key, value)
            }
            if (request.header("Cookie") == null) {
                val cookie = runCatching { CookieManager.getInstance().getCookie(urlStr) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                if (cookie != null) builder.header("Cookie", cookie)
            }
            baseClient.newCall(builder.build())
        }
        val httpFactory = OkHttpDataSource.Factory(callFactory).setUserAgent(resolvedUa)
        return DefaultDataSource.Factory(ctx, httpFactory)
    }

    private fun releasePlayer() {
        runCatching { player?.release() }
        player = null
    }

    private fun registerAudioDeviceCallback() {
        val am = audioManager ?: return
        if (audioDeviceCallback != null) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refreshOutputLabel()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refreshOutputLabel()
        }
        audioDeviceCallback = cb
        runCatching { am.registerAudioDeviceCallback(cb, null) }
    }

    private fun unregisterAudioDeviceCallback() {
        val am = audioManager ?: return
        val cb = audioDeviceCallback ?: return
        audioDeviceCallback = null
        runCatching { am.unregisterAudioDeviceCallback(cb) }
    }

    private fun refreshOutputLabel() {
        val (label, bt) = detectAudioOutput()
        _state.update { it.copy(outputLabel = label, isBluetoothConnected = bt) }
    }

    private fun detectAudioOutput(): Pair<String, Boolean> {
        val am = audioManager ?: return "Celular" to false
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return "Celular" to false
        val hasBluetooth = outputs.any { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dev.type == AudioDeviceInfo.TYPE_HEARING_AID) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET || dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
        if (hasBluetooth) return "Bluetooth" to true
        val hasHeadphones = outputs.any { dev ->
            dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if (hasHeadphones) return "Auriculares" to false
        return "Celular" to false
    }
}
