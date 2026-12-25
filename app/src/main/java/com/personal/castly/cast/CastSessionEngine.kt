package com.personal.castly.cast

import android.util.Log
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.ScreenMirrorHub
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.StreamStats
import com.personal.castly.core.stream.Subtitles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** Puerto de entrada al entorno real (DLNA, servidor HTTP, historial, ajustes, UI) para [CastSessionEngine]. */
internal interface CastEnvironment {
    suspend fun mimeTypesFor(device: DiscoveredDevice, candidates: List<String>): List<String>
    fun knownProtocolInfo(device: DiscoveredDevice): String?
    suspend fun cast(
        device: DiscoveredDevice,
        streamUrl: String,
        title: String,
        mimeTypes: List<String>,
        seekable: Boolean,
        subtitlesUrl: String?,
        trace: (String) -> Unit,
        onMimeSelected: (String) -> Unit
    ): DlnaController.CastResult

    suspend fun getTransportInfo(device: DiscoveredDevice): DlnaController.TransportInfo?
    suspend fun getPositionInfo(device: DiscoveredDevice): DlnaController.PositionInfo?
    suspend fun getVolume(device: DiscoveredDevice): Int?
    suspend fun setVolume(device: DiscoveredDevice, level: Int): Boolean
    suspend fun getMute(device: DiscoveredDevice): Boolean?
    suspend fun setMute(device: DiscoveredDevice, muted: Boolean): Boolean
    suspend fun play(device: DiscoveredDevice): Boolean
    suspend fun pause(device: DiscoveredDevice): Boolean
    suspend fun seek(device: DiscoveredDevice, positionMs: Long): Boolean
    suspend fun stopRenderer(device: DiscoveredDevice): Boolean

    fun ensureStreamServer(onPhoneNetworkDrop: () -> Unit, onPageRelay: () -> Unit)
    fun cancelActiveStreams()
    fun stopStreamServer()
    fun setAllowedClient(ip: String?)
    fun localIpAddress(): String?
    fun hasLanNetwork(): Boolean
    fun urlFor(session: MediaStreamServer.Session): String
    fun subtitlesUrlFor(session: MediaStreamServer.Session): String?
    fun setContentType(session: MediaStreamServer.Session, mimeType: String)
    fun seekHls(session: MediaStreamServer.Session, targetSec: Double): MediaStreamServer.Session
    fun seekLiveHls(session: MediaStreamServer.Session, behindSec: Double): MediaStreamServer.Session = session
    fun withSubtitles(session: MediaStreamServer.Session, track: Subtitles.Track?): MediaStreamServer.Session

    fun upstreamHeaders(video: VideoUrl): Map<String, String>
    fun prepareStream(
        video: VideoUrl,
        headers: Map<String, String>,
        choice: StreamChoice,
        autoCapHeight: Int?,
        report: CastReport
    ): Pair<MediaStreamServer.Session, Int?>

    fun probeOptions(video: VideoUrl): StreamOptions
    fun loadSubtitles(
        video: VideoUrl,
        stream: MediaStreamServer.Session,
        headers: Map<String, String>,
        choice: StreamChoice,
        cancelled: () -> Boolean
    ): Subtitles.Track?

    suspend fun freshVideo(video: VideoUrl): VideoUrl?

    fun savedChoiceFor(device: DiscoveredDevice?, video: VideoUrl): StreamChoice
    fun rememberTv(locationUrl: String)
    /** Guarda lo elegido: la calidad para esa TV, el idioma de audio y todo junto para la serie del video. */
    fun rememberChoice(device: DiscoveredDevice, video: VideoUrl?, choice: StreamChoice)
    /** Si la página de [video] andaba y viene fallando seguido, qué decirle al usuario; null si no. */
    fun siteWarning(video: VideoUrl): String? = null
    /** El enlace de [video] no anda: vuelve a abrir su página y busca el video de nuevo. null si no se pudo. */
    suspend fun reopenPage(video: VideoUrl): VideoUrl? = null
    fun resumeAtFor(video: VideoUrl): Long?
    fun recordHistory(video: VideoUrl, title: String, deviceName: String, resetProgress: Boolean)
    fun updateHistoryProgress(pageUrl: String?, streamUrl: String, positionMs: Long, durationMs: Long)
    fun nextFromQueue(): VideoUrl?
    /** Ajuste "Siguiente episodio automático" (el botón Siguiente anda igual aunque esté apagado). */
    fun autoNextEpisode(): Boolean = true
    fun takeFromQueue(video: VideoUrl): VideoUrl?
    fun prependToQueue(video: VideoUrl)

    fun stopPlaybackService()
    fun showMessage(message: String)
    fun openReport(device: DiscoveredDevice, video: VideoUrl): CastReport
    fun activeReport(): CastReport?
    fun closeReport(report: CastReport, result: String): String?
    fun nowMs(): Long
    fun isInteractive(): Boolean = true
    fun isPowerSaveMode(): Boolean = false

    fun prepareScreenMirror(hub: ScreenMirrorHub, stats: StreamStats): MediaStreamServer.Session =
        MediaStreamServer.Session(
            id = "screen-mirror",
            kind = MediaStreamServer.Kind.SCREEN_MIRROR,
            sourceUrl = CastSessionEngine.SCREEN_MIRROR_URI,
            headers = emptyMap(),
            stats = stats,
            screenMirrorHub = hub
        )

    fun stopScreenMirror() {}
}

internal data class EngineConfig(
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val pollIntervalMs: Long = 1_000L,
    val volumePollEvery: Int = 5,
    val volumeHoldMs: Long = 3_000L,
    val seekDebounceMs: Long = 700L,
    val choiceDebounceMs: Long = 1_500L,
    val resumeRewindMs: Long = 3_000L,
    val wifiSettleMs: Long = 1_000L,
    val wifiWaitMs: Long = 15_000L,
    val wifiPollStepMs: Long = 500L,
    val seekWhenPlayingAttempts: Int = 180,
    val seekWhenPlayingIntervalMs: Long = 500L,
    val progressSaveEvery: Int = 10,
    val naturalEndMs: Long = 30_000L,
    val minAutoHeight: Int = 360,
    val previousCastTtlMs: Long = CastSessionEngine.PREVIOUS_CAST_TTL_MS,
    val watcherFactory: () -> PlaybackWatcher = { PlaybackWatcher() },
    val stallDetectorFactory: () -> StallDetector = { StallDetector() },
    val recoveryFactory: () -> NetworkDropRecovery = { NetworkDropRecovery() },
    val idlePollIntervalMs: Long = pollIntervalMs * 4L,
    val powerSaveAutoHeight: Int = 720
)

private data class PreviousCastSnapshot(
    val video: VideoUrl,
    val title: String,
    val positionMs: Long,
    val choice: StreamChoice,
    val expiresAtMs: Long
)

/**
 * Máquina de estados y orquestación de sesiones DLNA: inicio de cast, polling de estado,
 * debounces de salto/calidad, degradación automática ante trabas, avance de cola, recuperación
 * tras cortes de Wi-Fi y control de volumen.
 */
internal class CastSessionEngine(
    private val env: CastEnvironment,
    private val scope: CoroutineScope,
    private val config: EngineConfig = EngineConfig()
) {
    private val _sessionState = MutableStateFlow(CastSessionState())
    val sessionState: StateFlow<CastSessionState> = _sessionState.asStateFlow()

    private val _failure = MutableStateFlow<CastFailure?>(null)
    val failure: StateFlow<CastFailure?> = _failure.asStateFlow()

    private val _options = MutableStateFlow(StreamOptions())
    val options: StateFlow<StreamOptions> = _options.asStateFlow()

    private val _choice = MutableStateFlow(StreamChoice())
    val choice: StateFlow<StreamChoice> = _choice.asStateFlow()

    /**
     * Cada cast y cada Stop toman un número nuevo. Las tareas largas (preparar el stream, esperar al
     * TV) revisan que el suyo siga vigente antes de tocar el estado: si no, un Stop lento pisaba el
     * cast que el usuario había empezado después (y le apagaba el servidor).
     */
    private val generation = AtomicInteger()

    @Volatile private var currentDevice: DiscoveredDevice? = null
    val currentTvLocation: String? get() = currentDevice?.locationUrl
    /** TV en preparación mientras se resuelve o abre un stream (permite Siguiente/Anterior sin esperar al TV). */
    @Volatile private var pendingDevice: DiscoveredDevice? = null
    /** Stream que está consumiendo el TV ahora (cambia en cada seek de HLS). */
    @Volatile private var currentStream: MediaStreamServer.Session? = null
    /** Pedidos del TV al celular que ya había al mandarle el stream actual (para ver si lo pidió). */
    @Volatile private var requestsAtSend = 0
    /** Video mandado al TV hasta la consulta anterior (para ver si sigue recibiendo). */
    @Volatile private var bytesAtLastPoll = 0L
    /** Ya se le mandó el video una segunda vez porque no arrancó: no se insiste más. */
    @Volatile private var resent = false
    /** Hay un cambio de calidad o audio esperando: un cambio de subtítulos encima no puede reusar el stream. */
    @Volatile private var pendingRestream = false
    /** Hay un cambio de subtítulos esperando: si se salta en el medio, tiene que llegar igual. */
    @Volatile private var pendingSubtitles = false
    @Volatile private var seekInProgress = false
    /** Cada salto / re-stream toma un token: un finally viejo nunca pisa un seek/recovery más nuevo. */
    private val seekToken = AtomicInteger()
    /** Destino del salto que espera a que el usuario deje de tocar ±10s. */
    @Volatile private var pendingSeekTarget: Long? = null
    @Volatile private var pendingLiveBehindTarget: Long? = null
    @Volatile private var currentTitle = DEFAULT_TITLE
    /** El video que se está mandando y con qué calidad/audio (para cambiarlos o bajar la calidad). */
    @Volatile private var currentVideo: VideoUrl? = null
    @Volatile private var currentChoice = StreamChoice()
    @Volatile private var lastFailedCast: Triple<DiscoveredDevice, VideoUrl, StreamChoice>? = null
    /** Tope que puso la app sola porque la tele se trababa (en automático). */
    @Volatile private var autoCapHeight: Int? = null
    private val stalls = config.stallDetectorFactory()
    @Volatile private var pollCount = 0
    @Volatile private var lastTransportState: String? = null
    private val watcher = config.watcherFactory()
    private val recovery = config.recoveryFactory()
    // Se tocan desde varias corrutinas (C-1)
    private val stateLock = Any()
    private val seekLock = Any()
    @Volatile private var castJob: Job? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var seekJob: Job? = null
    private val commandMutex = Mutex()

    /** Último volumen pedido por la barra: CONFLATED descarta los intermedios si el TV va más lento. */
    private val volumeRequests = Channel<Int>(Channel.CONFLATED)
    @Volatile private var volumeChangedAt = 0L
    private val muteRequests = Channel<Boolean>(Channel.CONFLATED)
    @Volatile private var muteChangedAt = 0L
    @Volatile private var volumeBeforeMute: Int? = null
    @Volatile private var muteFallbackActive = false
    /** La tele está muda solo porque el sonido sale por el celular: al terminar hay que devolvérselo. */
    @Volatile private var mutedForPhoneAudio = false
    /** Se cambió de tele con el sonido en el celular: la nueva se silencia cuando reciba el video. */
    @Volatile private var muteNextDevice = false
    /**
     * La tele que tiene un video nuestro en pantalla. [currentDevice] es null mientras se busca el siguiente,
     * pero la tele sigue mostrando el anterior: hay que poder pararla y devolverle el sonido.
     */
    @Volatile private var playingDevice: DiscoveredDevice? = null
    /** El video que se sacó de la cola y todavía se está buscando: si se vuelve atrás, regresa a la cola. */
    @Volatile private var switching: Switching? = null
    @Volatile private var sleepJob: Job? = null
    @Volatile private var sleepTimerEndMs: Long? = null
    @Volatile private var sleepAfterCurrent = false
    private val sleepToken = AtomicInteger()
    @Volatile private var previousCast: PreviousCastSnapshot? = null
    @Volatile private var previousExpiryJob: Job? = null
    private val previousToken = AtomicInteger()

    private class Switching(val fromQueue: VideoUrl?)

    init {
        // RenderingControl es independiente de AVTransport: no espera al commandMutex (un seek de
        // HLS lo retiene ~1 s y la barra se sentiría trabada).
        scope.launch {
            for (level in volumeRequests) {
                val device = currentDevice ?: continue
                if (!env.setVolume(device, level)) Log.w(TAG, "El TV rechazó SetVolume($level)")
            }
        }
        scope.launch {
            for (muted in muteRequests) {
                val device = currentDevice ?: continue
                if (!env.setMute(device, muted)) {
                    Log.w(TAG, "El TV rechazó SetMute($muted): fallback por volumen")
                    if (muted) {
                        muteFallbackActive = true
                        sendVolume(0, fromMuteFallback = true)
                    } else {
                        muteFallbackActive = false
                        val restore = volumeBeforeMute?.takeIf { it > 0 } ?: 25
                        volumeBeforeMute = null
                        sendVolume(restore, fromMuteFallback = true)
                    }
                } else {
                    muteFallbackActive = false
                    if (!muted) volumeBeforeMute = null
                }
            }
        }
    }

    fun startCast(device: DiscoveredDevice, video: VideoUrl, choice: StreamChoice? = null) {
        synchronized(stateLock) {
            if (currentDevice != null) saveProgress()
            clearPreviousCastLocked()
            castJob?.cancel()
            val gen = generation.incrementAndGet()
            stopPolling()
            lastTransportState = null
            cancelPendingSeek()
            currentDevice = null
            pendingDevice = device
            currentStream = null
            env.setAllowedClient(null)
            env.stopScreenMirror()
            castJob = scope.launch { castToInternal(device, video, choice, expectedGen = gen) }
        }
    }

    fun startScreenMirror(
        device: DiscoveredDevice,
        title: String,
        quality: Int,
        openMirror: suspend (onSystemStop: () -> Unit) -> ScreenMirrorHub
    ) {
        val gen = synchronized(stateLock) {
            if (currentDevice != null) saveProgress()
            switching = null
            // Al duplicar la pantalla se apaga la escucha en el celular: el sonido vuelve a la tele
            muteNextDevice = false
            takeSoundBack()?.let { giveSoundBack -> scope.launch { giveSoundBack() } }
            clearPreviousCastLocked()
            castJob?.cancel()
            val g = generation.incrementAndGet()
            stopPolling()
            lastTransportState = null
            cancelPendingSeek()
            currentDevice = null
            pendingDevice = device
            currentStream = null
            env.setAllowedClient(null)
            env.stopScreenMirror()
            val mirrorVideo = VideoUrl(SCREEN_MIRROR_URI, StreamType.WEBSOCKET, title = title)
            currentVideo = mirrorVideo
            currentTitle = title
            currentChoice = StreamChoice(maxHeight = quality)
            _choice.value = currentChoice
            _options.value = StreamOptions()
            autoCapHeight = null
            sleepAfterCurrent = false
            muteFallbackActive = false
            volumeBeforeMute = null
            pollCount = 0
            bytesAtLastPoll = 0L
            recovery.reset()
            resent = false
            lastFailedCast = null
            _failure.value = null
            val activeSleepEnd = sleepTimerEndMs
            _sessionState.value = CastSessionState(
                isCasting = true,
                deviceName = device.friendlyName,
                videoTitle = title,
                isBuffering = true,
                quality = quality,
                sleepTimerEndMs = activeSleepEnd,
                isScreenMirroring = true,
                isWebReceiver = WebReceiverController.isWebReceiver(device)
            )
            g
        }
        synchronized(stateLock) {
            if (!isCurrent(gen)) return
            castJob = scope.launch(config.ioDispatcher) {
                castScreenMirrorInternal(device, title, quality, gen, openMirror)
            }
        }
    }

    private suspend fun castScreenMirrorInternal(
        device: DiscoveredDevice,
        title: String,
        quality: Int,
        expectedGen: Int,
        openMirror: suspend (onSystemStop: () -> Unit) -> ScreenMirrorHub
    ) {
        if (!isCurrent(expectedGen)) return
        val mirrorVideo = VideoUrl(SCREEN_MIRROR_URI, StreamType.WEBSOCKET, title = title)
        val report = synchronized(stateLock) {
            if (!isCurrent(expectedGen)) return
            env.openReport(device, mirrorVideo)
        }
        env.ensureStreamServer(::onPhoneNetworkDrop, ::onPageRelay)
        env.cancelActiveStreams()

        commandMutex.withLock {
            if (!isCurrent(expectedGen)) return@withLock
            val hub = try {
                openMirror {
                    if (isCurrent(expectedGen)) {
                        env.showMessage("Se detuvo la transmisión de pantalla")
                        stop()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo iniciar la captura de pantalla: ${e.message}")
                report.prepareFailed(e.message ?: e.javaClass.simpleName)
                fail(expectedGen, device, "No se pudo transmitir la pantalla: ${e.message}")
                return@withLock
            }
            val stream = env.prepareScreenMirror(hub, report.stats)
            if (!isCurrent(expectedGen)) {
                env.stopScreenMirror()
                env.cancelActiveStreams()
                return@withLock
            }
            currentDevice = device
            playingDevice = device
            currentStream = stream
            val result = sendStreamToTv(device, stream)
            if (!isCurrent(expectedGen)) return@withLock
            when (result) {
                is DlnaController.CastResult.Ok -> {
                    env.rememberTv(device.locationUrl)
                    startPolling(device, expectedGen)
                }
                is DlnaController.CastResult.Failed -> {
                    fail(expectedGen, device, result.message)
                }
            }
        }
    }

    fun currentCastVideo(): VideoUrl? = currentVideo

    fun currentDevice(): DiscoveredDevice? = currentDevice

    fun retryLastCast() {
        val retry = lastFailedCast ?: return
        lastFailedCast = null
        _failure.value = null
        startCast(retry.first, retry.second, retry.third)
    }

    fun startRecast(
        device: DiscoveredDevice,
        video: VideoUrl,
        fromStart: Boolean = false,
        choice: StreamChoice? = null
    ) {
        synchronized(stateLock) {
            if (currentDevice != null) saveProgress()
            clearPreviousCastLocked()
            castJob?.cancel()
            val gen = generation.incrementAndGet()
            stopPolling()
            lastTransportState = null
            cancelPendingSeek()
            currentDevice = null
            pendingDevice = device
            currentStream = null
            env.setAllowedClient(null)
            launchResolvedCast(
                device = device,
                target = video,
                gen = gen,
                startAtMs = if (fromStart) 0L else null,
                choice = choice,
                preservePrevious = false
            )
        }
    }

    /** El próximo de la cola; si está vacía, el próximo capítulo de la serie. */
    fun playNext() = switchQueueCast {
        env.nextFromQueue()?.let { it to Switching(fromQueue = it) }
            ?: currentVideo?.nextEpisode()?.let { it to Switching(fromQueue = null) }
    }

    /** La página terminó de mostrar sus links después de mandar el video: ahora se sabe cuál sigue. */
    fun onNextEpisodeFound(pageUrl: String, nextPage: String) = synchronized(stateLock) {
        val video = currentVideo?.takeIf { it.pageUrl == pageUrl && it.nextPage == null } ?: return
        currentVideo = video.copy(nextPage = nextPage)
        _sessionState.update { it.copy(hasNextEpisode = it.isCasting) }
    }

    fun playFromQueue(video: VideoUrl) = switchQueueCast { env.takeFromQueue(video)?.let { it to Switching(fromQueue = it) } }

    fun playPrevious() {
        val (device, snapshot, gen) = synchronized(stateLock) {
            val d = currentDevice ?: pendingDevice ?: return
            val snap = previousCast ?: return
            if (env.nowMs() >= snap.expiresAtMs) {
                clearPreviousCastLocked()
                return
            }
            // Si el siguiente todavía se estaba buscando, [currentVideo] es el mismo al que se vuelve
            val waiting = switching
            switching = null
            val returningVideo = if (waiting != null) waiting.fromQueue else currentVideo
            if (returningVideo != null) {
                env.prependToQueue(returningVideo)
            }
            saveProgress()
            clearPreviousCastLocked()
            castJob?.cancel()
            val g = generation.incrementAndGet()
            stopPolling()
            cancelPendingSeek()
            currentDevice = null
            pendingDevice = d
            currentStream = null
            env.setAllowedClient(null)
            sleepAfterCurrent = false
            _sessionState.update {
                it.copy(
                    isBuffering = true,
                    videoTitle = snap.title,
                    sleepAfterCurrent = false,
                    previousVideoTitle = null,
                    previousVideoPositionMs = 0L,
                    previousVideoExpiresAtMs = null
                )
            }
            Triple(d, snap, g)
        }
        launchResolvedCast(
            device = device,
            target = snapshot.video,
            gen = gen,
            startAtMs = snapshot.positionMs.coerceAtLeast(0L),
            choice = snapshot.choice,
            preservePrevious = false
        )
    }

    private fun switchQueueCast(pickVideo: () -> Pair<VideoUrl, Switching>?) {
        val (device, picked, gen) = synchronized(stateLock) {
            val d = currentDevice ?: pendingDevice ?: return
            val prevVideo = currentVideo
            val prevTitle = currentTitle
            val prevPositionMs = _sessionState.value.positionMs.coerceAtLeast(0L)
            val prevChoice = currentChoice
            val (n, origin) = pickVideo() ?: return
            switching = origin
            saveProgress()
            // El espejo de pantalla no se puede retomar: volver a él exige otro permiso de captura
            if (prevVideo != null && prevVideo.url != SCREEN_MIRROR_URI) {
                rememberPreviousCastLocked(prevVideo, prevTitle, prevPositionMs, prevChoice)
            } else {
                clearPreviousCastLocked()
            }
            val activePrevious = previousCast
            castJob?.cancel()
            val g = generation.incrementAndGet()
            stopPolling()
            cancelPendingSeek()
            currentDevice = null
            pendingDevice = d
            currentStream = null
            env.setAllowedClient(null)
            sleepAfterCurrent = false
            _sessionState.update {
                it.copy(
                    isBuffering = true,
                    videoTitle = titleOf(n),
                    hasNextEpisode = false,
                    sleepAfterCurrent = false,
                    previousVideoTitle = activePrevious?.title,
                    previousVideoPositionMs = activePrevious?.positionMs ?: 0L,
                    previousVideoExpiresAtMs = activePrevious?.expiresAtMs
                )
            }
            Triple(d, n, g)
        }
        launchResolvedCast(
            device = device,
            target = picked,
            gen = gen,
            startAtMs = null,
            choice = null,
            preservePrevious = true
        )
    }

    private fun launchResolvedCast(
        device: DiscoveredDevice,
        target: VideoUrl,
        gen: Int,
        startAtMs: Long? = null,
        choice: StreamChoice? = null,
        preservePrevious: Boolean = false
    ) {
        synchronized(stateLock) {
            if (!isCurrent(gen)) return
            castJob = scope.launch {
                val resolved = env.freshVideo(target)
                if (!isCurrent(gen)) return@launch
                if (resolved != null) {
                    castToInternal(
                        device = device,
                        video = resolved,
                        choice = choice,
                        startMs = startAtMs,
                        expectedGen = gen,
                        preservePrevious = preservePrevious,
                        mayReopen = !target.isPendingPage
                    )
                } else {
                    synchronized(stateLock) {
                        if (isCurrent(gen)) {
                            clearPreviousCastLocked()
                            _sessionState.value = CastSessionState(isCasting = false, deviceName = device.friendlyName)
                            releaseCast()
                        }
                    }
                }
            }
        }
    }

    suspend fun castTo(
        device: DiscoveredDevice,
        video: VideoUrl,
        choice: StreamChoice? = null,
        startMs: Long? = null
    ) = castToInternal(device, video, choice, startMs, expectedGen = null, preservePrevious = false)

    private suspend fun castToInternal(
        device: DiscoveredDevice,
        video: VideoUrl,
        choice: StreamChoice? = null,
        startMs: Long? = null,
        expectedGen: Int? = null,
        preservePrevious: Boolean = false,
        /**
         * Si el enlace venció, se vuelve a abrir la página: lo que viene del historial o la cola, y lo de
         * VK y parecidos, que también vence en una pestaña que quedó abierta.
         */
        mayReopen: Boolean = PageVideoResolver.siteOf(video.pageUrl) != null
    ): Unit = withContext(config.ioDispatcher) {
        Log.i(TAG, "Casteando [${video.type.name}] a '${device.friendlyName}': ${video.url}")
        lateinit var report: CastReport
        lateinit var title: String
        lateinit var effectiveChoice: StreamChoice
        val gen = synchronized(stateLock) {
            val g = if (expectedGen != null) {
                if (!isCurrent(expectedGen)) return@withContext
                expectedGen
            } else {
                generation.incrementAndGet()
            }
            pendingRestream = false
            pendingSubtitles = false
            switching = null
            moveSoundTo(device)
            // Lo que se estaba viendo queda en el historial donde iba, no donde se guardó por última vez
            if (currentDevice != null) saveProgress()
            if (!preservePrevious) clearPreviousCastLocked()
            val activePrevious = if (preservePrevious) {
                previousCast?.takeIf { env.nowMs() < it.expiresAtMs }
            } else {
                null
            }
            stopPolling()
            cancelPendingSeek()
            currentDevice = null
            pendingDevice = device
            currentStream = null
            env.setAllowedClient(null)
            env.stopScreenMirror()
            report = env.openReport(device, video)
            lastFailedCast = null
            _failure.value = null
            recovery.reset()
            resent = false
            pollCount = 0
            lastTransportState = null
            bytesAtLastPoll = 0L
            title = video.title ?: DEFAULT_TITLE
            effectiveChoice = choice ?: env.savedChoiceFor(device, video)
            currentVideo = video
            currentChoice = effectiveChoice
            _choice.value = effectiveChoice
            autoCapHeight = if (effectiveChoice.maxHeight == null && env.isPowerSaveMode()) {
                report.step("Ahorro de batería activo: calidad automática limitada a ${config.powerSaveAutoHeight}p")
                config.powerSaveAutoHeight
            } else {
                null
            }
            _options.value = StreamOptions()
            sleepAfterCurrent = false
            if (!mutedForPhoneAudio) {
                // Con el sonido en el celular se guardan: dicen cómo devolvérselo a la tele al terminar
                muteFallbackActive = false
                volumeBeforeMute = null
            }
            val activeSleepEnd = sleepTimerEndMs
            // Se publica isCasting=true antes de arrancar CastPlaybackService para evitar carreras de cierre inicial
            _sessionState.value = CastSessionState(
                isCasting = true,
                deviceName = device.friendlyName,
                videoTitle = title,
                isBuffering = true,
                sleepTimerEndMs = activeSleepEnd,
                sleepAfterCurrent = false,
                previousVideoTitle = activePrevious?.title,
                previousVideoPositionMs = activePrevious?.positionMs ?: 0L,
                previousVideoExpiresAtMs = activePrevious?.expiresAtMs,
                isWebReceiver = WebReceiverController.isWebReceiver(device),
                hasNextEpisode = video.nextPage != null
            )
            g
        }

        if (!isCurrent(gen)) return@withContext
        env.ensureStreamServer(::onPhoneNetworkDrop, ::onPageRelay)
        env.cancelActiveStreams()

        var expired: String? = null
        commandMutex.withLock {
            if (!isCurrent(gen)) return@withLock
            val headers = env.upstreamHeaders(video)
            val (prepared, quality) = try {
                env.prepareStream(video, headers, effectiveChoice, autoCapHeight, report)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo preparar el stream: ${e.message}")
                if (mayReopen && video.pageUrl != null) {
                    expired = e.message ?: e.javaClass.simpleName
                    return@withLock
                }
                report.prepareFailed(e.message ?: e.javaClass.simpleName)
                fail(gen, device, "No se pudo abrir el video: ${e.message}")
                return@withLock
            }
            if (!isCurrent(gen)) {
                env.cancelActiveStreams()
                return@withLock
            }
            Log.i(TAG, "Stream local [${prepared.kind}] (variante: ${prepared.hls?.variant?.url})")
            if (prepared.hls?.audioMissing == true) {
                env.showMessage("Este video trae el sonido por separado y no se pudo mezclar: en el TV se va a ver sin sonido.")
            }

            // Seguir donde se había dejado (en HLS es arrancar el stream ahí; en MP4, saltar cuando abra)
            val resumeAt = (startMs ?: env.resumeAtFor(video))?.takeIf { it > 0 && !prepared.isLive }
            val positioned = if (resumeAt != null && prepared.isHls) seekOrFail(gen, device) { env.seekHls(prepared, resumeAt / 1000.0) } ?: return@withLock else prepared
            if (resumeAt != null) {
                report.step("Arranca en ${clock(resumeAt)}" + if (startMs == null) " (donde se había dejado)" else "")
            }

            val subtitles = env.loadSubtitles(video, positioned, headers, effectiveChoice) { !isCurrent(gen) }
            if (!isCurrent(gen)) {
                env.cancelActiveStreams()
                return@withLock
            }
            val stream = if (subtitles != null) env.withSubtitles(positioned, subtitles) else positioned
            warnMissingSubtitles(effectiveChoice, subtitles)
            report.step(
                subtitles?.let { "Subtítulos para el TV: ${if (it.live != null) "en vivo" else "${it.cues.size} líneas"} (${it.language ?: "sin idioma"}) de ${it.source.substringBefore('?')}" }
                    ?: "Sin subtítulos para el TV"
            )

            _sessionState.update {
                it.copy(
                    durationMs = (prepared.durationSec * 1000).toLong(),
                    canSeek = !prepared.isLive,
                    isLive = prepared.isLive,
                    liveDvrMs = (prepared.liveDvrSec * 1000).toLong(),
                    liveBehindMs = (stream.liveBehindSec * 1000).toLong(),
                    quality = quality,
                    positionMs = resumeAt ?: 0L,
                    resumedFromMs = resumeAt?.takeIf { startMs == null }
                )
            }
            currentDevice = device
            playingDevice = device
            currentStream = stream
            currentTitle = title
            // Las opciones (para cambiar la calidad desde el control remoto) se buscan sin demorar el envío
            scope.launch { env.probeOptions(video).let { if (isCurrent(gen)) _options.value = it } }

            val result = sendStreamToTv(device, stream)
            if (!isCurrent(gen)) return@withLock
            when (result) {
                is DlnaController.CastResult.Ok -> {
                    env.rememberTv(device.locationUrl)
                    env.recordHistory(video, title, device.friendlyName, resetProgress = startMs == 0L)
                    muteIfSoundIsOnPhone()
                    if (resumeAt != null && startMs == null) {
                        env.showMessage("Sigue desde ${clock(resumeAt)}, donde lo habías dejado")
                    }
                    if (resumeAt != null && !stream.isHls) {
                        val token = seekToken.get()
                        scope.launch { seekWhenPlaying(device, gen, token, resumeAt) }
                    }
                    startPolling(device, gen)
                }
                is DlnaController.CastResult.Failed -> {
                    fail(gen, device, result.message)
                }
            }
        }
        // Fuera del candado: abrir la página tarda y mientras tanto se tiene que poder detener
        expired?.let { reason ->
            report.step("El enlace guardado no abrió ($reason): se vuelve a abrir la página")
            env.showMessage("El enlace guardado venció: buscando el video de nuevo…")
            val again = env.reopenPage(video)
            if (!isCurrent(gen)) return@let
            if (again == null) {
                report.prepareFailed(reason)
                fail(gen, device, "No se pudo abrir el video: $reason")
            } else {
                castToInternal(device, again, choice, startMs, expectedGen = gen, preservePrevious = preservePrevious, mayReopen = false)
            }
        }
    }

    /** Sin esto, los subtítulos elegidos a mano que no cargaban simplemente no aparecían. */
    private fun warnMissingSubtitles(choice: StreamChoice, track: Subtitles.Track?) {
        if (track == null && choice.subtitles != false && choice.subtitleUrl != null) {
            env.showMessage("No se pudieron cargar los subtítulos elegidos: el video va sin ellos.")
        }
    }

    private fun isCurrent(gen: Int) = generation.get() == gen

    fun restartFromBeginning() {
        _sessionState.update { it.copy(resumedFromMs = null) }
        val duration = _sessionState.value.durationMs
        if (duration > 0) {
            currentVideo?.let { env.updateHistoryProgress(it.pageUrl, it.url, 0L, duration) }
        }
        seekTo(0)
    }

    fun changeChoice(choice: StreamChoice) {
        val device = currentDevice ?: return
        if (choice == currentChoice && !(choice.maxHeight == null && autoCapHeight != null)) return
        env.rememberChoice(device, currentVideo, choice)
        val previous = currentChoice
        currentChoice = choice
        _choice.value = choice
        // Con el celular convirtiendo o dibujando los subtítulos, cambiarlos cambia el video: hay que armarlo de nuevo
        val onlySubtitles = choice != previous && choice.maxHeight == previous.maxHeight && choice.audioKey == previous.audioKey &&
            choice.conversion == previous.conversion && !choice.conversion.isActive
        if (!onlySubtitles) autoCapHeight = null
        val subDesc = when {
            choice.subtitles == false -> "no"
            !choice.subtitleUrl.isNullOrBlank() -> "${choice.subtitleLabel ?: choice.subtitleUrl}"
            choice.subtitles == true -> "automáticos (sí)"
            else -> "según Ajustes"
        }
        val offsetDesc = if (choice.subtitleOffsetMs != 0L) " (${Subtitles.formatOffset(choice.subtitleOffsetMs)})" else ""
        env.activeReport()?.step(
            "Se cambió a: calidad ${choice.maxHeight?.let { "${it}p" } ?: "automática"}, audio ${choice.audioKey ?: "automático"}, subtítulos $subDesc$offsetDesc"
        )
        restreamWithChoice(
            device, generation.get(), debounceMs = config.choiceDebounceMs,
            // Si en la espera ya había un cambio de calidad o audio, hay que armar el stream igual
            reuseStream = onlySubtitles && !pendingRestream
        )
    }

    private fun onStalling(device: DiscoveredDevice, gen: Int) {
        if (currentChoice.maxHeight != null) return // el usuario eligió una calidad fija: se respeta
        val quality = _sessionState.value.quality ?: return
        val options = currentVideo?.split?.let { split ->
            StreamOptions(heights = split.videoOptions.mapNotNull { it.height })
        } ?: _options.value
        val lower = options.lowerThan(quality)?.takeIf { it >= config.minAutoHeight } ?: return
        Log.w(TAG, "La tele se traba en ${quality}p: se baja a ${lower}p")
        env.activeReport()?.step("La tele se trababa en ${quality}p: se baja sola a ${lower}p")
        env.showMessage("La tele se trababa: bajé la calidad a ${lower}p")
        autoCapHeight = lower
        restreamWithChoice(device, gen)
    }

    /** @param reuseStream solo cambiaron los subtítulos: sirve el mismo video, sin volver a pedirlo. */
    private fun restreamWithChoice(device: DiscoveredDevice, gen: Int, debounceMs: Long = 0L, reuseStream: Boolean = false) {
        val video = currentVideo ?: return
        if (reuseStream) pendingSubtitles = true else pendingRestream = true
        val position = _sessionState.value.positionMs
        val behindMs = _sessionState.value.liveBehindMs
        synchronized(seekLock) {
            cancelPendingSeek()
            seekInProgress = true
            _sessionState.update { it.copy(isBuffering = true) }
            val nextToken = seekToken.incrementAndGet()
            seekJob = scope.launch {
                var needsSeek = false
                try {
                    if (debounceMs > 0) delay(debounceMs)
                    if (!isCurrent(gen) || seekToken.get() != nextToken) return@launch
                    commandMutex.withLock {
                        if (!isCurrent(gen) || seekToken.get() != nextToken) return@withLock
                        val report = env.activeReport() ?: return@withLock
                        env.cancelActiveStreams()
                        val headers = env.upstreamHeaders(video)
                        val current = currentStream?.takeIf { reuseStream && !it.isLive }
                        val (prepared, quality) = try {
                            if (current != null) env.withSubtitles(current, null) to _sessionState.value.quality
                            else env.prepareStream(video, headers, currentChoice, autoCapHeight, report)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            report.prepareFailed(e.message ?: e.javaClass.simpleName)
                            fail(gen, device, "No se pudo cambiar la calidad: ${e.message}")
                            return@withLock
                        }
                        val positioned = seekOrFail(gen, device) {
                            when {
                                prepared.isHls && !prepared.isLive && (position > 0 || prepared.startOffsetSec > 0.0) -> env.seekHls(prepared, position / 1000.0)
                                // Quien había retrocedido en un vivo sigue donde estaba, no salta al borde
                                prepared.isLive && prepared.hls != null && prepared.liveDvrSec > 0 &&
                                    behindMs > prepared.liveBehindSec * 1000 + LIVE_EDGE_TOLERANCE_MS -> env.seekLiveHls(prepared, behindMs / 1000.0)
                                else -> prepared
                            }
                        } ?: return@withLock
                        if (isCurrent(gen) && seekToken.get() == nextToken) {
                            pendingRestream = false
                            pendingSubtitles = true // faltan los subtítulos: un salto ahora no los puede perder
                            currentStream = positioned
                            _sessionState.update { it.copy(quality = quality) }
                        }
                        val subtitles = env.loadSubtitles(video, positioned, headers, currentChoice) {
                            !isCurrent(gen) || seekToken.get() != nextToken
                        }
                        val stream = if (subtitles != null) env.withSubtitles(positioned, subtitles) else positioned
                        if (!isCurrent(gen) || seekToken.get() != nextToken) return@withLock
                        warnMissingSubtitles(currentChoice, subtitles)
                        pendingSubtitles = false
                        currentStream = stream
                        _sessionState.update {
                            it.copy(
                                quality = quality,
                                positionMs = position,
                                liveDvrMs = if (stream.isLive) (stream.liveDvrSec * 1000).toLong() else it.liveDvrMs,
                                liveBehindMs = if (stream.isLive) (stream.liveBehindSec * 1000).toLong() else it.liveBehindMs
                            )
                        }
                        val result = sendStreamToTv(device, stream)
                        if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
                        else if (!stream.isHls && position > 0) needsSeek = true
                    }
                    if (needsSeek && isCurrent(gen) && seekToken.get() == nextToken) {
                        scope.launch { seekWhenPlaying(device, gen, nextToken, position) }
                    }
                } finally {
                    synchronized(seekLock) {
                        if (seekToken.get() == nextToken) {
                            pendingSeekTarget = null
                            seekInProgress = false
                        }
                    }
                }
            }
        }
    }

    private fun titleOf(next: VideoUrl): String =
        next.title ?: if (next.isPendingPage) "Próximo episodio…" else DEFAULT_TITLE

    private fun saveProgress(state: CastSessionState = _sessionState.value) {
        val video = currentVideo ?: return
        if (!state.canSeek || state.durationMs <= 0) return
        env.updateHistoryProgress(video.pageUrl, video.url, state.positionMs, state.durationMs)
    }

    private fun fail(gen: Int, device: DiscoveredDevice, message: String) {
        if (!generation.compareAndSet(gen, gen + 1)) return
        val nextGen = gen + 1
        Log.w(TAG, "Fin del cast: $message")
        val last = _sessionState.value
        val endedNaturally = message == PlaybackWatcher.STOPPED_ON_TV && last.canSeek && last.durationMs > 0 &&
            last.positionMs >= last.durationMs - config.naturalEndMs
        saveProgress(if (endedNaturally) last.copy(positionMs = last.durationMs) else last)
        val stopAfterCurrent = endedNaturally && synchronized(stateLock) { sleepAfterCurrent }
        if (stopAfterCurrent) {
            stopPolling()
            cancelPendingSeek()
            val report: CastReport?
            synchronized(stateLock) {
                if (!isCurrent(nextGen)) return
                cancelSleepTimerLocked()
                clearPreviousCastLocked()
                _sessionState.value = CastSessionState(isCasting = false, deviceName = device.friendlyName)
                report = env.activeReport()
                releaseCast()
            }
            lastFailedCast = null
            report?.let { env.closeReport(it, "temporizador cumplido al terminar el video") }
            env.showMessage("Temporizador cumplido: se detuvo al terminar el video")
            return
        }
        val next = if (endedNaturally) {
            env.nextFromQueue() ?: currentVideo?.nextEpisode()?.takeIf { env.autoNextEpisode() }
        } else {
            null
        }
        if (next != null) {
            stopPolling()
            cancelPendingSeek()
            val what = if (next.isPendingPage) "el próximo episodio" else "el próximo de la cola"
            env.activeReport()?.let { env.closeReport(it, "terminó; sigue $what") }
            env.showMessage(if (next.isPendingPage) "Buscando el próximo episodio…" else "Sigue: ${next.title ?: what}")
            _sessionState.update {
                it.copy(isBuffering = true, videoTitle = titleOf(next), sleepAfterCurrent = false, hasNextEpisode = false)
            }
            synchronized(stateLock) {
                if (!isCurrent(nextGen)) return@synchronized
                sleepAfterCurrent = false
                launchResolvedCast(device, next, nextGen)
            }
            return
        }
        stopPolling()
        cancelPendingSeek()
        val report: CastReport?
        val retryCandidate: VideoUrl?
        synchronized(stateLock) {
            if (!isCurrent(nextGen)) return
            cancelSleepTimerLocked()
            clearPreviousCastLocked()
            _sessionState.value = CastSessionState(isCasting = false, deviceName = device.friendlyName, error = message)
            report = env.activeReport()
            retryCandidate = currentVideo?.takeIf {
                it.url != SCREEN_MIRROR_URI && !message.contains("DRM", ignoreCase = true)
            }
            releaseCast()
        }
        val text = report?.let { env.closeReport(it, message) }
        if (report != null && text != null && report.failed) {
            val retryTarget = retryCandidate?.let { Triple(device, it, currentChoice) }
            lastFailedCast = retryTarget
            val diagnosis = report.diagnose()
            _failure.value = CastFailure(diagnosis.title, listOfNotNull(diagnosis.advice, retryCandidate?.let(env::siteWarning)).joinToString("\n\n"), text, canRetry = retryTarget != null)
        } else {
            lastFailedCast = null
            env.showMessage(message)
        }
    }

    fun dismissFailure() {
        lastFailedCast = null
        _failure.value = null
    }

    private fun forgetDevices() {
        currentDevice = null
        pendingDevice = null
        playingDevice = null
        switching = null
        muteNextDevice = false
    }

    private fun releaseCast() {
        cancelSleepTimerLocked()
        takeSoundBack()?.let { giveSoundBack -> scope.launch { giveSoundBack() } }
        muteFallbackActive = false
        volumeBeforeMute = null
        forgetDevices()
        currentStream = null
        env.setAllowedClient(null)
        env.stopScreenMirror()
        env.cancelActiveStreams()
        env.stopStreamServer()
        env.stopPlaybackService()
    }

    private fun cancelSleepTimerLocked() {
        sleepToken.incrementAndGet()
        sleepJob?.cancel()
        sleepJob = null
        sleepTimerEndMs = null
        sleepAfterCurrent = false
    }

    private fun clearPreviousCastLocked() {
        previousToken.incrementAndGet()
        previousExpiryJob?.cancel()
        previousExpiryJob = null
        previousCast = null
    }

    private fun rememberPreviousCastLocked(
        video: VideoUrl,
        title: String,
        positionMs: Long,
        choice: StreamChoice
    ) {
        val ttlMs = config.previousCastTtlMs
        if (ttlMs <= 0L) {
            clearPreviousCastLocked()
            return
        }
        val token = previousToken.incrementAndGet()
        previousExpiryJob?.cancel()
        val expiresAt = env.nowMs() + ttlMs
        previousCast = PreviousCastSnapshot(video, title, positionMs, choice, expiresAt)
        previousExpiryJob = scope.launch {
            delay(ttlMs)
            val expired = synchronized(stateLock) {
                if (previousToken.get() != token) false
                else {
                    previousCast = null
                    previousExpiryJob = null
                    true
                }
            }
            if (expired) {
                _sessionState.update {
                    it.copy(
                        previousVideoTitle = null,
                        previousVideoPositionMs = 0L,
                        previousVideoExpiresAtMs = null
                    )
                }
            }
        }
    }

    private suspend fun sendStreamToTv(device: DiscoveredDevice, stream: MediaStreamServer.Session): DlnaController.CastResult {
        val clientIp = device.address.ifBlank { runCatching { URI(device.locationUrl).host.orEmpty() }.getOrDefault("") }
            .takeIf { it.isNotBlank() }
        env.setAllowedClient(clientIp)
        val streamUrl = env.urlFor(stream)
        val isTs = stream.kind == MediaStreamServer.Kind.HLS_TS ||
            stream.kind == MediaStreamServer.Kind.CONVERTED_FILE ||
            stream.kind == MediaStreamServer.Kind.WEBSOCKET_TS ||
            stream.kind == MediaStreamServer.Kind.SCREEN_MIRROR
        val candidates = when {
            stream.kind == MediaStreamServer.Kind.LOCAL_FILE -> listOfNotNull(stream.contentType, "video/mp4").distinct()
            isTs -> DlnaController.TS_MIME_TYPES
            else -> DlnaController.MP4_MIME_TYPES
        }
        val mimeTypes = env.mimeTypesFor(device, candidates)
        val report = env.activeReport()
        report?.streamReady(stream, streamUrl)
        report?.protocolInfo = env.knownProtocolInfo(device)
        Log.i(TAG, "Enviando al TV '${device.friendlyName}' (${device.avTransportControlUrl}) como $mimeTypes: $streamUrl")
        requestsAtSend = stream.stats.totalConnections
        bytesAtLastPoll = stream.stats.totalBytesSent
        val result = env.cast(
            device, streamUrl, currentTitle, mimeTypes, seekable = !stream.isHls,
            subtitlesUrl = env.subtitlesUrlFor(stream), trace = { report?.step(it) }
        ) { mime ->
            env.setContentType(stream, mime)
        }
        Log.i(TAG, "Resultado del cast: $result")
        when (result) {
            is DlnaController.CastResult.Ok -> {
                watcher.restart(env.nowMs())
                stalls.reset()
            }
            is DlnaController.CastResult.Failed -> report?.castFailed(result.message)
        }
        return result
    }

    private fun startPolling(device: DiscoveredDevice, gen: Int) {
        stopPolling()
        pollJob = scope.launch {
            var tick = 0
            while (isActive && isCurrent(gen)) {
                val slowBefore = isSlowPollMode()
                val volumeStride = if (slowBefore) {
                    val ratio = (config.idlePollIntervalMs / config.pollIntervalMs.coerceAtLeast(1L)).toInt().coerceAtLeast(1)
                    ((config.volumePollEvery + ratio - 1) / ratio).coerceAtLeast(1)
                } else {
                    config.volumePollEvery
                }
                if (!seekInProgress) pollOnce(device, gen, refreshVolume = tick % volumeStride == 0)
                tick++
                delay(nextPollDelayMs())
            }
        }
    }

    private fun isSlowPollMode(): Boolean {
        val state = _sessionState.value
        val transport = lastTransportState
        if (seekInProgress || state.isBuffering) return false
        if (transport != "PLAYING" && transport != "PAUSED_PLAYBACK") return false
        return !env.isInteractive() || transport == "PAUSED_PLAYBACK"
    }

    private fun nextPollDelayMs(): Long =
        if (isSlowPollMode()) maxOf(config.pollIntervalMs, config.idlePollIntervalMs) else config.pollIntervalMs

    private fun stopPolling() {
        lastTransportState = null
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun pollOnce(device: DiscoveredDevice, gen: Int, refreshVolume: Boolean) {
        val info = env.getTransportInfo(device)
        // Si el TV no contesta, no tiene sentido esperar otros dos timeouts
        val position = if (info != null) env.getPositionInfo(device) else null
        val volumeHeld = env.nowMs() - volumeChangedAt < config.volumeHoldMs
        val muteHeld = muteFallbackActive || env.nowMs() - muteChangedAt < config.volumeHoldMs
        val volume = if (info != null && refreshVolume && !volumeHeld) env.getVolume(device) else null
        val muted = if (info != null && refreshVolume && !muteHeld) env.getMute(device) else null
        // El usuario pudo mover la barra o silenciar mientras esperábamos GetVolume/GetMute
        val effectiveVolume = if (env.nowMs() - volumeChangedAt < config.volumeHoldMs) null else volume
        val effectiveMute = if (muteFallbackActive || env.nowMs() - muteChangedAt < config.volumeHoldMs) null else muted
        val stream = currentStream
        // Un seek pudo empezar mientras consultábamos: estos datos ya son viejos
        if (seekInProgress || !isCurrent(gen)) return
        lastTransportState = info?.state
        env.activeReport()?.tvState(info?.state, info?.status, position?.positionMs)

        val tvAsked = stream?.let { it.stats.totalConnections > requestsAtSend }
        val bytesSent = stream?.stats?.totalBytesSent ?: 0L
        val tvReceiving = bytesSent > bytesAtLastPoll
        bytesAtLastPoll = bytesSent
        val sample = PlaybackWatcher.Sample(info?.state, info?.status, position?.trackUri, tvAsked, tvReceiving)
        watcher.check(env.nowMs(), sample, env.localIpAddress())?.let { reason ->
            if (!resent && PlaybackWatcher.worthResending(reason, sample)) resend(device, gen) else fail(gen, device, reason)
            return
        }
        if (info == null) return

        // En HLS el TV cuenta desde el inicio del stream actual, que tras un seek
        // arranca en startOffsetSec; la duración real la sabemos por el playlist.
        val offsetMs = if (stream?.isHls == true) (stream.startOffsetSec * 1000).toLong() else 0L
        val playlistDurationMs = ((stream?.durationSec ?: 0.0) * 1000).toLong()
        // Al parar, muchos TVs reportan RelTime = 00:00:00 durante los 3 s de confirmación de PlaybackWatcher
        val activePlayback = info.state == "PLAYING" || info.state == "PAUSED_PLAYBACK"
        _sessionState.update { current ->
            if (!current.isCasting) return@update current
            current.copy(
                isPlaying = info.state == "PLAYING",
                isBuffering = info.state == "TRANSITIONING",
                positionMs = if (activePlayback) position?.positionMs?.let { offsetMs + it } ?: current.positionMs else current.positionMs,
                durationMs = if (playlistDurationMs > 0) playlistDurationMs else position?.durationMs?.takeIf { it > 0 } ?: current.durationMs,
                volume = effectiveVolume ?: current.volume,
                isMuted = effectiveMute ?: current.isMuted
            )
        }
        if (++pollCount % config.progressSaveEvery == 0) saveProgress()
        if (stalls.update(env.nowMs(), info.state, position?.positionMs)) onStalling(device, gen)
    }

    private suspend fun resend(device: DiscoveredDevice, gen: Int) {
        resent = true
        env.activeReport()?.step("El TV no llegó a reproducir y quedó libre: se le manda el video de nuevo")
        _sessionState.update { it.copy(isBuffering = true) }
        commandMutex.withLock {
            val stream = currentStream ?: return
            if (!isCurrent(gen)) return
            if (stream.hls != null) {
                restreamHls(device, gen, stream, (stream.startOffsetSec * 1000).toLong())
            } else {
                val result = sendStreamToTv(device, stream)
                if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
            }
        }
    }

    fun stop() {
        Log.d(TAG, "Stop solicitado")
        val gen: Int
        val device: DiscoveredDevice?
        val activeReport: CastReport?
        val giveSoundBack: (suspend () -> Unit)?
        synchronized(stateLock) {
            castJob?.cancel()
            castJob = null
            gen = generation.incrementAndGet()
            device = currentDevice ?: playingDevice
            activeReport = env.activeReport()
            saveProgress()
            giveSoundBack = takeSoundBack()
            forgetDevices()
            currentStream = null
            env.setAllowedClient(null)
            cancelSleepTimerLocked()
            clearPreviousCastLocked()
            muteFallbackActive = false
            volumeBeforeMute = null
            stopPolling()
            cancelPendingSeek()
            _sessionState.value = CastSessionState()
        }
        activeReport?.let { env.closeReport(it, CastReport.STOPPED_BY_USER) }
        // Primero se corta la captura y el stream (el TV lo nota al instante) y se saca la notificación;
        // el Stop al TV puede tardar varios segundos si el TV no contesta
        env.stopScreenMirror()
        env.cancelActiveStreams()
        env.stopPlaybackService()
        scope.launch {
            // Antes de pararla: algunas teles no aceptan cambios de sonido sin nada en pantalla
            giveSoundBack?.invoke()
            if (device != null && isCurrent(gen)) env.stopRenderer(device)
            // Si mientras tanto el usuario casteó otra cosa, no hay que apagarle el servidor
            synchronized(stateLock) {
                if (isCurrent(gen)) releaseCast()
            }
        }
    }

    fun play() {
        Log.d(TAG, "Play solicitado")
        val device = currentDevice ?: return
        val gen = generation.get()
        scope.launch {
            commandMutex.withLock {
                if (!isCurrent(gen)) return@withLock
                if (env.play(device)) {
                    if (isCurrent(gen)) _sessionState.update { it.copy(isPlaying = true) }
                } else {
                    Log.w(TAG, "El TV rechazó Play")
                }
            }
        }
    }

    fun pause() {
        Log.d(TAG, "Pause solicitado")
        val device = currentDevice ?: return
        val gen = generation.get()
        scope.launch {
            commandMutex.withLock {
                if (!isCurrent(gen)) return@withLock
                if (env.pause(device)) {
                    if (isCurrent(gen)) _sessionState.update { it.copy(isPlaying = false) }
                } else {
                    Log.w(TAG, "El TV rechazó Pause")
                }
            }
        }
    }

    fun seekTo(positionMs: Long, debounceMs: Long = 0L) {
        val device = currentDevice ?: return
        if (currentStream == null || !_sessionState.value.canSeek) return
        val gen = generation.get()
        val duration = _sessionState.value.durationMs
        val maxTarget = (duration - 1000).coerceAtLeast(0)
        val target = if (duration > 0) positionMs.coerceIn(0, maxTarget) else positionMs.coerceAtLeast(0)
        Log.d(TAG, "Seek solicitado a $target ms")

        synchronized(seekLock) {
            if (!isCurrent(gen) || currentDevice !== device || currentStream == null) return
            pendingSeekTarget = target
            seekInProgress = true // el polling no debe pisar la posición mientras tanto
            _sessionState.update {
                if (debounceMs > 0) it.copy(positionMs = target)
                else it.copy(positionMs = target, isBuffering = true)
            }
            if (resumePendingChange(device, gen, config.choiceDebounceMs)) return

            val token = seekToken.incrementAndGet()
            seekJob?.cancel() // si el usuario salta varias veces seguidas, gana el último
            seekJob = scope.launch {
                try {
                    if (debounceMs > 0) delay(debounceMs)
                    if (!isCurrent(gen) || seekToken.get() != token) return@launch
                    _sessionState.update { it.copy(isBuffering = true) }
                    commandMutex.withLock {
                        if (!isCurrent(gen) || seekToken.get() != token) return@withLock
                        synchronized(seekLock) {
                            if (seekToken.get() == token) pendingSeekTarget = null
                        }
                        // Se lee acá y no al tocar: un salto anterior pudo haber reemplazado el stream
                        val stream = currentStream ?: return@withLock
                        if (stream.isHls) {
                            restreamHls(device, gen, stream, target)
                        } else if (!env.seek(device, target)) {
                            Log.w(TAG, "El TV rechazó Seek")
                        }
                    }
                } finally {
                    synchronized(seekLock) {
                        if (seekToken.get() == token) {
                            pendingSeekTarget = null
                            seekInProgress = false
                        }
                    }
                }
            }
        }
    }

    /**
     * Un salto cancela la tarea en curso. Si era un cambio de calidad, audio o subtítulos que todavía no
     * había llegado a la tele, se rearma con ese cambio en la posición nueva: el control ya lo muestra.
     */
    private fun resumePendingChange(device: DiscoveredDevice, gen: Int, debounceMs: Long): Boolean {
        if (!pendingRestream && !pendingSubtitles) return false
        restreamWithChoice(device, gen, debounceMs, reuseStream = !pendingRestream)
        return true
    }

    /** Saltar en un archivo convertido vuelve a abrirlo, y puede fallar: el envío termina con un aviso en vez de cerrar la app. */
    private suspend fun seekOrFail(gen: Int, device: DiscoveredDevice, seek: suspend () -> MediaStreamServer.Session): MediaStreamServer.Session? =
        try {
            seek()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            env.activeReport()?.prepareFailed(e.message ?: e.javaClass.simpleName)
            fail(gen, device, "No se pudo abrir el video en ese punto: ${e.message}")
            null
        }

    private suspend fun restreamHls(device: DiscoveredDevice, gen: Int, stream: MediaStreamServer.Session, targetMs: Long) {
        if (!isCurrent(gen)) return
        env.cancelActiveStreams()
        val next = seekOrFail(gen, device) { env.seekHls(stream, targetMs / 1000.0) } ?: return
        if (!isCurrent(gen)) return
        currentStream = next
        val result = sendStreamToTv(device, next)
        if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
    }

    internal fun onPhoneNetworkDrop() {
        val gen = generation.get()
        val device = currentDevice ?: return
        val stream = currentStream ?: return
        when (recovery.onDrop(env.nowMs())) {
            NetworkDropRecovery.Decision.SAME_DROP -> return
            NetworkDropRecovery.Decision.GIVE_UP -> {
                env.activeReport()?.step("Se cortó la red del celular otra vez (ya se retomó ${recovery.resumes} veces: no se retoma más)")
                return
            }
            NetworkDropRecovery.Decision.RESUME -> Unit
        }
        val position = (_sessionState.value.positionMs - config.resumeRewindMs).coerceAtLeast(0)
        synchronized(seekLock) {
            if (!isCurrent(gen) || currentDevice !== device || currentStream == null) return
            cancelPendingSeek()
            val token = seekToken.incrementAndGet()
            seekInProgress = true // el polling no tiene que dar por terminado el cast mientras se retoma
            _sessionState.update { it.copy(isBuffering = true) }
            seekJob = scope.launch {
                var needsSeek = false
                try {
                    val ready = waitForWifi()
                    if (!isCurrent(gen) || seekToken.get() != token) return@launch
                    env.activeReport()?.step(
                        "Se cortó la red del celular: " +
                            (if (ready) "se retoma" else "el Wi-Fi no volvió en ${config.wifiWaitMs / 1000} s, se intenta igual") +
                            if (stream.isLive) " (en vivo)" else " desde ${clock(position)}"
                    )
                    if (resumePendingChange(device, gen, debounceMs = 0L)) return@launch
                    commandMutex.withLock {
                        if (!isCurrent(gen) || seekToken.get() != token) return@withLock
                        val current = currentStream ?: return@withLock
                        if (current.hls != null || current.convertible != null) {
                            restreamHls(device, gen, current, position)
                        } else {
                            // MP4 / WebSocket / espejo de pantalla: reenvía la misma sesión; si admite salto se aplica luego
                            val result = sendStreamToTv(device, current)
                            if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
                            else if (!current.isHls && position > 0) needsSeek = true
                        }
                    }
                    if (needsSeek && isCurrent(gen) && seekToken.get() == token) {
                        scope.launch { seekWhenPlaying(device, gen, token, position) }
                    }
                } finally {
                    synchronized(seekLock) {
                        if (seekToken.get() == token) {
                            pendingSeekTarget = null
                            seekInProgress = false
                        }
                    }
                }
            }
        }
    }

    internal fun onPageRelay() {
        env.activeReport()?.step("El sitio no aceptó el WebSocket del celular: el video pasa por la página abierta")
        env.showMessage("Este video se retransmite desde la página: dejala abierta en el navegador de Castly mientras lo mirás.")
    }

    private suspend fun waitForWifi(): Boolean {
        delay(config.wifiSettleMs)
        val deadline = env.nowMs() + config.wifiWaitMs
        while (env.nowMs() < deadline) {
            if (env.hasLanNetwork() && env.localIpAddress() != null) return true
            delay(config.wifiPollStepMs)
        }
        return false
    }

    private suspend fun seekWhenPlaying(device: DiscoveredDevice, gen: Int, token: Int, positionMs: Long) {
        repeat(config.seekWhenPlayingAttempts) {
            if (!isCurrent(gen) || seekToken.get() != token) return
            if (env.getTransportInfo(device)?.state == "PLAYING") {
                commandMutex.withLock {
                    if (isCurrent(gen) && seekToken.get() == token) env.seek(device, positionMs)
                }
                return
            }
            delay(config.seekWhenPlayingIntervalMs)
        }
    }

    private fun clock(ms: Long): String {
        val total = ms / 1000
        return String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
    }

    private fun cancelPendingSeek() {
        synchronized(seekLock) {
            seekToken.incrementAndGet()
            seekJob?.cancel()
            seekJob = null
            pendingSeekTarget = null
            pendingLiveBehindTarget = null
            seekInProgress = false
        }
    }

    /** Vuelve al borde en vivo en una transmisión con DVR. */
    fun goLive() {
        seekLiveBehind(0L, debounceMs = 0L)
    }

    /**
     * Retrocede o adelanta dentro de la ventana DVR de un vivo HLS (`behindMs = 0` = en vivo).
     * Rearma el stream desde el segmento correspondiente y se lo vuelve a enviar al TV.
     */
    fun seekLiveBehind(behindMs: Long, debounceMs: Long = 0L) {
        val device = currentDevice ?: return
        val state = _sessionState.value
        val stream = currentStream ?: return
        if (!state.isLive || stream.hls == null) return
        if (behindMs > 0L && state.liveDvrMs <= 0L) return
        val gen = generation.get()
        val target = if (behindMs <= 0L) 0L else behindMs.coerceIn(0L, state.liveDvrMs)
        Log.d(TAG, "Seek DVR en vivo solicitado a -${target} ms del borde en vivo")

        synchronized(seekLock) {
            if (!isCurrent(gen) || currentDevice !== device || currentStream == null) return
            pendingLiveBehindTarget = target
            seekInProgress = true
            _sessionState.update {
                if (debounceMs > 0) it.copy(liveBehindMs = target)
                else it.copy(liveBehindMs = target, isBuffering = true)
            }
            if (resumePendingChange(device, gen, config.choiceDebounceMs)) return

            val token = seekToken.incrementAndGet()
            seekJob?.cancel()
            seekJob = scope.launch {
                try {
                    if (debounceMs > 0) delay(debounceMs)
                    if (!isCurrent(gen) || seekToken.get() != token) return@launch
                    _sessionState.update { it.copy(isBuffering = true) }
                    commandMutex.withLock {
                        if (!isCurrent(gen) || seekToken.get() != token) return@withLock
                        synchronized(seekLock) {
                            if (seekToken.get() == token) pendingLiveBehindTarget = null
                        }
                        val stream = currentStream ?: return@withLock
                        if (!isCurrent(gen)) return@withLock
                        env.cancelActiveStreams()
                        val next = seekOrFail(gen, device) { env.seekLiveHls(stream, target / 1000.0) } ?: return@withLock
                        if (!isCurrent(gen)) return@withLock
                        currentStream = next
                        _sessionState.update {
                            it.copy(
                                liveDvrMs = (next.liveDvrSec * 1000).toLong().coerceAtLeast(it.liveDvrMs),
                                liveBehindMs = (next.liveBehindSec * 1000).toLong()
                            )
                        }
                        val result = sendStreamToTv(device, next)
                        if (result is DlnaController.CastResult.Failed) fail(gen, device, result.message)
                    }
                } finally {
                    synchronized(seekLock) {
                        if (seekToken.get() == token) {
                            pendingLiveBehindTarget = null
                            seekInProgress = false
                        }
                    }
                }
            }
        }
    }

    fun skip(deltaMs: Long) {
        val state = _sessionState.value
        if (state.isLive && state.liveDvrMs > 0L) {
            // En vivo DVR: deltaMs negativo retrocede (aumenta liveBehindMs); positivo acerca al vivo
            val base = synchronized(seekLock) { pendingLiveBehindTarget } ?: state.liveBehindMs
            seekLiveBehind((base - deltaMs).coerceIn(0L, state.liveDvrMs), debounceMs = config.seekDebounceMs)
            return
        }
        // Acumula sobre el salto pendiente: tres toques de +10s = +30s
        val base = synchronized(seekLock) { pendingSeekTarget } ?: state.positionMs
        seekTo(base + deltaMs, debounceMs = config.seekDebounceMs)
    }

    fun setVolume(level: Int) = sendVolume(level, fromMuteFallback = false)

    private fun sendVolume(level: Int, fromMuteFallback: Boolean) {
        if (currentDevice == null) return
        val target = level.coerceIn(0, 100)
        volumeChangedAt = env.nowMs()
        if (!fromMuteFallback && target > 0 && muteFallbackActive) {
            muteFallbackActive = false
            volumeBeforeMute = null
            _sessionState.update { it.copy(volume = target, isMuted = false) }
        } else {
            _sessionState.update { it.copy(volume = target) }
        }
        volumeRequests.trySend(target)
    }

    /** Cómo devolverle el sonido a la tele, si estaba muda por el sonido en el celular. Se usa una sola vez. */
    private fun takeSoundBack(): (suspend () -> Unit)? {
        if (!mutedForPhoneAudio) return null
        mutedForPhoneAudio = false
        val device = currentDevice ?: playingDevice ?: return null
        val volume = if (muteFallbackActive) volumeBeforeMute?.takeIf { it > 0 } ?: 25 else null
        return { if (volume != null) env.setVolume(device, volume) else env.setMute(device, false) }
    }

    /** Antes de mandar a otra tele con el sonido en el celular: a la anterior se le devuelve. */
    private fun moveSoundTo(device: DiscoveredDevice) {
        val old = playingDevice?.takeIf { it.id != device.id } ?: return
        if (!mutedForPhoneAudio) return
        takeSoundBack()?.let { giveSoundBack -> scope.launch { giveSoundBack() } }
        muteNextDevice = true
    }

    private fun muteIfSoundIsOnPhone() {
        if (!muteNextDevice) return
        muteNextDevice = false
        setMuted(true, forPhoneAudio = true)
    }

    fun toggleMute() {
        setMuted(!_sessionState.value.isMuted)
    }

    fun setMuted(muted: Boolean, forPhoneAudio: Boolean = false) {
        if (!muted) muteNextDevice = false
        if (currentDevice == null) return
        mutedForPhoneAudio = muted && forPhoneAudio
        muteChangedAt = env.nowMs()
        if (muted && !_sessionState.value.isMuted) {
            _sessionState.value.volume?.takeIf { it > 0 }?.let { volumeBeforeMute = it }
        } else if (!muted) {
            muteFallbackActive = false
        }
        _sessionState.update { it.copy(isMuted = muted) }
        muteRequests.trySend(muted)
    }

    fun setSleepTimerMinutes(minutes: Int?) {
        setSleepTimerMs(minutes?.takeIf { it > 0 }?.let { it * 60_000L })
    }

    internal fun setSleepTimerMs(durationMs: Long?) {
        synchronized(stateLock) {
            sleepJob?.cancel()
            sleepJob = null
            if (durationMs == null || durationMs <= 0L || !_sessionState.value.isCasting) {
                sleepToken.incrementAndGet()
                sleepTimerEndMs = null
                _sessionState.update { it.copy(sleepTimerEndMs = null) }
                return
            }
            sleepAfterCurrent = false
            val endAt = env.nowMs() + durationMs
            sleepTimerEndMs = endAt
            _sessionState.update { it.copy(sleepTimerEndMs = endAt, sleepAfterCurrent = false) }
            val timerGen = sleepToken.incrementAndGet()
            sleepJob = scope.launch {
                delay(durationMs)
                val shouldStop = synchronized(stateLock) {
                    sleepToken.get() == timerGen && sleepTimerEndMs == endAt && _sessionState.value.isCasting
                }
                if (shouldStop) {
                    env.showMessage("Temporizador cumplido: se detuvo la reproducción")
                    stop()
                }
            }
        }
    }

    fun setSleepAfterCurrentVideo() {
        synchronized(stateLock) {
            if (!_sessionState.value.isCasting) return
            sleepToken.incrementAndGet()
            sleepJob?.cancel()
            sleepJob = null
            sleepTimerEndMs = null
            sleepAfterCurrent = true
            _sessionState.update { it.copy(sleepTimerEndMs = null, sleepAfterCurrent = true) }
        }
    }

    companion object {
        private const val TAG = "CastSessionEngine"
        private const val DEFAULT_TITLE = "Video de Castly"
        const val SCREEN_MIRROR_URI = "castly://screen-mirror"
        const val PREVIOUS_CAST_TTL_MS = 180_000L
        private const val LIVE_EDGE_TOLERANCE_MS = 5_000L
    }
}
