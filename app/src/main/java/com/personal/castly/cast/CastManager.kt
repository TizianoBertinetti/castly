package com.personal.castly.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import android.webkit.CookieManager
import android.widget.Toast
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.LocalMediaReader
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.PairingInfo
import com.personal.castly.core.stream.ScreenMirrorHub
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.StreamStats
import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.core.stream.WebAspectFit
import com.personal.castly.core.stream.WebReceiverDisplayPrefs
import com.personal.castly.core.stream.WebReceiverHub
import com.personal.castly.core.stream.WebReceiverState
import com.personal.castly.core.stream.WebSubtitleBackground
import com.personal.castly.core.stream.WebSubtitleColor
import com.personal.castly.core.stream.WebSubtitleSize
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.CastHistoryEntry
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.settings.EpisodeSupport
import com.personal.castly.ui.browser.EpisodePageLoader
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.data.history.SeriesChoices
import com.personal.castly.data.history.SiteHealth
import com.personal.castly.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Vence en [endMs]; [durationMs] es lo que se eligió. */
data class SleepTimer(val endMs: Long, val durationMs: Long)

/** Estado actual de la reproducción en la TV (lo que reporta el TV, no lo que pedimos). */
data class CastSessionState(
    val isCasting: Boolean = false,
    val deviceName: String? = null,
    val videoTitle: String? = null,
    val isPlaying: Boolean = false,
    /** El TV está abriendo el video o rearmando el stream tras un seek. */
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    /** false en vivo: no hay a dónde saltar. */
    val canSeek: Boolean = false,
    /** 0-100, null si el TV no expone RenderingControl. */
    val volume: Int? = null,
    val isMuted: Boolean = false,
    /** Apagado automático por tiempo; null si está apagado. */
    val sleepTimer: SleepTimer? = null,
    /** Si está activo apagar automáticamente al terminar el video actual (sin avanzar la cola). */
    val sleepAfterCurrent: Boolean = false,
    val error: String? = null,
    /** Calidad que está recibiendo el TV (720 = 720p); null si no se sabe (un MP4 suelto). */
    val quality: Int? = null,
    /** El video siguió desde donde se había dejado: desde qué punto (para ofrecer volver al principio). */
    val resumedFromMs: Long? = null,
    /** Título del video anterior al tocar Siguiente (se recuerda por 3 minutos para poder volver). */
    val previousVideoTitle: String? = null,
    /** Minuto exacto en que había quedado el video anterior al cambiar al siguiente. */
    val previousVideoPositionMs: Long = 0L,
    /** Instante (epoch ms) hasta el que sigue disponible el botón Anterior. */
    val previousVideoExpiresAtMs: Long? = null,
    /** true cuando se está transmitiendo la pantalla del teléfono en vivo por MediaProjection. */
    val isScreenMirroring: Boolean = false,
    /** true cuando el destino activo es el receptor web local (`/tv`). */
    val isWebReceiver: Boolean = false,
    /** true cuando el stream actual es una transmisión en vivo (HLS sin ENDLIST, WebSocket o espejo). */
    val isLive: Boolean = false,
    /** Ventana DVR retrocedible en vivo (ms); 0 si el vivo no admite retroceder. */
    val liveDvrMs: Long = 0L,
    /** Cuántos ms detrás del borde en vivo está reproduciendo ahora (`0` = en vivo). */
    val liveBehindMs: Long = 0L,
    /** La página del video enlaza al próximo capítulo: "Siguiente" anda aunque la cola esté vacía. */
    val hasNextEpisode: Boolean = false
)

/** Un cast que salió mal: qué decirle al usuario, el informe de diagnóstico y si puede reintentarse. */
data class CastFailure(val title: String, val advice: String, val report: String, val canRetry: Boolean = false)

/**
 * Fachada pública de casteo a TVs por DLNA/UPnP: descubre TVs en la red local y delega la
 * preparación de streams ([CastStreamPreparer]), el ciclo de sesión ([CastSessionEngine]) y la
 * persistencia de informes ([CastReportStore]).
 */
object CastManager {

    private const val TAG = "CastManager"
    /** Salto de los botones -10s / +10s (control remoto y notificación). */
    const val SKIP_MS = 10_000L
    private val WEB_RECEIVER_ASSETS = setOf("index.html", "style.css", "receiver.js", "mpegts.js")

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var screenMirrorController: ScreenMirrorController? = null

    @Volatile
    private var lastUsedWasWebReceiver: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val reportStore = CastReportStore(
        filesDirProvider = { appContext?.filesDir },
        phoneInfoProvider = { appContext?.let(::phoneInfo).orEmpty() }
    )

    private val preparer = CastStreamPreparer(
        backend = DefaultStreamBackend(
            cookieProvider = { { url -> CookieManager.getInstance().getCookie(url) } },
            localSubtitleReader = { uri -> appContext?.let { LocalMediaReader.readSubtitleCues(it, uri) } },
            localFileOpener = { uri -> appContext?.let { LocalMediaReader.openMediaSource(it, uri) } }
        )
    )

    private val env = AndroidCastEnvironment()
    private val engine = CastSessionEngine(env, scope)

    val sessionState: StateFlow<CastSessionState> = engine.sessionState
    /** El último cast que falló, hasta que el usuario cierra el aviso. */
    val failure: StateFlow<CastFailure?> = engine.failure
    /** Calidades y audios que ofrece el video actual (para el control remoto). */
    val options: StateFlow<StreamOptions> = engine.options
    val choice: StateFlow<StreamChoice> = engine.choice
    /** Estado actual del receptor web local (emparejamiento activo y navegador conectado). */
    val webReceiverState: StateFlow<WebReceiverState> = WebReceiverHub.state
    /** Preferencias visuales y de velocidad vigentes del receptor web. */
    val webDisplayPrefs: StateFlow<WebReceiverDisplayPrefs> = WebReceiverHub.displayPrefs
    /** Estado del audio reproducido en el celular / dispositivo Bluetooth sincronizado con el TV. */
    val phoneAudioState: StateFlow<PhoneAudioState> = PhoneAudioSync.state

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        LanNetwork.init(app)
        PhoneAudioSync.init(app)
        AndroidTvRemoteController.init(app)
        WebReceiverHub.initDisplayPrefs(AppSettings.webDisplayPrefs())
        MediaStreamServer.assetProvider = { name ->
            if (name !in WEB_RECEIVER_ASSETS) null
            else runCatching {
                app.assets.open("web_receiver/$name").use { it.readBytes() }
            }.getOrNull()
        }
        WebReceiverHub.onAutoIdle = {
            if (!engine.sessionState.value.isCasting && !WebReceiverHub.keepServerAlive()) {
                MediaStreamServer.stop()
            }
        }
    }

    /** Ajusta la velocidad de reproducción en el navegador receptor conectado (`0.75x`..`2x`). */
    fun setWebPlaybackRate(rate: Float) {
        WebReceiverHub.setPlaybackRate(rate)
    }

    /** Activa o desactiva el audio en el celular/Bluetooth (silenciando el TV automáticamente). */
    fun setPhoneAudioEnabled(enabled: Boolean) = PhoneAudioSync.setEnabled(enabled)

    /** Ajusta el desfase de sincronización del audio por celular/Bluetooth en milisegundos. */
    fun adjustPhoneAudioOffset(deltaMs: Long) = PhoneAudioSync.adjustOffset(deltaMs)

    fun resetPhoneAudioOffset() = PhoneAudioSync.resetOffset()

    /** Ajusta el encuadre del video en el navegador receptor conectado y lo guarda en preferencias. */
    fun setWebAspectFit(aspectFit: WebAspectFit) {
        val current = WebReceiverHub.displayPrefs.value
        AppSettings.setWebDisplayPrefs(
            aspectFit = aspectFit,
            subtitleSize = current.subtitleSize,
            subtitleColor = current.subtitleColor,
            subtitleBackground = current.subtitleBackground
        )
        WebReceiverHub.setDisplayPrefs(
            aspectFit = aspectFit,
            subtitleSize = current.subtitleSize,
            subtitleColor = current.subtitleColor,
            subtitleBackground = current.subtitleBackground
        )
    }

    /** Ajusta el estilo en vivo de los subtítulos WebVTT en el navegador receptor y lo persiste. */
    fun setWebSubtitleStyle(
        subtitleSize: WebSubtitleSize = WebReceiverHub.displayPrefs.value.subtitleSize,
        subtitleColor: WebSubtitleColor = WebReceiverHub.displayPrefs.value.subtitleColor,
        subtitleBackground: WebSubtitleBackground = WebReceiverHub.displayPrefs.value.subtitleBackground
    ) {
        val currentFit = WebReceiverHub.displayPrefs.value.aspectFit
        AppSettings.setWebDisplayPrefs(currentFit, subtitleSize, subtitleColor, subtitleBackground)
        WebReceiverHub.setDisplayPrefs(currentFit, subtitleSize, subtitleColor, subtitleBackground)
    }

    /** Busca un dispositivo destino por su id: navegador web, Chromecast o TV DLNA. */
    fun getDevice(id: String): DiscoveredDevice? =
        WebReceiverController.deviceById(id) ?: ChromecastDiscovery.getDevice(id) ?: SsdpDiscovery.getDevice(id)

    /** Abre el servidor HTTP local y genera un QR + PIN de 4 dígitos para vincular un navegador en la LAN. */
    fun openWebReceiverPairing(): PairingInfo? {
        if (appContext == null || LanNetwork.current() == null) return null
        val port = MediaStreamServer.start(UpstreamClient(publicOnly = true) { url -> CookieManager.getInstance().getCookie(url) })
        val ip = MediaStreamServer.localIpAddress() ?: run {
            if (!engine.sessionState.value.isCasting && !WebReceiverHub.keepServerAlive()) {
                MediaStreamServer.stop()
            }
            return null
        }
        return WebReceiverHub.openPairing(ip, port)
    }

    /** Cierra la ventana de vinculación web y apaga el servidor HTTP si no queda uso activo. */
    /** De a una y en orden: el cierre no depende de la hoja, que se va antes, ni se cruza con «Nuevo código». */
    private val pairingDispatcher = Dispatchers.IO.limitedParallelism(1)

    fun openWebReceiverPairing(onReady: (PairingInfo?) -> Unit) {
        scope.launch(pairingDispatcher) {
            val info = openWebReceiverPairing()
            withContext(Dispatchers.Main) { onReady(info) }
        }
    }

    fun closeWebReceiverPairingLater() {
        scope.launch(pairingDispatcher) { closeWebReceiverPairing() }
    }

    fun closeWebReceiverPairing() {
        WebReceiverHub.closePairing()
        if (!engine.sessionState.value.isCasting && !WebReceiverHub.keepServerAlive()) {
            MediaStreamServer.stop()
        }
    }

    /** Desconecta el navegador web receptor y detiene el cast si estaba reproduciendo en él. */
    fun disconnectWebReceiver() {
        val webActive = engine.sessionState.value.isCasting && lastUsedWasWebReceiver
        WebReceiverHub.disconnect(sendCommand = true)
        if (webActive) {
            engine.stop()
        } else if (!engine.sessionState.value.isCasting && !WebReceiverHub.keepServerAlive()) {
            MediaStreamServer.stop()
        }
    }

    /** Limpia una sesión web que dejó de responder y apaga el servidor si quedó libre. */
    fun pruneWebReceiverIfExpired() {
        if (WebReceiverHub.pruneIfExpired() &&
            !engine.sessionState.value.isCasting &&
            !WebReceiverHub.keepServerAlive()
        ) {
            MediaStreamServer.stop()
        }
    }

    /**
     * Busca TVs DLNA y dispositivos Google Cast/Chromecast en paralelo en el Wi-Fi. [onUpdate] se
     * llama en el hilo principal a medida que aparece cada equipo y al final con searching = false.
     */
    fun startDiscovery(onUpdate: (devices: List<DiscoveredDevice>, searching: Boolean) -> Unit) {
        val context = appContext ?: return
        scope.launch {
            val known = AppSettings.knownTvLocations()
            val merged = ConcurrentHashMap<String, DiscoveredDevice>()
            fun emitMerged(stillSearching: Boolean) {
                val sorted = merged.values.sortedBy { it.friendlyName.lowercase() }
                scope.launch(Dispatchers.Main) { onUpdate(sorted, stillSearching) }
            }
            try {
                coroutineScope {
                    launch {
                        runCatching {
                            SsdpDiscovery.search(context, known) { partial ->
                                partial.forEach { merged[it.id] = it }
                                emitMerged(stillSearching = true)
                            }
                        }.onFailure { e ->
                            Log.e(TAG, "Error buscando TVs DLNA: ${e.message}")
                        }.getOrDefault(emptyList()).forEach { merged[it.id] = it }
                    }
                    launch {
                        runCatching {
                            ChromecastDiscovery.search(context, known) { partial ->
                                partial.forEach { merged[it.id] = it }
                                emitMerged(stillSearching = true)
                            }
                        }.onFailure { e ->
                            Log.e(TAG, "Error buscando Chromecast: ${e.message}")
                        }.getOrDefault(emptyList()).forEach { merged[it.id] = it }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error buscando TVs: ${e.message}")
            }
            val finalSorted = merged.values.sortedBy { it.friendlyName.lowercase() }
            withContext(Dispatchers.Main) { onUpdate(finalSorted, false) }
        }
    }

    /**
     * Lanza [castTo] en el scope del manager: sobrevive a que la UI que lo pidió se cierre.
     * @param choice calidad/audio elegidos en la hoja; null = lo guardado para esa TV.
     */
    fun startCast(device: DiscoveredDevice, video: VideoUrl, choice: StreamChoice? = null) {
        if (appContext == null) return
        lastUsedWasWebReceiver = WebReceiverController.isWebReceiver(device)
        LastTv.use(device.locationUrl, device.friendlyName)
        engine.startCast(device, video, choice)
    }

    /** Inicia la transmisión en vivo de la pantalla del teléfono hacia [device] usando [MediaProjection]. */
    fun startScreenMirror(
        device: DiscoveredDevice,
        resultCode: Int,
        data: Intent,
        config: ScreenMirrorConfig = ScreenMirrorConfig()
    ) {
        val context = appContext ?: return
        lastUsedWasWebReceiver = WebReceiverController.isWebReceiver(device)
        LastTv.use(device.locationUrl, device.friendlyName)
        engine.startScreenMirror(device, "Pantalla del teléfono", config.maxHeight) { onSystemStop ->
            CastPlaybackService.prepareMediaProjectionStart()
            try {
                CastPlaybackService.start(
                    context, Intent(context, CastPlaybackService::class.java)
                        .putExtra(CastPlaybackService.EXTRA_MEDIA_PROJECTION, true)
                )
            } catch (e: Exception) {
                throw java.io.IOException("No se pudo iniciar el servicio de transmisión: ${e.message}")
            }
            if (!CastPlaybackService.awaitMediaProjectionReady()) {
                throw java.io.IOException("El sistema no autorizó la captura en primer plano")
            }
            val hub = ScreenMirrorHub()
            val controller = ScreenMirrorController(context, hub, config) {
                scope.launch { onSystemStop() }
            }
            screenMirrorController?.stop()
            screenMirrorController = controller
            try {
                controller.start(resultCode, data)
            } catch (t: Throwable) {
                screenMirrorController = null
                controller.stop()
                throw t
            }
            hub
        }
    }

    fun currentCastVideo(): VideoUrl? = engine.currentCastVideo()

    /** El TV al que se está mandando ahora (null si no hay cast activo). */
    fun currentDevice(): DiscoveredDevice? = engine.currentDevice()

    fun retryLastCast() {
        if (appContext == null) return
        engine.retryLastCast()
    }

    /** Lo guardado para la serie de [video]; si no hay, la calidad de esa TV y el último idioma de audio. */
    fun savedChoiceFor(device: DiscoveredDevice?, video: VideoUrl? = null): StreamChoice =
        savedChoice(device?.locationUrl, video)

    private fun savedChoice(tvLocation: String?, video: VideoUrl?): StreamChoice {
        val quality = AppSettings.qualityFor(tvLocation)
        val choice = SeriesChoices.choiceFor(video, tvLocation, quality)
            ?: StreamChoice(maxHeight = quality, audioKey = AppSettings.audioKey())
        return choice.copy(conversion = if (canConvertFor(tvLocation)) AppSettings.conversionFor(tvLocation) else Conversion.NONE)
    }

    /** Solo para TVs DLNA: un Chromecast y el navegador piden el video por partes y ya muestran los subtítulos. */
    fun canConvertFor(tvLocation: String?): Boolean =
        tvLocation != null && !WebReceiverController.isWebReceiverLocation(tvLocation) &&
            !ChromecastController.isChromecastLocation(tvLocation)

    fun canConvertForCurrentTv(): Boolean = canConvertFor(engine.currentTvLocation)

    /** Anota si la página anduvo. Sin internet en el celular no se sabe: ese envío no cuenta. */
    private fun recordSite(report: CastReport) {
        if (report.reachedPlaying) SiteHealth.record(report.video.pageUrl, worked = true)
        else if (report.siteFault && hasInternet()) SiteHealth.record(report.video.pageUrl, worked = false)
    }

    private fun hasInternet(): Boolean {
        val connectivity = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun siteWarningFor(video: VideoUrl): String? {
        val host = SiteHealth.hostOf(video.pageUrl) ?: return null
        val site = SiteHealth.mostUsed(Int.MAX_VALUE).firstOrNull { it.host == host && it.broken } ?: return null
        return "Ojo: los últimos ${site.failsInARow} envíos desde $host fallaron, y antes andaba. " +
            "Puede que el sitio haya cambiado: probá con otro mientras tanto."
    }

    /** Guarda lo que eligió el usuario para esa TV, y para los próximos capítulos de la misma serie. */
    fun rememberChoice(device: DiscoveredDevice, video: VideoUrl?, choice: StreamChoice) {
        AppSettings.setQualityFor(device.locationUrl, choice.maxHeight)
        AppSettings.setAudioKey(choice.audioKey)
        if (canConvertFor(device.locationUrl)) AppSettings.setConversionFor(device.locationUrl, choice.conversion)
        if (video != null) SeriesChoices.remember(video, device.locationUrl, choice)
    }

    /** La calidad guardada para la última TV usada (para mostrar en la hoja antes de elegir TV). */
    fun savedChoiceForLastTv(video: VideoUrl? = null): StreamChoice {
        val location = if (lastUsedWasWebReceiver) {
            WebReceiverController.WEB_LOCATION_URL
        } else {
            AppSettings.knownTvLocations().firstOrNull()
        }
        return savedChoice(location, video)
    }

    /**
     * Qué se puede elegir para este video (calidades, audios, subtítulos). En un HLS hay que bajar el
     * master; en YouTube ya lo sabe el resolver. Llamar desde IO.
     */
    fun probeOptions(video: VideoUrl): StreamOptions {
        val context = appContext ?: return StreamOptions()
        return preparer.probeOptions(video, BrowserIdentity.userAgent(context))
    }

    /**
     * Como [probeOptions], pero si el video viene de historial o cola sin pistas resueltas
     * (p. ej. Vimeo), resuelve la página para mostrar calidades y audios en [CastDeviceSheet].
     */
    suspend fun probeOptionsForSheet(video: VideoUrl): StreamOptions {
        val context = appContext ?: return StreamOptions()
        return preparer.probeOptionsForSheet(video, BrowserIdentity.userAgent(context))
    }

    /** Headers de origen para preview local (User-Agent, Referer, Origin y los capturados del stream). */
    fun upstreamHeadersForPreview(video: VideoUrl): Map<String, String> =
        appContext?.let { preparer.upstreamHeaders(BrowserIdentity.userAgent(it), video) } ?: video.headers

    /** Verifica conectividad, HTTP y opciones disponibles de un stream para el menú del navegador. */
    fun probeStreamSummary(video: VideoUrl): String {
        if (video.type == StreamType.WEBSOCKET) return "Stream en vivo por WebSocket"
        if (video.url.startsWith("content://", ignoreCase = true) || video.url.startsWith("file://", ignoreCase = true)) {
            return "Archivo local del teléfono"
        }
        val context = appContext ?: return "Sin contexto de aplicación"
        val ua = BrowserIdentity.userAgent(context)
        val headers = preparer.upstreamHeaders(ua, video)
        val client = UpstreamClient(publicOnly = true) { url -> CookieManager.getInstance().getCookie(url) }
        return try {
            var sizeBytes: Long? = null
            if (video.split == null) {
                client.execute(video.url, headers, "bytes=0-1023", 10_000L).use { resp ->
                    if (!resp.isSuccessful) return "Error: HTTP ${resp.code}"
                    val cr = resp.header("Content-Range")
                    sizeBytes = cr?.substringAfter('/')?.toLongOrNull()
                        ?: if (resp.code == 200) resp.header("Content-Length")?.toLongOrNull() else null
                }
            }
            val opts = preparer.probeOptions(video, ua)
            val parts = buildList {
                add("Disponible")
                if (opts.heights.isNotEmpty()) add(opts.heights.take(3).joinToString(", ") { "${it}p" })
                if (opts.audios.size > 1) add("${opts.audios.size} audios")
                val subCount = maxOf(opts.subtitles.size, if (opts.hasSpanishSubtitles) 1 else 0)
                if (subCount > 0) add("$subCount sub(s)")
                if (opts.heights.isEmpty() && sizeBytes != null && sizeBytes > 0L) {
                    val mb = sizeBytes / (1024.0 * 1024.0)
                    add(if (mb >= 1.0) String.format(java.util.Locale.ROOT, "%.1f MB", mb) else "${sizeBytes / 1024L} KB")
                }
            }
            if (parts.size == 1) "Disponible · ${video.type.name}" else parts.joinToString(" · ")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            "Error: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * La TV elegida en este uso de la app ([LastTv]), si contesta ahora (vence a los 30 min sin
     * usarla o al cerrar la app). null si no hay, venció o está apagada.
     */
    fun lastTvIfReachable(): DiscoveredDevice? {
        pruneWebReceiverIfExpired()
        val chosen = LastTv.current() ?: return null
        val location = chosen.location
        if (WebReceiverController.isWebReceiverLocation(location)) {
            return WebReceiverController.activeDevice()
        }
        return if (ChromecastController.isChromecastLocation(location)) {
            ChromecastDiscovery.probeKnown(location)
        } else {
            SsdpDiscovery.describe(location, null)
        }
    }

    /**
     * Vuelve a mandar un video del historial. De YouTube, VK y compañía se saca el stream de nuevo
     * (el de antes ya venció); del resto se prueba el mismo enlace.
     */
    fun startRecast(device: DiscoveredDevice, entry: CastHistoryEntry, fromStart: Boolean = false, choice: StreamChoice? = null) {
        if (appContext == null) return
        lastUsedWasWebReceiver = WebReceiverController.isWebReceiver(device)
        LastTv.use(device.locationUrl, device.friendlyName)
        engine.startRecast(device, entry.toVideoUrl(), fromStart, choice)
    }

    /** Inicia un video tomado de la cola persistida renovando URL si proviene de un resolver. */
    fun startQueued(device: DiscoveredDevice, video: VideoUrl, choice: StreamChoice? = null) {
        if (appContext == null) return
        lastUsedWasWebReceiver = WebReceiverController.isWebReceiver(device)
        LastTv.use(device.locationUrl, device.friendlyName)
        engine.startRecast(device, video, fromStart = false, choice = choice)
    }

    /** Pasa al próximo de la cola, o al próximo capítulo, ahora (botón "Siguiente" del control remoto). */
    fun playNext() = engine.playNext()

    /** El navegador encontró el próximo capítulo de [pageUrl], que puede ser lo que se está viendo. */
    fun onNextEpisodeFound(pageUrl: String, nextPage: String) = engine.onNextEpisodeFound(pageUrl, nextPage)

    /** Vuelve al video anterior guardado temporalmente (hasta 3 minutos después de cambiar). */
    fun playPrevious() = engine.playPrevious()

    /** Saca un video específico de la cola y lo reproduce enseguida en el TV actual. */
    fun playFromQueue(video: VideoUrl) = engine.playFromQueue(video)

    /**
     * Envía el video al TV.
     *
     * Como Web Video Cast ("Route video through phone"), el TV nunca recibe la URL original:
     * - HLS: se convierte en el celular a un stream MPEG-TS continuo (video/mpeg), porque
     *   muchos TVs no tienen perfiles HLS y rechazan application/vnd.apple.mpegurl (error 714).
     * - MP4: se sirve por proxy con Range, inyectando Referer/Cookie y evitando HTTPS en el TV.
     */
    suspend fun castTo(
        device: DiscoveredDevice,
        video: VideoUrl,
        choice: StreamChoice? = null,
        /** Desde dónde (0 = el principio); null = donde se había dejado, si ya se vio un pedazo. */
        startMs: Long? = null
    ) {
        if (appContext == null) return
        lastUsedWasWebReceiver = WebReceiverController.isWebReceiver(device)
        engine.castTo(device, video, choice, startMs)
    }

    /** Siguió donde se había dejado pero el usuario lo quiere desde el principio. */
    fun restartFromBeginning() = engine.restartFromBeginning()

    /**
     * El usuario cambió la calidad, el audio o los subtítulos en el control remoto: se rearma el
     * stream desde donde iba. La calidad queda guardada para esa TV y el audio para todos los videos.
     */
    fun changeChoice(choice: StreamChoice) = engine.changeChoice(choice)

    fun dismissFailure() = engine.dismissFailure()

    /** El informe del cast en curso o del último (aunque la app se haya cerrado); null si nunca se casteó. */
    fun reportText(): String? = reportStore.text()

    /** "Borrar datos de navegación": el informe lleva la página y el video. Cierra también el aviso de error que lo tiene. */
    fun clearReport() {
        engine.dismissFailure()
        reportStore.clear()
    }

    fun stop() = engine.stop()

    fun play() = engine.play()

    fun pause() = engine.pause()

    /**
     * Seek. En MP4 el TV salta solo (Seek REL_TIME + Range). En HLS el stream TS continuo no
     * tiene largo, así que rearmamos un stream nuevo desde el segmento pedido y se lo
     * volvemos a mandar al TV (Stop + SetAVTransportURI + Play).
     */
    /** Pausa o sigue; sin nada en la tele no hace nada. */
    fun togglePlayPause() {
        val state = sessionState.value
        if (!state.isCasting || state.isScreenMirroring) return
        if (state.isPlaying) pause() else play()
    }

    fun seekTo(positionMs: Long, debounceMs: Long = 0L) = engine.seekTo(positionMs, debounceMs)

    /** Saltos relativos de los botones -10s / +10s (en VOD y en vivos con DVR). */
    fun skip(deltaMs: Long) = engine.skip(deltaMs)

    /** Retrocede o adelanta dentro de la ventana DVR de un vivo (`behindMs = 0` = borde en vivo). */
    fun seekLiveBehind(behindMs: Long, debounceMs: Long = 0L) = engine.seekLiveBehind(behindMs, debounceMs)

    /** Vuelve al borde en vivo de la transmisión actual. */
    fun goLive() = engine.goLive()

    /** Volumen absoluto 0-100 desde la barra; se puede llamar en cada movimiento del dedo. */
    fun setVolume(level: Int) = engine.setVolume(level)

    fun toggleMute() = engine.toggleMute()

    fun setMuted(muted: Boolean, forPhoneAudio: Boolean = false) = engine.setMuted(muted, forPhoneAudio)

    fun setSleepTimerMinutes(minutes: Int?) = engine.setSleepTimerMinutes(minutes)

    fun setSleepAfterCurrentVideo() = engine.setSleepAfterCurrentVideo()

    private fun showMessage(message: String) {
        val context = appContext ?: return
        scope.launch(Dispatchers.Main) { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    private class AndroidCastEnvironment : CastEnvironment {
        override suspend fun mimeTypesFor(device: DiscoveredDevice, candidates: List<String>) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.mimeTypesFor(candidates)
            ChromecastController.isChromecast(device) -> ChromecastController.mimeTypesFor(candidates)
            else -> DlnaController.mimeTypesFor(device, candidates)
        }

        override fun knownProtocolInfo(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.knownProtocolInfo()
            ChromecastController.isChromecast(device) -> ChromecastController.knownProtocolInfo(device)
            else -> DlnaController.knownProtocolInfo(device)
        }

        override suspend fun cast(
            device: DiscoveredDevice,
            streamUrl: String,
            title: String,
            mimeTypes: List<String>,
            seekable: Boolean,
            subtitlesUrl: String?,
            trace: (String) -> Unit,
            onMimeSelected: (String) -> Unit
        ) = when {
            WebReceiverController.isWebReceiver(device) ->
                WebReceiverController.cast(device, streamUrl, title, mimeTypes, seekable, subtitlesUrl, trace, onMimeSelected)
            ChromecastController.isChromecast(device) ->
                ChromecastController.cast(device, streamUrl, title, mimeTypes, seekable, subtitlesUrl, trace, onMimeSelected)
            else ->
                DlnaController.cast(device, streamUrl, title, mimeTypes, seekable, subtitlesUrl, trace, onMimeSelected)
        }

        override suspend fun getTransportInfo(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.getTransportInfo()
            ChromecastController.isChromecast(device) -> ChromecastController.getTransportInfo(device)
            else -> DlnaController.getTransportInfo(device)
        }

        override suspend fun getPositionInfo(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.getPositionInfo()
            ChromecastController.isChromecast(device) -> ChromecastController.getPositionInfo(device)
            else -> DlnaController.getPositionInfo(device)
        }

        override suspend fun getVolume(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.getVolume()
            ChromecastController.isChromecast(device) -> ChromecastController.getVolume(device)
            else -> DlnaController.getVolume(device)
        }

        override suspend fun setVolume(device: DiscoveredDevice, level: Int) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.setVolume(level)
            ChromecastController.isChromecast(device) -> ChromecastController.setVolume(device, level)
            else -> DlnaController.setVolume(device, level)
        }

        override suspend fun getMute(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.getMute()
            ChromecastController.isChromecast(device) -> ChromecastController.getMute(device)
            else -> DlnaController.getMute(device)
        }

        override suspend fun setMute(device: DiscoveredDevice, muted: Boolean) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.setMute(muted)
            ChromecastController.isChromecast(device) -> ChromecastController.setMute(device, muted)
            else -> DlnaController.setMute(device, muted)
        }

        override suspend fun play(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.play()
            ChromecastController.isChromecast(device) -> ChromecastController.play(device)
            else -> DlnaController.play(device)
        }

        override suspend fun pause(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.pause()
            ChromecastController.isChromecast(device) -> ChromecastController.pause(device)
            else -> DlnaController.pause(device)
        }

        override suspend fun seek(device: DiscoveredDevice, positionMs: Long) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.seek(positionMs)
            ChromecastController.isChromecast(device) -> ChromecastController.seek(device, positionMs)
            else -> DlnaController.seek(device, positionMs)
        }

        override suspend fun stopRenderer(device: DiscoveredDevice) = when {
            WebReceiverController.isWebReceiver(device) -> WebReceiverController.stop()
            ChromecastController.isChromecast(device) -> ChromecastController.stop(device)
            else -> DlnaController.stop(device)
        }

        override fun ensureStreamServer(onPhoneNetworkDrop: () -> Unit, onPageRelay: () -> Unit) {
            val context = appContext ?: return
            MediaStreamServer.start(UpstreamClient(publicOnly = true) { url -> CookieManager.getInstance().getCookie(url) })
            MediaStreamServer.onPhoneNetworkDrop = onPhoneNetworkDrop
            MediaStreamServer.onPageRelay = onPageRelay
            // El servicio mantiene vivo el proceso con la pantalla apagada y muestra los controles.
            try {
                CastPlaybackService.start(context, Intent(context, CastPlaybackService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo iniciar el foreground service: ${e.message}")
            }
        }

        override fun cancelActiveStreams() = MediaStreamServer.cancelActiveStreams()
        override fun stopStreamServer() {
            if (!WebReceiverHub.keepServerAlive()) MediaStreamServer.stop()
        }
        override fun setAllowedClient(ip: String?) { MediaStreamServer.allowedClient = ip }
        override fun localIpAddress() = MediaStreamServer.localIpAddress()
        override fun hasLanNetwork() = LanNetwork.current() != null
        override fun urlFor(session: MediaStreamServer.Session) = MediaStreamServer.urlFor(session)
        override fun subtitlesUrlFor(session: MediaStreamServer.Session) = MediaStreamServer.subtitlesUrlFor(session)
        override fun setContentType(session: MediaStreamServer.Session, mimeType: String) =
            MediaStreamServer.setContentType(session, mimeType)

        override fun seekHls(session: MediaStreamServer.Session, targetSec: Double) =
            MediaStreamServer.seekHls(session, targetSec)

        override fun seekLiveHls(session: MediaStreamServer.Session, behindSec: Double) =
            MediaStreamServer.seekLiveHls(session, behindSec)

        override fun withSubtitles(session: MediaStreamServer.Session, track: Subtitles.Track?) =
            MediaStreamServer.withSubtitles(session, track)

        override fun upstreamHeaders(video: VideoUrl): Map<String, String> {
            val ua = appContext?.let { BrowserIdentity.userAgent(it) }.orEmpty()
            return preparer.upstreamHeaders(ua, video)
        }

        override fun prepareStream(
            video: VideoUrl,
            headers: Map<String, String>,
            choice: StreamChoice,
            autoCapHeight: Int?,
            report: CastReport
        ) = preparer.prepareStream(video, headers, choice, autoCapHeight, report)

        override fun probeOptions(video: VideoUrl): StreamOptions {
            val context = appContext ?: return StreamOptions()
            return preparer.probeOptions(video, BrowserIdentity.userAgent(context))
        }

        override fun loadSubtitles(
            video: VideoUrl,
            stream: MediaStreamServer.Session,
            headers: Map<String, String>,
            choice: StreamChoice,
            cancelled: () -> Boolean
        ) = preparer.loadSubtitles(video, stream, headers, choice, AppSettings.subtitlesEnabled.value, cancelled)

        override suspend fun freshVideo(video: VideoUrl): VideoUrl? {
            val context = appContext
            if (context == null || !video.isPendingPage || PageVideoResolver.siteOf(video.url) != null) {
                val current = preparer.fresh(video, ::showMessage) ?: return null
                val page = current.pageUrl
                if (context == null || page == null || withContext(Dispatchers.IO) {
                        preparer.stillServed(current, BrowserIdentity.userAgent(context))
                    }
                ) return current
                showMessage("El enlace guardado venció: buscando el video de nuevo…")
                return reopenPage(current) ?: run {
                    showMessage("No se pudo encontrar el video de nuevo. Abrí la página y mandalo otra vez.")
                    null
                }
            }
            val found = EpisodePageLoader.load(context, video)
            AppSettings.setEpisodeSite(video.url, if (found != null) EpisodeSupport.WORKS else EpisodeSupport.FAILED)
            if (found == null) showMessage("No se pudo abrir solo el próximo episodio. Abrilo en el navegador y mandalo de nuevo.")
            return found
        }

        override suspend fun reopenPage(video: VideoUrl): VideoUrl? {
            val context = appContext ?: return null
            val page = video.pageUrl?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return null
            if (PageVideoResolver.siteOf(page) != null) return preparer.fresh(video, ::showMessage)
            val pending = VideoUrl(
                url = page, type = StreamType.UNKNOWN, pageUrl = page,
                headers = video.headers.filterKeys { it.equals("User-Agent", ignoreCase = true) }
            )
            // Se conserva la página guardada: es la que identifica a esta entrada del historial
            return EpisodePageLoader.load(context, pending)?.let { found ->
                found.copy(title = video.title ?: found.title, pageUrl = page, nextPage = found.nextPage ?: video.nextPage)
            }
        }

        override fun savedChoiceFor(device: DiscoveredDevice?, video: VideoUrl) = this@CastManager.savedChoiceFor(device, video)
        override fun rememberTv(locationUrl: String) {
            if (!WebReceiverController.isWebReceiverLocation(locationUrl)) {
                AppSettings.rememberTv(locationUrl)
            }
        }
        override fun rememberChoice(device: DiscoveredDevice, video: VideoUrl?, choice: StreamChoice) =
            this@CastManager.rememberChoice(device, video, choice)
        override fun resumeAtFor(video: VideoUrl) = CastHistory.resumeAtFor(video)
        override fun recordHistory(video: VideoUrl, title: String, deviceName: String, resetProgress: Boolean) =
            CastHistory.record(video, title, deviceName, resetProgress = resetProgress)

        override fun updateHistoryProgress(pageUrl: String?, streamUrl: String, positionMs: Long, durationMs: Long) =
            CastHistory.updateProgress(pageUrl, streamUrl, positionMs, durationMs)

        override fun nextFromQueue() = CastQueue.next()
        override fun autoNextEpisode() = AppSettings.autoNextEpisode.value
        override fun takeFromQueue(video: VideoUrl) = CastQueue.take(video)
        override fun prependToQueue(video: VideoUrl) = CastQueue.prepend(video)

        override fun stopPlaybackService() {
            appContext?.let { CastPlaybackService.stop(it) }
        }

        override fun showMessage(message: String) = this@CastManager.showMessage(message)
        override fun openReport(device: DiscoveredDevice, video: VideoUrl): CastReport {
            // El que se reemplaza se cierra acá y no en el store: si anduvo, tiene que contar a favor del sitio
            reportStore.current?.takeIf { it.result == null }?.let { closeReport(it, CastReport.REPLACED) }
            return reportStore.open(device, video)
        }
        override fun activeReport() = reportStore.current
        override fun closeReport(report: CastReport, result: String): String? {
            val first = report.result == null
            return reportStore.close(report, result).also { if (first) recordSite(report) }
        }
        override fun siteWarning(video: VideoUrl): String? = siteWarningFor(video)
        override fun nowMs() = System.currentTimeMillis()

        override fun isInteractive(): Boolean {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            return pm.isInteractive
        }

        override fun isPowerSaveMode(): Boolean {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            return pm.isPowerSaveMode
        }

        override fun prepareScreenMirror(hub: ScreenMirrorHub, stats: StreamStats) =
            MediaStreamServer.prepareScreenMirror(hub, stats)

        override fun stopScreenMirror() {
            screenMirrorController?.stop()
            screenMirrorController = null
        }
    }
}
