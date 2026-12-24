package com.personal.castly.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.personal.castly.R
import com.personal.castly.data.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Mantiene vivo el proceso (y el servidor del stream) mientras se castea, y muestra los
 * controles del TV en la notificación, la pantalla de bloqueo y el panel multimedia.
 *
 * El celular es el servidor del video: con la pantalla apagada el CPU se duerme y el Wi-Fi entra
 * en ahorro de energía, y el TV se queda sin datos (sobre todo en vivo, que recarga el playlist
 * cada pocos segundos). Por eso el servicio retiene un wake lock y un Wi-Fi lock mientras existe.
 * El servidor lo apaga CastManager, no este servicio.
 *
 * La MediaSession usa un VolumeProvider remoto: mientras dura el cast, los botones físicos de
 * volumen del celular controlan el volumen del TV (pasos de 5 entre 0 y 100), salvo que se apague
 * [AppSettings.volumeKeysControlTv] o el sonido salga por el celular.
 */
class CastPlaybackService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var mediaSession: MediaSession
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** Lo que se ve en la notificación: se re-publica solo si cambia (la posición va por PlaybackState). */
    private var shownKey: NotificationKey? = null
    private var sawCasting = false
    private var mediaProjectionActive = false
    private var lastStartId = -1
    private var remoteVolumeAttached = false
    private var pauseRelaxJob: Job? = null

    private data class NotificationKey(
        val title: String,
        val deviceName: String,
        val isPlaying: Boolean,
        val isBuffering: Boolean,
        val canSeek: Boolean,
        val isScreenMirroring: Boolean
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()

        mediaSession = MediaSession(this, "CastlyCast").apply {
            setCallback(SessionCallback())
            setSessionActivity(openAppIntent())
            isActive = true
        }

        val initial = CastManager.sessionState.value
        promoteToForeground(initial, includeMediaProjection = false)
        acquireLocks()
        // El wake lock vence a las MAX_LOCK_MS: mientras el servicio vive se renueva, así una película
        // larga no se corta cuando el celular duerme (C-6)
        scope.launch {
            while (true) {
                delay(MAX_LOCK_MS / 2)
                if (CastManager.sessionState.value.isCasting) {
                    wakeLock?.takeIf { it.isHeld }?.acquire(MAX_LOCK_MS)
                }
            }
        }
        // Resguardo por si el servicio arranca sin llegar a castear (no quedar zombi con locks)
        scope.launch {
            delay(IDLE_STOP_MS)
            if (!sawCasting && !CastManager.sessionState.value.isCasting) stopSelfCleanly()
        }

        scope.launch {
            // Cambiar quién recibe los botones de volumen se nota en el acto, sin cortar el video
            combine(CastManager.phoneAudioState, AppSettings.volumeKeysControlTv) { _, _ -> }.collect {
                val current = CastManager.sessionState.value
                if (current.isCasting) updateSession(current)
            }
        }

        scope.launch {
            CastManager.sessionState.collect { state ->
                if (state.isCasting) {
                    sawCasting = true
                    LastTv.touch()
                } else if (sawCasting) {
                    pauseRelaxJob?.cancel()
                    pauseRelaxJob = null
                    stopSelfCleanly()
                    return@collect
                }
                if (state.isCasting && !state.isScreenMirroring && mediaProjectionActive) {
                    mediaProjectionActive = false
                    promoteToForeground(state, includeMediaProjection = false)
                }
                if (state.isPlaying || state.isBuffering || state.isScreenMirroring) {
                    pauseRelaxJob?.cancel()
                    pauseRelaxJob = null
                    ensureWifiLock()
                } else if (state.isCasting && pauseRelaxJob == null) {
                    pauseRelaxJob = scope.launch {
                        delay(PAUSE_WIFI_RELAX_MS)
                        val latest = CastManager.sessionState.value
                        if (latest.isCasting && !latest.isPlaying && !latest.isBuffering && !latest.isScreenMirroring) {
                            relaxWifiLock()
                        }
                    }
                }
                updateSession(state)
                val key = state.toKey()
                if (key != shownKey) {
                    shownKey = key
                    notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val wantsProjection = intent?.getBooleanExtra(EXTRA_MEDIA_PROJECTION, false) == true
        if (wantsProjection) {
            mediaProjectionActive = true
            sawCasting = true
            try {
                promoteToForeground(CastManager.sessionState.value, includeMediaProjection = true)
                projectionReady.complete(true)
            } catch (_: Exception) {
                mediaProjectionActive = false
                projectionReady.complete(false)
            }
        } else {
            // Si llega un arranque nuevo reutilizando la instancia mientras se cerraba el cast previo, resincronizar
            if (intent?.action == null) {
                sawCasting = CastManager.sessionState.value.isCasting
                if (!CastManager.sessionState.value.isScreenMirroring) mediaProjectionActive = false
            }
            // Cumple el contrato de startForegroundService incluso si llega sobre un servicio ya existente o cerrándose
            promoteToForeground(
                CastManager.sessionState.value,
                includeMediaProjection = mediaProjectionActive && CastManager.sessionState.value.isScreenMirroring
            )
        }
        if (intent?.action == null && started() && !CastManager.sessionState.value.isCasting) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }
        // Botones de la notificación en Android < 13 (desde 13 el sistema usa la MediaSession)
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> CastManager.togglePlayPause()
            ACTION_REWIND -> CastManager.skip(-CastManager.SKIP_MS)
            ACTION_FORWARD -> CastManager.skip(CastManager.SKIP_MS)
            ACTION_STOP -> CastManager.stop()
        }
        return START_NOT_STICKY // si el sistema mata el proceso, la sesión de cast ya no existe
    }

    private fun promoteToForeground(state: CastSessionState, includeMediaProjection: Boolean) {
        val notification = buildNotification(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        shownKey = state.toKey()
    }

    private fun stopSelfCleanly() {
        if (CastManager.sessionState.value.isCasting) return
        mediaProjectionActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (lastStartId > 0) stopSelfResult(lastStartId) else stopSelf()
    }

    override fun onDestroy() {
        projectionReady.complete(false)
        mediaProjectionActive = false
        scope.cancel()
        mediaSession.isActive = false
        mediaSession.release()
        releaseLocks()
        super.onDestroy()
    }

    private fun acquireLocks() {
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Castly:cast")
            .apply { setReferenceCounted(false); acquire(MAX_LOCK_MS) }
        @Suppress("DEPRECATION") // FULL_HIGH_PERF: el único modo que sigue activo con la pantalla apagada
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Castly:cast")
            .apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseLocks() {
        pauseRelaxJob?.cancel()
        pauseRelaxJob = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock = null
    }

    private fun ensureWifiLock() {
        wifiLock?.takeIf { !it.isHeld }?.acquire()
    }

    private fun relaxWifiLock() {
        wifiLock?.takeIf { it.isHeld }?.release()
    }

    private inner class SessionCallback : MediaSession.Callback() {
        override fun onPlay() {
            ensureWifiLock()
            CastManager.play()
        }
        override fun onPause() = CastManager.pause()
        override fun onStop() = CastManager.stop()
        override fun onSeekTo(pos: Long) = CastManager.seekTo(pos)
        override fun onRewind() = CastManager.skip(-CastManager.SKIP_MS)
        override fun onFastForward() = CastManager.skip(CastManager.SKIP_MS)
        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                ACTION_REWIND -> CastManager.skip(-CastManager.SKIP_MS)
                ACTION_FORWARD -> CastManager.skip(CastManager.SKIP_MS)
                ACTION_STOP -> CastManager.stop()
            }
        }
    }

    // ── MediaSession ─────────────────────────────────────────────────────────

    /** Volumen de la TV (0-100) para las teclas del celular y el control del sistema. */
    private val tvVolume = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, 50) {
        override fun onSetVolumeTo(volume: Int) {
            val v = volume.coerceIn(0, 100)
            currentVolume = v
            CastManager.setVolume(v)
        }

        override fun onAdjustVolume(direction: Int) {
            if (direction == 0) return
            onSetVolumeTo(currentVolume + direction * VOLUME_STEP)
        }
    }

    private fun updateSession(state: CastSessionState) {
        val vol = state.volume
        val useRemoteVolume = vol != null && !CastManager.phoneAudioState.value.enabled &&
            AppSettings.volumeKeysControlTv.value
        if (useRemoteVolume) {
            if (vol != tvVolume.currentVolume) tvVolume.currentVolume = vol
            if (!remoteVolumeAttached) {
                // Solo secuestra las teclas físicas cuando conocemos el volumen real del TV (evita saltar a 50)
                mediaSession.setPlaybackToRemote(tvVolume)
                remoteVolumeAttached = true
            }
        } else if (remoteVolumeAttached) {
            mediaSession.setPlaybackToLocal(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            remoteVolumeAttached = false
        }
        val playbackState = when {
            state.isBuffering -> PlaybackState.STATE_BUFFERING
            state.isScreenMirroring -> PlaybackState.STATE_PLAYING
            state.isPlaying -> PlaybackState.STATE_PLAYING
            state.isCasting -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_CONNECTING
        }
        var actions = if (state.isScreenMirroring) {
            PlaybackState.ACTION_STOP
        } else {
            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP
        }
        if (state.canSeek && !state.isScreenMirroring) {
            actions = actions or PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
        }

        val builder = PlaybackState.Builder()
            .setActions(actions)
            // Con velocidad 1 el sistema extrapola la posición entre los polls de cada segundo
            .setState(
                playbackState,
                if (state.canSeek && !state.isScreenMirroring) state.positionMs else PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (state.isPlaying && !state.isBuffering && !state.isScreenMirroring) 1f else 0f,
                SystemClock.elapsedRealtime()
            )
        // Android 13+ arma los botones del panel con estas acciones (en el orden en que se agregan)
        if (state.canSeek && !state.isScreenMirroring) {
            builder.addCustomAction(customAction(ACTION_REWIND, "-10 s", R.drawable.ic_notif_rewind))
            builder.addCustomAction(customAction(ACTION_FORWARD, "+10 s", R.drawable.ic_notif_forward))
        }
        builder.addCustomAction(customAction(ACTION_STOP, "Detener", R.drawable.ic_notif_stop))
        mediaSession.setPlaybackState(builder.build())

        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, state.titleOrDefault())
            .putString(MediaMetadata.METADATA_KEY_ARTIST, state.deviceLabel())
        // Sin duración (en vivo) el sistema no muestra barra de progreso
        if (state.canSeek && !state.isScreenMirroring && state.durationMs > 0) {
            metadata.putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs)
        }
        mediaSession.setMetadata(metadata.build())
    }

    private fun customAction(action: String, name: String, icon: Int) =
        PlaybackState.CustomAction.Builder(action, name, icon).build()

    // ── Notificación ─────────────────────────────────────────────────────────

    private fun buildNotification(state: CastSessionState): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_castly)  // propio y monocromo (UI-Icon)
            .setContentTitle(state.titleOrDefault())
            .setContentText(state.deviceLabel())
            .setContentIntent(openAppIntent())
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(true)

        val compact = mutableListOf<Int>()
        if (state.isScreenMirroring) {
            builder.addAction(action(R.drawable.ic_notif_stop, "Detener", ACTION_STOP))
            compact += 0
        } else {
            if (state.canSeek) {
                builder.addAction(action(R.drawable.ic_notif_rewind, "-10 s", ACTION_REWIND))
                compact += 0
            }
            compact += if (state.canSeek) 1 else 0
            builder.addAction(
                if (state.isPlaying) action(R.drawable.ic_notif_pause, "Pausar", ACTION_PLAY_PAUSE)
                else action(R.drawable.ic_notif_play, "Reproducir", ACTION_PLAY_PAUSE)
            )
            if (state.canSeek) {
                builder.addAction(action(R.drawable.ic_notif_forward, "+10 s", ACTION_FORWARD))
                compact += 2
            }
            builder.addAction(action(R.drawable.ic_notif_stop, "Detener", ACTION_STOP))
        }

        builder.setStyle(
            Notification.MediaStyle()
                .setMediaSession(mediaSession.sessionToken)
                .setShowActionsInCompactView(*compact.toIntArray())
        )
        return builder.build()
    }

    private fun action(icon: Int, title: String, intentAction: String): Notification.Action {
        val intent = Intent(this, CastPlaybackService::class.java).setAction(intentAction)
        val pending = PendingIntent.getService(
            this, intentAction.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), title, pending)
            .build()
    }

    private fun openAppIntent(): PendingIntent {
        // Trae la app al frente tal como estaba (no abre otra MainActivity encima)
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            ?: Intent()
        return PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun createNotificationChannel() {
        notificationManager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        val channel = NotificationChannel(CHANNEL_ID, "Reproducción en el TV", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Controles del video que se está casteando"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun CastSessionState.toKey() =
        NotificationKey(titleOrDefault(), deviceLabel(), isPlaying, isBuffering, canSeek, isScreenMirroring)

    private fun CastSessionState.titleOrDefault() = videoTitle ?: "Castly"

    private fun CastSessionState.deviceLabel() = when {
        !isCasting -> "Conectando con el TV…"
        isScreenMirroring && isBuffering -> "Conectando con ${deviceName ?: "el TV"}…"
        isScreenMirroring -> "Transmitiendo pantalla en ${deviceName ?: "el TV"}"
        isBuffering -> "Cargando en ${deviceName ?: "el TV"}…"
        else -> "En ${deviceName ?: "el TV"}"
    }

    companion object {
        const val EXTRA_MEDIA_PROJECTION = "com.personal.castly.cast.MEDIA_PROJECTION"

        @Volatile
        private var projectionReady: CompletableDeferred<Boolean> = CompletableDeferred()

        fun prepareMediaProjectionStart() {
            projectionReady = CompletableDeferred()
        }

        suspend fun awaitMediaProjectionReady(timeoutMs: Long = 5_000L): Boolean =
            withTimeoutOrNull(timeoutMs) { projectionReady.await() } == true

        /** Arranques pedidos que Android todavía no entregó, y si mientras tanto se pidió cortar. */
        private var pendingStarts = 0
        private var stopRequested = false

        fun start(context: Context, intent: Intent) {
            synchronized(this) { pendingStarts++; stopRequested = false }
            try {
                context.startForegroundService(intent)
            } catch (e: RuntimeException) {
                synchronized(this) { pendingStarts-- }
                throw e
            }
        }

        /**
         * Frenarlo antes de que alcance a mostrar su notificación hace que Android cierre la app
         * (ForegroundServiceDidNotStartInTime): en ese caso se cierra solo apenas arranca.
         */
        fun stop(context: Context) {
            synchronized(this) {
                if (pendingStarts > 0) { stopRequested = true; return }
            }
            context.stopService(Intent(context, CastPlaybackService::class.java))
        }

        /** Se entregó un arranque; true si era el último y ya se había pedido cortar. */
        private fun started(): Boolean = synchronized(this) {
            if (pendingStarts > 0) pendingStarts--
            (pendingStarts == 0 && stopRequested).also { if (it) stopRequested = false }
        }

        /** Lo que sube o baja cada toque de la tecla de volumen. */
        private const val VOLUME_STEP = 5

        private const val NOTIFICATION_ID = 1
        private const val IDLE_STOP_MS = 5_000L
        /** Tiempo en pausa tras el cual se relaja el Wi-Fi Lock hasta que el usuario reanude. */
        private const val PAUSE_WIFI_RELAX_MS = 120_000L
        /** Tope de seguridad por si el servicio nunca se cierra; alcanza para una película o un partido largos. */
        private const val MAX_LOCK_MS = 4 * 60 * 60 * 1000L
        private const val CHANNEL_ID = "cast_playback"
        private const val LEGACY_CHANNEL_ID = "ProxyChannel"
        private const val ACTION_PLAY_PAUSE = "com.personal.castly.cast.PLAY_PAUSE"
        private const val ACTION_REWIND = "com.personal.castly.cast.REWIND"
        private const val ACTION_FORWARD = "com.personal.castly.cast.FORWARD"
        private const val ACTION_STOP = "com.personal.castly.cast.STOP"
    }
}
