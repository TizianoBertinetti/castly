package com.personal.castly.cast

import android.content.Context
import android.content.Intent
import android.util.Log
import android.webkit.CookieManager
import android.widget.Toast
import com.personal.castly.core.sniffer.BrowserIdentity
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.data.history.CastHistory
import com.personal.castly.data.history.CastHistoryEntry
import com.personal.castly.data.history.CastQueue
import com.personal.castly.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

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
    val error: String? = null,
    /** Calidad que está recibiendo el TV (720 = 720p); null si no se sabe (un MP4 suelto). */
    val quality: Int? = null,
    /** El video siguió desde donde se había dejado: desde qué punto (para ofrecer volver al principio). */
    val resumedFromMs: Long? = null
)

/** Un cast que salió mal: qué decirle al usuario y el informe para mandar a quien lo ayuda. */
data class CastFailure(val title: String, val advice: String, val report: String)

/**
 * Casteo a TVs por DLNA/UPnP: busca TVs, les manda el video (a través del servidor local) y sigue
 * lo que hacen para mostrarlo en el control remoto y la notificación.
 */
object CastManager {

    private const val TAG = "CastManager"
    /** Salto de los botones -10s / +10s (control remoto y notificación). */
    const val SKIP_MS = 10_000L
    private const val POLL_INTERVAL_MS = 1000L
    private const val VOLUME_POLL_EVERY = 5
    /** Tras mover la barra de volumen, el polling no la pisa con lo que el TV todavía no aplicó. */
    private const val VOLUME_HOLD_MS = 3000L
    /** Toques seguidos de ±10s dentro de esta ventana se mandan como un único salto. */
    private const val SEEK_DEBOUNCE_MS = 700L
    /** Toques seguidos en calidad o audio: el Philips 43" se cuelga si le llega un video nuevo mientras procesa un Stop. */
    private const val CHOICE_DEBOUNCE_MS = 1_500L
    private const val DEFAULT_TITLE = "Video de Castly"
    /** Al retomar tras un corte de red se vuelve un poco: el TV siguió unos segundos con lo que tenía. */
    private const val RESUME_REWIND_MS = 3_000L
    private const val WIFI_SETTLE_MS = 1_000L
    private const val WIFI_WAIT_MS = 15_000L
    private const val MAX_SUBTITLE_TRIES = 2
    /** Cada cuántas consultas al TV se guarda hasta dónde se vio (unos 10 s). */
    private const val PROGRESS_SAVE_EVERY = 10
    /** A esta distancia del final, que el TV pare es que el video terminó (y sigue la cola). */
    private const val NATURAL_END_MS = 30_000L
    /** Bajando sola, la calidad no baja de esto: más abajo no se ve nada en la tele. */
    private const val MIN_AUTO_HEIGHT = 360
    private var appContext: Context? = null

    private val _sessionState = MutableStateFlow(CastSessionState())
    val sessionState: StateFlow<CastSessionState> = _sessionState.asStateFlow()

    private val _failure = MutableStateFlow<CastFailure?>(null)
    /** El último cast que falló, hasta que el usuario cierra el aviso. */
    val failure: StateFlow<CastFailure?> = _failure.asStateFlow()

    /** Informe del cast actual (o del último). */
    @Volatile private var report: CastReport? = null
    private const val REPORT_FILE = "ultimo_envio_al_tv.txt"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Cada cast y cada Stop toman un número nuevo. Las tareas largas (preparar el stream, esperar al
     * TV) revisan que el suyo siga vigente antes de tocar el estado: si no, un Stop lento pisaba el
     * cast que el usuario había empezado después (y le apagaba el servidor).
     */
    private val generation = AtomicInteger()

    @Volatile private var currentDevice: DiscoveredDevice? = null
    /** Stream que está consumiendo el TV ahora (cambia en cada seek de HLS). */
    @Volatile private var currentStream: MediaStreamServer.Session? = null
    /** Pedidos del TV al celular que ya había al mandarle el stream actual (para ver si lo pidió). */
    @Volatile private var requestsAtSend = 0
    /** Video mandado al TV hasta la consulta anterior (para ver si sigue recibiendo). */
    @Volatile private var bytesAtLastPoll = 0L
    /** Ya se le mandó el video una segunda vez porque no arrancó: no se insiste más. */
    @Volatile private var resent = false
    @Volatile private var seekInProgress = false
    /** Destino del salto que espera a que el usuario deje de tocar ±10s. */
    @Volatile private var pendingSeekTarget: Long? = null
    @Volatile private var currentTitle = DEFAULT_TITLE
    /** El video que se está mandando y con qué calidad/audio (para cambiarlos o bajar la calidad). */
    @Volatile private var currentVideo: VideoUrl? = null
    @Volatile private var currentChoice = StreamChoice()
    /** Tope que puso la app sola porque la tele se trababa (en automático). */
    @Volatile private var autoCapHeight: Int? = null
    private val _options = MutableStateFlow(StreamOptions())
    /** Calidades y audios que ofrece el video actual (para el control remoto). */
    val options: StateFlow<StreamOptions> = _options.asStateFlow()
    private val _choice = MutableStateFlow(StreamChoice())
    val choice: StateFlow<StreamChoice> = _choice.asStateFlow()
    private val stalls = StallDetector()
    @Volatile private var pollCount = 0
    private val watcher = PlaybackWatcher()
    private val recovery = NetworkDropRecovery()
    // Se tocan desde varias corrutinas (C-1)
    @Volatile private var pollJob: Job? = null
    @Volatile private var seekJob: Job? = null
    private val commandMutex = Mutex()

    /** Último volumen pedido por la barra: CONFLATED descarta los intermedios si el TV va más lento. */
    private val volumeRequests = Channel<Int>(Channel.CONFLATED)
    @Volatile private var volumeChangedAt = 0L

    init {
        // RenderingControl es independiente de AVTransport: no espera al commandMutex (un seek de
        // HLS lo retiene ~1 s y la barra se sentiría trabada).
        scope.launch {
            for (level in volumeRequests) {
                val device = currentDevice ?: continue
                if (!DlnaController.setVolume(device, level)) Log.w(TAG, "El TV rechazó SetVolume($level)")
            }
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        LanNetwork.init(context)
    }

    /**
     * Busca TVs en el Wi-Fi. [onUpdate] se llama (en el hilo principal) cada vez que aparece uno y
     * una última vez con searching = false.
     */
    fun startDiscovery(onUpdate: (devices: List<DiscoveredDevice>, searching: Boolean) -> Unit) {
        val context = appContext ?: return
        scope.launch {
            val devices = try {
                SsdpDiscovery.search(context, AppSettings.knownTvLocations()) { partial ->
                    scope.launch(Dispatchers.Main) { onUpdate(partial, true) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error buscando TVs: ${e.message}")
                emptyList()
            }
            withContext(Dispatchers.Main) { onUpdate(devices, false) }
        }
    }

    /**
     * Lanza [castTo] en el scope del manager: sobrevive a que la UI que lo pidió se cierre.
     * @param choice calidad/audio elegidos en la hoja; null = lo guardado para esa TV.
     */
    fun startCast(device: DiscoveredDevice, video: VideoUrl, choice: StreamChoice? = null) {
        scope.launch { castTo(device, video, choice) }
    }

    /** Lo guardado para esa TV: su calidad y el último idioma de audio elegido. */
    fun savedChoiceFor(device: DiscoveredDevice?): StreamChoice =
        StreamChoice(maxHeight = AppSettings.qualityFor(device?.locationUrl), audioKey = AppSettings.audioKey())

    /** La calidad guardada para la última TV usada (para mostrar en la hoja antes de elegir TV). */
    fun savedChoiceForLastTv(): StreamChoice =
        StreamChoice(maxHeight = AppSettings.qualityFor(AppSettings.knownTvLocations().firstOrNull()), audioKey = AppSettings.audioKey())

    /**
     * Qué se puede elegir para este video (calidades, audios, subtítulos). En un HLS hay que bajar el
     * master; en YouTube ya lo sabe el resolver. Llamar desde IO.
     */
    fun probeOptions(video: VideoUrl): StreamOptions {
        val context = appContext ?: return StreamOptions()
        val spanishSubs = video.subtitles.any { it.preference >= 2 }
        video.split?.let { split ->
            return StreamOptions(
                heights = split.videoOptions.mapNotNull { it.height }.distinct().sortedDescending(),
                audios = split.audioOptions.filter { it.key != null }.map { com.personal.castly.core.stream.AudioOption(it.key!!, it.label ?: it.key) }
                    .takeIf { it.size > 1 }.orEmpty(),
                hasSpanishSubtitles = spanishSubs
            )
        }
        val looksHls = video.type == StreamType.HLS || video.url.contains(".m3u8", ignoreCase = true)
        if (!looksHls) return StreamOptions(hasSpanishSubtitles = spanishSubs)
        return try {
            val streamer = HlsStreamer(UpstreamClient { url -> CookieManager.getInstance().getCookie(url) })
            val options = streamer.options(video.url, upstreamHeaders(context, video))
            options.copy(hasSpanishSubtitles = options.hasSpanishSubtitles || spanishSubs)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudieron ver las opciones del video: ${e.message}")
            StreamOptions(hasSpanishSubtitles = spanishSubs)
        }
    }

    /**
     * La última TV a la que se mandó algo, si contesta ahora (se le pide la descripción directo, sin
     * buscar por la red: tarda menos de un segundo). null si no hay o está apagada. Llamar desde IO.
     */
    fun lastTvIfReachable(): DiscoveredDevice? {
        val location = AppSettings.knownTvLocations().firstOrNull() ?: return null
        return SsdpDiscovery.describe(location, null)
    }

    /**
     * Vuelve a mandar un video del historial. De YouTube, VK y compañía se saca el stream de nuevo
     * (el de antes ya venció); del resto se prueba el mismo enlace.
     */
    fun startRecast(device: DiscoveredDevice, entry: CastHistoryEntry, fromStart: Boolean = false, choice: StreamChoice? = null) {
        scope.launch {
            val video = fresh(entry.toVideoUrl()) ?: return@launch
            castTo(device, video, choice, startMs = if (fromStart) 0L else null)
        }
    }

    /** De YouTube, VK y compañía, el stream de nuevo (el guardado vence); del resto, el mismo. */
    private suspend fun fresh(video: VideoUrl): VideoUrl? {
        val page = video.pageUrl
        if (page == null || PageVideoResolver.siteOf(page) == null) return video
        return when (val resolution = PageVideoResolver.resolve(page)) {
            is PageVideoResolver.Resolution.Found -> resolution.video.copy(title = video.title ?: resolution.video.title)
            is PageVideoResolver.Resolution.Failed -> {
                showMessage(resolution.message)
                null
            }
        }
    }

    // ── Cola ─────────────────────────────────────────────────────────────────

    /** Pasa al próximo de la cola ahora (botón "Siguiente" del control remoto). */
    fun playNext() {
        val device = currentDevice ?: return
        val next = CastQueue.next() ?: return
        saveProgress()
        scope.launch {
            val video = fresh(next) ?: return@launch
            castTo(device, video)
        }
    }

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
    ) = withContext(Dispatchers.IO) {
        Log.i(TAG, "Casteando [${video.type.name}] a '${device.friendlyName}': ${video.url}")
        val context = appContext ?: return@withContext
        val gen = generation.incrementAndGet()
        stopPolling()
        cancelPendingSeek()
        report?.let { closeReport(it, CastReport.REPLACED) }
        val report = CastReport(device, video)
        CastManager.report = report
        recovery.reset()
        resent = false
        ensureStreamServer(context)
        MediaStreamServer.cancelActiveStreams()

        if (video.type == StreamType.DASH) {
            report.prepareFailed("es DASH (.mpd)")
            fail(gen, device, "Los videos DASH (.mpd) todavía no se pueden enviar al TV.")
            return@withContext
        }
        val title = video.title ?: DEFAULT_TITLE
        val effectiveChoice = choice ?: savedChoiceFor(device)
        currentVideo = video
        currentChoice = effectiveChoice
        _choice.value = effectiveChoice
        autoCapHeight = null
        _options.value = StreamOptions()
        _sessionState.value = CastSessionState(
            isCasting = true,
            deviceName = device.friendlyName,
            videoTitle = title,
            isBuffering = true
        )

        val headers = upstreamHeaders(context, video)
        val (prepared, quality) = try {
            prepareStream(video, headers, effectiveChoice, report)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo preparar el stream: ${e.message}")
            report.prepareFailed(e.message ?: e.javaClass.simpleName)
            fail(gen, device, "No se pudo abrir el video: ${e.message}")
            return@withContext
        }
        if (!isCurrent(gen)) return@withContext
        Log.i(TAG, "Stream local [${prepared.kind}] (variante: ${prepared.hls?.variant?.url})")
        if (prepared.hls?.audioMissing == true) {
            showMessage("Este video trae el sonido por separado y no se pudo mezclar: en el TV se va a ver sin sonido.")
        }

        // Seguir donde se había dejado (en HLS es arrancar el stream ahí; en MP4, saltar cuando abra)
        val resumeAt = (startMs ?: CastHistory.resumeAtFor(video))?.takeIf { it > 0 && !prepared.isLive }
        val positioned = if (resumeAt != null && prepared.isHls) MediaStreamServer.seekHls(prepared, resumeAt / 1000.0) else prepared
        if (resumeAt != null) report.step("Arranca en ${clock(resumeAt)}" + if (startMs == null) " (donde se había dejado)" else "")

        val subtitles = loadSubtitles(video, positioned, headers, effectiveChoice)
        if (!isCurrent(gen)) return@withContext
        val stream = if (subtitles != null) MediaStreamServer.withSubtitles(positioned, subtitles) else positioned
        report.step(
            subtitles?.let { "Subtítulos para el TV: ${it.cues.size} líneas (${it.language ?: "sin idioma"}) de ${it.source.substringBefore('?')}" }
                ?: "Sin subtítulos para el TV"
        )

        _sessionState.update {
            it.copy(
                durationMs = (prepared.durationSec * 1000).toLong(), canSeek = !prepared.isLive, quality = quality,
                positionMs = resumeAt ?: 0L, resumedFromMs = resumeAt?.takeIf { startMs == null }
            )
        }
        currentDevice = device
        currentStream = stream
        currentTitle = title
        // Las opciones (para cambiar la calidad desde el control remoto) se buscan sin demorar el envío
        scope.launch { probeOptions(video).let { if (isCurrent(gen)) _options.value = it } }

        val result = sendStreamToTv(device, stream)
        if (!isCurrent(gen)) return@withContext
        when (result) {
            is DlnaController.CastResult.Ok -> {
                AppSettings.rememberTv(device.locationUrl)
                CastHistory.record(video, title, device.friendlyName)
                if (resumeAt != null && startMs == null) showMessage("Sigue desde ${clock(resumeAt)}, donde lo habías dejado")
                if (resumeAt != null && !stream.isHls) scope.launch { seekWhenPlaying(device, resumeAt) }
                startPolling(device, gen)
            }
            is DlnaController.CastResult.Failed -> {
                report.castFailed(result.message)
                fail(gen, device, result.message)
            }
        }
    }

    private fun isCurrent(gen: Int) = generation.get() == gen

    /**
     * Arma el stream local con la calidad y el audio elegidos. Devuelve también la calidad que
     * quedó (para mostrarla y para saber a cuál bajar si la tele se traba).
     */
    private fun prepareStream(
        video: VideoUrl,
        headers: Map<String, String>,
        choice: StreamChoice,
        report: CastReport
    ): Pair<MediaStreamServer.Session, Int?> {
        val maxHeight = listOfNotNull(choice.maxHeight, autoCapHeight).minOrNull()
        val effective = choice.copy(maxHeight = maxHeight)
        video.split?.let { split ->
            val chosen = split.choose(maxHeight, choice.audioKey)
            return try {
                MediaStreamServer.prepareSplit(chosen, headers, report.stats) to chosen.video.height
            } catch (e: Exception) {
                // Si no se puede armar la alta calidad, queda el MP4 de 360p con audio
                Log.w(TAG, "No se pudo armar video + audio separados (${e.message}): va el MP4 de 360p")
                report.step("Video y audio separados no se pudieron preparar (${e.message}): se manda la versión de 360p")
                MediaStreamServer.prepareProgressive(video.url, headers, report.stats) to null
            }
        }
        if (video.type == StreamType.WEBSOCKET) return MediaStreamServer.prepareWebSocket(video.url, headers, report.stats) to null
        val isHls = when {
            video.type == StreamType.HLS || video.url.contains(".m3u8", ignoreCase = true) -> true
            video.url.contains(".mp4", ignoreCase = true) -> false
            // Sin extensión (p.ej. el src de un <video> que pasa por un PHP): mirar qué devuelve
            else -> MediaStreamServer.isHlsPlaylist(video.url, headers)
        }
        if (!isHls) return MediaStreamServer.prepareProgressive(video.url, headers, report.stats) to null
        val session = MediaStreamServer.prepareHls(video.url, headers, report.stats, effective)
        return session to session.hls?.variant?.height
    }

    // ── Calidad y audio ──────────────────────────────────────────────────────

    /** Siguió donde se había dejado pero el usuario lo quiere desde el principio. */
    fun restartFromBeginning() {
        _sessionState.update { it.copy(resumedFromMs = null) }
        seekTo(0)
    }

    /**
     * El usuario cambió la calidad, el audio o los subtítulos en el control remoto: se rearma el
     * stream desde donde iba. La calidad queda guardada para esa TV y el audio para todos los videos.
     */
    fun changeChoice(choice: StreamChoice) {
        val device = currentDevice ?: return
        AppSettings.setQualityFor(device.locationUrl, choice.maxHeight)
        AppSettings.setAudioKey(choice.audioKey)
        currentChoice = choice
        _choice.value = choice
        autoCapHeight = null
        report?.step("Se cambió a: calidad ${choice.maxHeight?.let { "${it}p" } ?: "automática"}, audio ${choice.audioKey ?: "automático"}, subtítulos ${choice.subtitles ?: "según Ajustes"}")
        restreamWithChoice(device, generation.get(), debounceMs = CHOICE_DEBOUNCE_MS)
    }

    /** La tele se traba seguido: en automático, se baja un escalón de calidad. */
    private fun onStalling(device: DiscoveredDevice, gen: Int) {
        if (currentChoice.maxHeight != null) return // el usuario eligió una calidad fija: se respeta
        val quality = _sessionState.value.quality ?: return
        val options = currentVideo?.split?.let { split -> StreamOptions(heights = split.videoOptions.mapNotNull { it.height }) } ?: _options.value
        val lower = options.lowerThan(quality)?.takeIf { it >= MIN_AUTO_HEIGHT } ?: return
        Log.w(TAG, "La tele se traba en ${quality}p: se baja a ${lower}p")
        report?.step("La tele se trababa en ${quality}p: se baja sola a ${lower}p")
        showMessage("La tele se trababa: bajé la calidad a ${lower}p")
        autoCapHeight = lower
        restreamWithChoice(device, gen)
    }

    /** Un stream nuevo con [currentChoice] desde la posición actual, y re-envío al TV. */
    private fun restreamWithChoice(device: DiscoveredDevice, gen: Int, debounceMs: Long = 0L) {
        val video = currentVideo ?: return
        val context = appContext ?: return
        val position = _sessionState.value.positionMs
        cancelPendingSeek()
        seekInProgress = true
        _sessionState.update { it.copy(isBuffering = true) }
        seekJob = scope.launch {
            // Con debounce, si el usuario sigue tocando opciones se cancela este y gana el último
            if (debounceMs > 0) delay(debounceMs)
            try {
                commandMutex.withLock {
                    if (!isCurrent(gen)) return@withLock
                    val report = report ?: return@withLock
                    MediaStreamServer.cancelActiveStreams()
                    val headers = upstreamHeaders(context, video)
                    val (prepared, quality) = try {
                        prepareStream(video, headers, currentChoice, report)
                    } catch (e: Exception) {
                        report.prepareFailed(e.message ?: e.javaClass.simpleName)
                        fail(gen, device, "No se pudo cambiar la calidad: ${e.message}")
                        return@withLock
                    }
                    val positioned = if (prepared.isHls && !prepared.isLive && position > 0) MediaStreamServer.seekHls(prepared, position / 1000.0) else prepared
                    val subtitles = loadSubtitles(video, positioned, headers, currentChoice)
                    val stream = if (subtitles != null) MediaStreamServer.withSubtitles(positioned, subtitles) else positioned
                    if (!isCurrent(gen)) return@withLock
                    currentStream = stream
                    _sessionState.update { it.copy(quality = quality, positionMs = position) }
                    val result = sendStreamToTv(device, stream)
                    if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
                    else if (!stream.isHls && position > 0) seekWhenPlaying(device, position)
                }
            } finally {
                if (pendingSeekTarget == null) seekInProgress = false
            }
        }
    }

    /** Guarda hasta dónde se vio el video actual (solo VOD: un vivo no se retoma). */
    private fun saveProgress(state: CastSessionState = _sessionState.value) {
        val video = currentVideo ?: return
        if (!state.canSeek || state.durationMs <= 0) return
        CastHistory.updateProgress(video.pageUrl, video.url, state.positionMs, state.durationMs)
    }

    /**
     * Termina la sesión (si sigue siendo la de [gen]) y le avisa al usuario por qué: si fue un
     * problema, con la causa probable y el informe para mandar; si no (fin del video), con un Toast.
     */
    private fun fail(gen: Int, device: DiscoveredDevice, message: String) {
        if (!isCurrent(gen)) return
        Log.w(TAG, "Fin del cast: $message")
        // Terminó solo (el TV paró cerca del final): queda como visto y, si hay cola, sigue el próximo
        val last = _sessionState.value
        val endedNaturally = message == PlaybackWatcher.STOPPED_ON_TV && last.canSeek && last.durationMs > 0 &&
            last.positionMs >= last.durationMs - NATURAL_END_MS
        saveProgress(if (endedNaturally) last.copy(positionMs = last.durationMs) else last)
        val next = if (endedNaturally) CastQueue.next() else null
        if (next != null) {
            report?.let { closeReport(it, "terminó; sigue el próximo de la cola") }
            showMessage("Sigue: ${next.title ?: "el próximo de la cola"}")
            scope.launch { fresh(next)?.let { castTo(device, it) } }
            return
        }
        stopPolling()
        _sessionState.value = CastSessionState(isCasting = false, deviceName = device.friendlyName, error = message)
        releaseCast()
        val report = report
        val text = report?.let { closeReport(it, message) }
        if (report != null && text != null && report.failed) {
            val diagnosis = report.diagnose()
            _failure.value = CastFailure(diagnosis.title, diagnosis.advice, text)
        } else {
            showMessage(message)
        }
    }

    fun dismissFailure() {
        _failure.value = null
    }

    /** Cierra el informe, lo guarda (para mandarlo después desde Ajustes) y devuelve el texto. */
    private fun closeReport(report: CastReport, result: String): String? {
        report.finish(result)
        val context = appContext ?: return null
        val text = report.toText(phoneInfo(context))
        scope.launch {
            runCatching { File(context.filesDir, REPORT_FILE).writeText(text) }
                .onFailure { Log.w(TAG, "No se pudo guardar el informe: ${it.message}") }
        }
        return text
    }

    /** El informe del cast en curso o del último (aunque la app se haya cerrado); null si nunca se casteó. */
    fun reportText(): String? {
        val context = appContext ?: return null
        report?.let { return it.toText(phoneInfo(context)) }
        return runCatching { File(context.filesDir, REPORT_FILE).readText() }.getOrNull()
    }

    /** Sin cast no hay nada que controlar: corta los streams, apaga el servidor y saca la notificación. */
    private fun releaseCast() {
        currentDevice = null
        currentStream = null
        MediaStreamServer.cancelActiveStreams()
        MediaStreamServer.stop()
        appContext?.let { it.stopService(Intent(it, CastPlaybackService::class.java)) }
    }

    private fun showMessage(message: String) {
        val context = appContext ?: return
        scope.launch(Dispatchers.Main) { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    /** Arranca el servidor antes de avisar al TV (evita que el TV pida el video antes de que exista). */
    private fun ensureStreamServer(context: Context) {
        MediaStreamServer.start(UpstreamClient { url -> CookieManager.getInstance().getCookie(url) })
        MediaStreamServer.onPhoneNetworkDrop = ::onPhoneNetworkDrop
        MediaStreamServer.onPageRelay = {
            report?.step("El sitio no aceptó el WebSocket del celular: el video pasa por la página abierta")
            showMessage("Este partido pasa por la página: dejá Castly abierto en ella mientras lo mirás.")
        }
        // El servicio mantiene vivo el proceso con la pantalla apagada y muestra los controles.
        try {
            context.startForegroundService(Intent(context, CastPlaybackService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo iniciar el foreground service: ${e.message}")
        }
    }

    /**
     * Headers para el CDN. Las URLs detectadas por JS no traen headers, así que reconstruimos
     * Referer/Origin desde la página y usamos el User-Agent del navegador (las cookies las agrega
     * UpstreamClient desde el CookieManager en cada petición).
     */
    private fun upstreamHeaders(context: Context, video: VideoUrl): Map<String, String> {
        val headers = video.headers.toMutableMap()
        fun has(name: String) = headers.keys.any { it.equals(name, ignoreCase = true) }
        if (!has("User-Agent")) headers["User-Agent"] = BrowserIdentity.userAgent(context)
        val page = video.sourceFrame?.takeIf { it.startsWith("http", ignoreCase = true) }
        if (page != null && !has("Referer")) headers["Referer"] = page
        if (page != null && !has("Origin")) {
            val uri = android.net.Uri.parse(page)
            headers["Origin"] = "${uri.scheme}://${uri.host}"
        }
        return headers
    }

    /**
     * Subtítulos en español para el TV: los que dio la página o el resolver, o los del master HLS si
     * el audio no está ya en español. null si no hay o están apagados en Ajustes.
     */
    private fun loadSubtitles(video: VideoUrl, stream: MediaStreamServer.Session, headers: Map<String, String>, choice: StreamChoice): Subtitles.Track? {
        if (!(choice.subtitles ?: AppSettings.subtitlesEnabled.value)) return null
        val hls = stream.hls
        val candidates = buildList {
            video.subtitles.filter { it.preference >= 2 }.forEach { add(Triple(it.preference, it.url, it.language ?: it.label)) }
            if (hls?.variant?.audioSpanish != true) {
                hls?.subtitles?.forEach { rendition ->
                    val url = rendition.url
                    if (rendition.preference >= 2 && url != null) add(Triple(rendition.preference, url, rendition.language ?: rendition.name))
                }
            }
        }.sortedByDescending { it.first }
        for ((_, url, language) in candidates.take(MAX_SUBTITLE_TRIES)) {
            val cues = try {
                MediaStreamServer.loadSubtitles(url, headers)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudieron bajar los subtítulos: ${e.message}")
                null
            }
            if (cues != null) return Subtitles.Track(cues, url, language)
        }
        return null
    }

    /** Stop + SetAVTransportURI + Play del stream local (se usa al castear y en cada seek de HLS). */
    private suspend fun sendStreamToTv(device: DiscoveredDevice, stream: MediaStreamServer.Session): DlnaController.CastResult {
        MediaStreamServer.allowedClient = device.address.ifBlank { runCatching { java.net.URL(device.locationUrl).host }.getOrDefault("") }
            .takeIf { it.isNotBlank() }
        val streamUrl = MediaStreamServer.urlFor(stream)
        val isTs = stream.kind == MediaStreamServer.Kind.HLS_TS || stream.kind == MediaStreamServer.Kind.WEBSOCKET_TS
        val candidates = if (isTs) DlnaController.TS_MIME_TYPES else DlnaController.MP4_MIME_TYPES
        val mimeTypes = DlnaController.mimeTypesFor(device, candidates)
        val report = report
        report?.streamReady(stream, streamUrl)
        report?.protocolInfo = DlnaController.knownProtocolInfo(device)
        Log.i(TAG, "Enviando al TV '${device.friendlyName}' (${device.avTransportControlUrl}) como $mimeTypes: $streamUrl")
        watcher.restart(System.currentTimeMillis())
        stalls.reset()
        requestsAtSend = stream.stats.totalConnections
        val result = DlnaController.cast(
            device, streamUrl, currentTitle, mimeTypes, seekable = !stream.isHls,
            subtitlesUrl = MediaStreamServer.subtitlesUrlFor(stream), trace = { report?.step(it) }
        ) { mime ->
            MediaStreamServer.setContentType(stream, mime)
        }
        Log.i(TAG, "Resultado del cast: $result")
        return result
    }

    // ── Seguimiento del TV ───────────────────────────────────────────────────

    /** Consulta el TV cada segundo: así la UI muestra lo que pasa de verdad (posición, pausa, fin). */
    private fun startPolling(device: DiscoveredDevice, gen: Int) {
        stopPolling()
        pollJob = scope.launch {
            var tick = 0
            while (isActive && isCurrent(gen)) {
                if (!seekInProgress) pollOnce(device, gen, refreshVolume = tick % VOLUME_POLL_EVERY == 0)
                tick++
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun pollOnce(device: DiscoveredDevice, gen: Int, refreshVolume: Boolean) {
        val info = DlnaController.getTransportInfo(device)
        // Si el TV no contesta, no tiene sentido esperar otros dos timeouts
        val position = if (info != null) DlnaController.getPositionInfo(device) else null
        val volumeHeld = System.currentTimeMillis() - volumeChangedAt < VOLUME_HOLD_MS
        val volume = if (info != null && refreshVolume && !volumeHeld) DlnaController.getVolume(device) else null
        val stream = currentStream
        // Un seek pudo empezar mientras consultábamos: estos datos ya son viejos
        if (seekInProgress || !isCurrent(gen)) return
        report?.tvState(info?.state, info?.status, position?.positionMs)

        val tvAsked = stream?.let { it.stats.totalConnections > requestsAtSend }
        val bytesSent = stream?.stats?.totalBytesSent ?: 0L
        val tvReceiving = bytesSent > bytesAtLastPoll
        bytesAtLastPoll = bytesSent
        val sample = PlaybackWatcher.Sample(info?.state, info?.status, position?.trackUri, tvAsked, tvReceiving)
        watcher.check(System.currentTimeMillis(), sample, MediaStreamServer.localIpAddress())?.let { reason ->
            if (!resent && PlaybackWatcher.worthResending(reason, sample)) resend(device, gen) else fail(gen, device, reason)
            return
        }
        if (info == null) return

        // En HLS el TV cuenta desde el inicio del stream actual, que tras un seek
        // arranca en startOffsetSec; la duración real la sabemos por el playlist.
        val offsetMs = if (stream?.isHls == true) (stream.startOffsetSec * 1000).toLong() else 0L
        val playlistDurationMs = ((stream?.durationSec ?: 0.0) * 1000).toLong()
        _sessionState.update { current ->
            if (!current.isCasting) return@update current
            current.copy(
                isPlaying = info.state == "PLAYING",
                isBuffering = info.state == "TRANSITIONING",
                positionMs = position?.let { offsetMs + it.positionMs } ?: current.positionMs,
                durationMs = if (playlistDurationMs > 0) playlistDurationMs else position?.durationMs ?: current.durationMs,
                volume = volume ?: current.volume
            )
        }
        if (++pollCount % PROGRESS_SAVE_EVERY == 0) saveProgress()
        if (stalls.update(System.currentTimeMillis(), info.state, position?.positionMs)) onStalling(device, gen)
    }

    /**
     * El TV no llegó a reproducir pero quedó libre: se le manda el video una vez más antes de dar el
     * error. Con una página lenta el segundo intento suele andar, porque lo que ya se bajó queda
     * guardado y el TV lo recibe al instante.
     */
    private suspend fun resend(device: DiscoveredDevice, gen: Int) {
        resent = true
        report?.step("El TV no llegó a reproducir y quedó libre: se le manda el video de nuevo")
        _sessionState.update { it.copy(isBuffering = true) }
        commandMutex.withLock {
            val stream = currentStream ?: return
            if (!isCurrent(gen)) return
            if (stream.isHls) {
                restreamHls(device, gen, stream, (stream.startOffsetSec * 1000).toLong())
            } else {
                val result = sendStreamToTv(device, stream)
                if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
            }
        }
    }

    // ── Control remoto ───────────────────────────────────────────────────────

    fun stop() {
        Log.d(TAG, "Stop solicitado")
        val gen = generation.incrementAndGet()
        val device = currentDevice
        stopPolling()
        cancelPendingSeek()
        saveProgress()
        _sessionState.value = CastSessionState()
        report?.let { closeReport(it, CastReport.STOPPED_BY_USER) }
        // Primero se corta el stream (el TV lo nota al instante) y se saca la notificación; el
        // Stop al TV puede tardar varios segundos si el TV no contesta
        MediaStreamServer.cancelActiveStreams()
        appContext?.let { it.stopService(Intent(it, CastPlaybackService::class.java)) }
        scope.launch {
            if (device != null) DlnaController.stop(device)
            // Si mientras tanto el usuario casteó otra cosa, no hay que apagarle el servidor
            if (isCurrent(gen)) releaseCast()
        }
    }

    fun play() {
        Log.d(TAG, "Play solicitado")
        val device = currentDevice ?: return
        scope.launch {
            commandMutex.withLock {
                if (DlnaController.play(device)) {
                    _sessionState.update { it.copy(isPlaying = true) }
                } else {
                    Log.w(TAG, "El TV rechazó Play")
                }
            }
        }
    }

    fun pause() {
        Log.d(TAG, "Pause solicitado")
        val device = currentDevice ?: return
        scope.launch {
            commandMutex.withLock {
                if (DlnaController.pause(device)) {
                    _sessionState.update { it.copy(isPlaying = false) }
                } else {
                    Log.w(TAG, "El TV rechazó Pause")
                }
            }
        }
    }

    /**
     * Seek. En MP4 el TV salta solo (Seek REL_TIME + Range). En HLS el stream TS continuo no
     * tiene largo, así que rearmamos un stream nuevo desde el segmento pedido y se lo
     * volvemos a mandar al TV (Stop + SetAVTransportURI + Play).
     */
    fun seekTo(positionMs: Long, debounceMs: Long = 0L) {
        val device = currentDevice ?: return
        if (currentStream == null || !_sessionState.value.canSeek) return
        val gen = generation.get()
        val duration = _sessionState.value.durationMs
        val target = if (duration > 0) positionMs.coerceIn(0, duration - 1000) else positionMs.coerceAtLeast(0)
        Log.d(TAG, "Seek solicitado a $target ms")

        // La UI muestra el destino al instante; con debounce el TV recibe un solo salto cuando el
        // usuario deja de tocar (en HLS cada salto es un re-cast completo de ~1 s).
        pendingSeekTarget = target
        seekInProgress = true // el polling no debe pisar la posición mientras tanto
        _sessionState.update { it.copy(positionMs = target, isBuffering = true) }

        seekJob?.cancel() // si el usuario salta varias veces seguidas, gana el último
        seekJob = scope.launch {
            if (debounceMs > 0) delay(debounceMs)
            commandMutex.withLock {
                pendingSeekTarget = null
                seekInProgress = true
                try {
                    // Se lee acá y no al tocar: un salto anterior pudo haber reemplazado el stream
                    val stream = currentStream ?: return@withLock
                    if (stream.isHls) {
                        restreamHls(device, gen, stream, target)
                    } else if (!DlnaController.seek(device, target)) {
                        Log.w(TAG, "El TV rechazó Seek")
                    }
                } finally {
                    // Si llegó otro salto mientras este corría, el polling sigue en pausa hasta que termine
                    if (pendingSeekTarget == null) seekInProgress = false
                }
            }
        }
    }

    /** HLS: un stream nuevo desde [targetMs] (en vivo, desde el borde) y re-envío al TV. */
    private suspend fun restreamHls(device: DiscoveredDevice, gen: Int, stream: MediaStreamServer.Session, targetMs: Long) {
        MediaStreamServer.cancelActiveStreams()
        val next = MediaStreamServer.seekHls(stream, targetMs / 1000.0)
        currentStream = next
        val result = sendStreamToTv(device, next)
        if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
    }

    /**
     * El celular rearmó su red y cortó la conexión con el TV (el moto g56 lo hace con la pantalla
     * apagada cuando pierde al router por IPv6). El TV no se reconecta solo: termina lo que tenía
     * guardado y da error. Se le vuelve a mandar el video desde donde iba, como en un salto.
     */
    private fun onPhoneNetworkDrop() {
        val gen = generation.get()
        val device = currentDevice ?: return
        val stream = currentStream ?: return
        when (recovery.onDrop(System.currentTimeMillis())) {
            NetworkDropRecovery.Decision.SAME_DROP -> return
            NetworkDropRecovery.Decision.GIVE_UP -> {
                report?.step("Se cortó la red del celular otra vez (ya se retomó ${recovery.resumes} veces: no se retoma más)")
                return
            }
            NetworkDropRecovery.Decision.RESUME -> Unit
        }
        val position = (_sessionState.value.positionMs - RESUME_REWIND_MS).coerceAtLeast(0)
        cancelPendingSeek()
        seekInProgress = true // el polling no tiene que dar por terminado el cast mientras se retoma
        _sessionState.update { it.copy(isBuffering = true) }
        seekJob = scope.launch {
            try {
                val ready = waitForWifi()
                if (!isCurrent(gen)) return@launch
                report?.step(
                    "Se cortó la red del celular: " +
                        (if (ready) "se retoma" else "el Wi-Fi no volvió en ${WIFI_WAIT_MS / 1000} s, se intenta igual") +
                        if (stream.isLive) " (en vivo)" else " desde ${clock(position)}"
                )
                commandMutex.withLock {
                    val current = currentStream ?: return@withLock
                    if (current.isHls) {
                        restreamHls(device, gen, current, position)
                    } else {
                        // MP4: el mismo archivo y después el salto, cuando el TV ya lo abrió
                        val result = sendStreamToTv(device, current)
                        if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
                        else if (position > 0) seekWhenPlaying(device, position)
                    }
                }
            } finally {
                if (pendingSeekTarget == null) seekInProgress = false
            }
        }
    }

    /** Hasta que el celular vuelva a tener Wi-Fi con IP (el rearme tarda ~1 s); false si no volvió. */
    private suspend fun waitForWifi(): Boolean {
        delay(WIFI_SETTLE_MS)
        val deadline = System.currentTimeMillis() + WIFI_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (LanNetwork.current() != null && MediaStreamServer.localIpAddress() != null) return true
            delay(500)
        }
        return false
    }

    private suspend fun seekWhenPlaying(device: DiscoveredDevice, positionMs: Long) {
        repeat(30) {
            if (DlnaController.getTransportInfo(device)?.state == "PLAYING") {
                DlnaController.seek(device, positionMs)
                return
            }
            delay(500)
        }
    }

    private fun clock(ms: Long): String {
        val total = ms / 1000
        return String.format(java.util.Locale.ROOT, "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
    }

    /** Descarta un salto en espera: si no, seekInProgress quedaría en true y el polling no volvería. */
    private fun cancelPendingSeek() {
        seekJob?.cancel()
        pendingSeekTarget = null
        seekInProgress = false
    }

    /** Saltos relativos de los botones -10s / +10s. */
    fun skip(deltaMs: Long) {
        // Acumula sobre el salto pendiente: tres toques de +10s = +30s
        seekTo((pendingSeekTarget ?: _sessionState.value.positionMs) + deltaMs, debounceMs = SEEK_DEBOUNCE_MS)
    }

    /** Volumen absoluto 0-100 desde la barra; se puede llamar en cada movimiento del dedo. */
    fun setVolume(level: Int) {
        if (currentDevice == null) return
        val target = level.coerceIn(0, 100)
        volumeChangedAt = System.currentTimeMillis()
        _sessionState.update { it.copy(volume = target) }
        volumeRequests.trySend(target)
    }
}
