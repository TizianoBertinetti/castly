package com.personal.castly.cast

import com.personal.castly.R
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Mantiene vivo el proceso (y el servidor del stream) mientras se castea, y muestra los
 * controles del TV en la notificación, la pantalla de bloqueo y el panel multimedia.
 *
 * El celular es el servidor del video: con la pantalla apagada el CPU se duerme y el Wi-Fi entra
 * en ahorro de energía, y el TV se queda sin datos (sobre todo en vivo, que recarga el playlist
 * cada pocos segundos). Por eso el servicio retiene un wake lock y un Wi-Fi lock mientras existe.
 * El servidor lo apaga CastManager, no este servicio.
 *
 * La MediaSession es local y no reproduce audio en el celular: los botones físicos de volumen
 * siguen controlando el volumen del celular, nunca el del TV.
 */
class CastPlaybackService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var mediaSession: MediaSession
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** Lo que se ve en la notificación: se re-publica solo si cambia (la posición va por PlaybackState). */
    private var shownKey: NotificationKey? = null

    private data class NotificationKey(
        val title: String,
        val deviceName: String,
        val isPlaying: Boolean,
        val isBuffering: Boolean,
        val canSeek: Boolean
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()

        mediaSession = MediaSession(this, "CastlyCast").apply {
            setCallback(SessionCallback())
            setSessionActivity(openAppIntent())
            // Las teclas de volumen del celular manejan el volumen de la TV mientras dura el cast (UI-Vol)
            setPlaybackToRemote(tvVolume)
            isActive = true
        }

        val initial = CastManager.sessionState.value
        val notification = buildNotification(initial)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        acquireLocks()
        // El wake lock vence a las MAX_LOCK_MS: mientras el servicio vive se renueva, así una película
        // larga no se corta cuando el celular duerme (C-6)
        scope.launch {
            while (true) {
                delay(MAX_LOCK_MS / 2)
                wakeLock?.acquire(MAX_LOCK_MS)
            }
        }

        scope.launch {
            CastManager.sessionState.collect { state ->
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
        // Botones de la notificación en Android < 13 (desde 13 el sistema usa la MediaSession)
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlayPause()
            ACTION_REWIND -> CastManager.skip(-CastManager.SKIP_MS)
            ACTION_FORWARD -> CastManager.skip(CastManager.SKIP_MS)
            ACTION_STOP -> CastManager.stop()
        }
        return START_NOT_STICKY // si el sistema mata el proceso, la sesión de cast ya no existe
    }

    override fun onDestroy() {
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
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock = null
    }

    private fun togglePlayPause() {
        if (CastManager.sessionState.value.isPlaying) CastManager.pause() else CastManager.play()
    }

    private inner class SessionCallback : MediaSession.Callback() {
        override fun onPlay() = CastManager.play()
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
        state.volume?.let { if (it != tvVolume.currentVolume) tvVolume.currentVolume = it }
        val playbackState = when {
            state.isBuffering -> PlaybackState.STATE_BUFFERING
            state.isPlaying -> PlaybackState.STATE_PLAYING
            state.isCasting -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_CONNECTING
        }
        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP
        if (state.canSeek) {
            actions = actions or PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
        }

        val builder = PlaybackState.Builder()
            .setActions(actions)
            // Con velocidad 1 el sistema extrapola la posición entre los polls de cada segundo
            .setState(
                playbackState,
                if (state.canSeek) state.positionMs else PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (state.isPlaying && !state.isBuffering) 1f else 0f,
                SystemClock.elapsedRealtime()
            )
        // Android 13+ arma los botones del panel con estas acciones (en el orden en que se agregan)
        if (state.canSeek) {
            builder.addCustomAction(customAction(ACTION_REWIND, "-10 s", R.drawable.ic_notif_rewind))
            builder.addCustomAction(customAction(ACTION_FORWARD, "+10 s", R.drawable.ic_notif_forward))
        }
        builder.addCustomAction(customAction(ACTION_STOP, "Detener", R.drawable.ic_notif_stop))
        mediaSession.setPlaybackState(builder.build())

        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, state.titleOrDefault())
            .putString(MediaMetadata.METADATA_KEY_ARTIST, state.deviceLabel())
        // Sin duración (en vivo) el sistema no muestra barra de progreso
        if (state.canSeek && state.durationMs > 0) {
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
        NotificationKey(titleOrDefault(), deviceLabel(), isPlaying, isBuffering, canSeek)

    private fun CastSessionState.titleOrDefault() = videoTitle ?: "Castly"

    private fun CastSessionState.deviceLabel() = when {
        !isCasting -> "Conectando con el TV…"
        isBuffering -> "Cargando en ${deviceName ?: "el TV"}…"
        else -> "En ${deviceName ?: "el TV"}"
    }

    companion object {
        /** Lo que sube o baja cada toque de la tecla de volumen. */
        private const val VOLUME_STEP = 5

        private const val NOTIFICATION_ID = 1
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
