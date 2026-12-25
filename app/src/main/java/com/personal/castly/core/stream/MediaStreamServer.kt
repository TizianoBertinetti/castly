package com.personal.castly.core.stream

import android.util.Log
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.core.sniffer.SplitStreams
import com.personal.castly.core.stream.WebReceiverJson.bool
import com.personal.castly.core.stream.WebReceiverJson.int
import com.personal.castly.core.stream.WebReceiverJson.long
import com.personal.castly.core.stream.WebReceiverJson.str
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.convert.ConvertibleFile
import com.personal.castly.core.stream.convert.CueFinder
import com.personal.castly.core.stream.convert.ExtractedFile
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servidor HTTP local que ve el TV. Escrito sobre sockets crudos para controlar cada header:
 * los TVs DLNA viejos fallan con Transfer-Encoding: chunked, que Ktor agrega solo.
 *
 * Rutas (el id va en el camino, sin query: ver [urlFor]):
 *  - /<id>/stream.ts  HLS convertido a MPEG-TS continuo (video/mpeg)
 *  - /<id>/stream.mp4 HLS fMP4 convertido a MP4 fragmentado continuo
 *  - /<id>/video.mp4  Proxy de archivo progresivo con Range (MP4 con anti-hotlinking)
 *  - /<id>/live.ts    MPEG-TS que la página recibe por un WebSocket (players JSMpeg)
 *  - /<id>/screen.ts  Transmisión en vivo de la pantalla del teléfono por MediaProjection
 *  - /<id>/sub.srt    Subtítulos del video (si tiene), corridos al inicio del stream
 */
object MediaStreamServer {

    private const val TAG = "MediaStreamServer"
    private const val PREFERRED_PORT = 46000
    private const val COPY_BUFFER = 64 * 1024

    enum class Kind { HLS_TS, HLS_FMP4, PROGRESSIVE, WEBSOCKET_TS, LOCAL_FILE, SCREEN_MIRROR, CONVERTED_FILE }

    data class Session(
        val id: String,
        val kind: Kind,
        val sourceUrl: String,
        val headers: Map<String, String>,
        val hls: HlsStreamer.Prepared? = null,
        /** Segundo del video en que arranca este stream (seek en HLS = stream nuevo desde ahi). */
        val startOffsetSec: Double = 0.0,
        /** El tipo con que se le ofreció al TV (debe coincidir con el DIDL); null = el de por defecto. */
        val contentType: String? = null,
        /** Para retomar si el TV se reconecta a mitad del stream. Cada stream (y cada seek) tiene el suyo. */
        val resumeIndex: HlsStreamer.ResumeIndex = HlsStreamer.ResumeIndex(),
        /** Segmentos ya bajados: los reintentos del TV los reciben al instante. */
        val segmentCache: HlsStreamer.SegmentCache = HlsStreamer.SegmentCache(),
        /** Para el informe del cast; los saltos de HLS siguen sumando en el mismo. */
        val stats: StreamStats = StreamStats(),
        /** Subtítulos para el TV, si el video tiene en español. */
        val subtitles: Subtitles.Track? = null,
        /** Archivo de video en el teléfono (elegido con SAF). */
        val localSource: LocalMediaSource? = null,
        /** Canal en vivo desde el codificador H.264/AAC cuando se transmite la pantalla. */
        val screenMirrorHub: ScreenMirrorHub? = null,
        /** Índice de rutas y claves para proxy HLS nativo (`.m3u8` para Safari/iOS). */
        val nativeHls: HlsNativeProxy.State = HlsNativeProxy.State(),
        /** En vivos HLS con DVR: cuántos segundos detrás del borde en vivo arranca. */
        val liveBehindSec: Double = 0.0,
        /** Archivo que el celular convierte mientras lo manda. */
        val convertible: ConvertibleFile? = null,
        val conversion: Conversion = Conversion.NONE
    ) {
        /** Los subtítulos van dibujados en la imagen: a la TV no se le ofrecen aparte. */
        val burnsSubtitles: Boolean get() = conversion.burnSubtitles && (convertible != null || hls?.outputsTs == true)
        val isHls: Boolean get() = kind != Kind.PROGRESSIVE && kind != Kind.LOCAL_FILE
        val isLive: Boolean get() = kind == Kind.WEBSOCKET_TS || kind == Kind.SCREEN_MIRROR || hls?.playlist?.isLive == true
        /** Duracion total conocida (HLS VOD o archivo convertido); 0 si se desconoce. */
        val durationSec: Double get() = convertible?.durationSec ?: hls?.playlist?.takeIf { !it.isLive }?.totalDurationSec ?: 0.0
        /** Ventana DVR retrocedible (en segundos) de un vivo HLS; 0 si no admite retroceso. */
        val liveDvrSec: Double get() = hls?.takeIf { it.playlist.isLive }?.let { HlsStreamer.liveDvrDurationSec(it.playlist, it.lowLatency) } ?: 0.0
    }

    /** Headers DLNA de respuesta. Centralizados para ajustarlos con lo que capture tools/virtual_tv.py. */
    object DlnaHeaders {
        const val TS_MIME = "video/mpeg"
        /** Stream continuo sin largo: sin byte-seek (OP=00), como Web Video Cast. */
        const val STREAM_FEATURES = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        /** Archivo con Range (OP=01). Sin DLNA.ORG_PN: un perfil que el video no cumple hace que los TVs estrictos lo rechacen. */
        const val SEEKABLE_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        const val SERVER = "Linux/4.4 UPnP/1.0 DLNADOC/1.50 Castly/1.5"
    }

    /** Tiempo para que el TV mande el pedido HTTP; después la conexión no tiene timeout (el TV puede pausar). */
    private const val REQUEST_TIMEOUT_MS = 15_000
    /** Tope para averiguar qué es una URL sin extensión antes de castear. */
    private const val PROBE_TIMEOUT_MS = 15_000L
    /** Largo ficticio para el Content-Range de un stream sin fin (el formato exige un último byte). */
    private const val OPEN_ENDED_LENGTH = 1_000_000_000_000L
    private const val MAX_ACCEPT_FAILURES = 5
    /** Conexiones a la vez (el TV abre unas pocas; el resto se cierra). */
    private const val MAX_THREADS = 48
    /** Tope de headers por pedido: un pedido con miles no llena la memoria (N-H3). */
    private const val MAX_HEADERS = 100
    private const val ACCEPT_RETRY_MS = 200L
    internal var websocketDirectWaitMs = 6_000L
    private const val WEBSOCKET_RELAY_WAIT_MS = 10_000L
    private const val SCREEN_MIRROR_WAIT_MS = 6_000L
    private const val SCREEN_MIRROR_SOURCE = "castly://screen-mirror"
    private const val MAX_POST_BODY_BYTES = 16 * 1024
    private const val WEB_POLL_TIMEOUT_MS = 15_000L
    private val WEB_ASSETS = mapOf(
        "style.css" to ("text/css; charset=utf-8" to "no-cache"),
        "receiver.js" to ("application/javascript; charset=utf-8" to "no-cache"),
        "mpegts.js" to ("application/javascript; charset=utf-8" to "public, max-age=3600")
    )

    /** Proveedor de archivos estáticos de `assets/web_receiver/` (lo conecta CastManager en Android o los tests). */
    @Volatile var assetProvider: ((String) -> ByteArray?)? = null

    private val stateLock = Any()
    private val streamTrackLock = Any()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val activeStreams = ConcurrentHashMap<Socket, AtomicBoolean>()
    @Volatile private var cancelWarmUp: (() -> Unit)? = null
    /** Conexiones que cortó la app (Stop, salto u otro video), para no culpar al TV en el informe. */
    private val closedByApp = ConcurrentHashMap.newKeySet<Socket>()
    /** Del último video preparado: ahí van los pedidos del TV a un video que ya no existe. */
    @Volatile private var currentStats: StreamStats? = null
    /** Con techo: un equipo de la red que abre conexiones sin parar no puede crear hilos sin fin (S-1). */
    private val executor = ThreadPoolExecutor(0, MAX_THREADS, 60L, TimeUnit.SECONDS, SynchronousQueue())
    @Volatile private var serverSocket: ServerSocket? = null

    /**
     * La IP del TV al que se le mandó el video. El servidor escucha en todas las interfaces, así que
     * sin esto cualquier equipo de la red podía pedir el stream (que se baja con las cookies del
     * usuario). null: no hay TV elegido todavía y solo puede pedirlo el propio celular (N-H2).
     */
    @Volatile var allowedClient: String? = null

    internal fun isAllowed(remote: String?, isOwnAddress: Boolean = false): Boolean {
        val ip = remote.orEmpty().removePrefix("/").removePrefix("::ffff:")
        if (isOwnAddress || ip == "127.0.0.1" || ip == "::1" || ip == "0:0:0:0:0:0:0:1") return true
        val allowed = allowedClient?.removePrefix("/")?.removePrefix("::ffff:") ?: return false
        return ip.equals(allowed, ignoreCase = true)
    }

    /** Un pedido que viene de una IP del propio equipo (el celular pidiéndose el video a sí mismo, o los tests). */
    private fun isOwnAddress(address: InetAddress?): Boolean =
        address != null && (address.isLoopbackAddress || runCatching { NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false))

    /**
     * El celular cortó una conexión con el TV porque rearmó su red (algunos lo hacen con la pantalla
     * apagada: el moto g56 pierde al router por IPv6 y cierra todas las conexiones). El TV no se
     * reconecta solo: CastManager le vuelve a mandar el video.
     */
    @Volatile var onPhoneNetworkDrop: (() -> Unit)? = null

    /** Si el corte fue del celular y no del TV. Fuera de Android (tests) Windows usa el mismo texto cuando corta el otro lado. */
    internal var isPhoneNetworkDrop: (IOException) -> Boolean = { e ->
        ON_ANDROID && e.message.orEmpty().let { "ECONNABORTED" in it || "Software caused connection abort" in it }
    }
    private val ON_ANDROID = System.getProperty("java.vm.name").orEmpty().contains("Dalvik", ignoreCase = true)

    /** De dónde viene un pedido; las pruebas lo cambian porque desde la PC todo llega por loopback. */
    internal var remoteAddressOf: (Socket) -> InetAddress? = { it.inetAddress }

    lateinit var upstream: UpstreamClient
        private set
    @Volatile private var hlsStreamer: HlsStreamer = HlsStreamer(UpstreamClient())

    fun start(client: UpstreamClient): Int = synchronized(stateLock) {
        serverSocket?.takeIf { !it.isClosed }?.let { return@synchronized it.localPort }
        upstream = client
        hlsStreamer = HlsStreamer(client)
        val socket = ServerSocket().apply { reuseAddress = true }
        try {
            try {
                socket.bind(InetSocketAddress(PREFERRED_PORT))
            } catch (e: IOException) {
                Log.w(TAG, "Puerto $PREFERRED_PORT ocupado, usando uno libre")
                socket.bind(InetSocketAddress(0))
            }
            executor.execute { acceptLoop(socket) }
            serverSocket = socket
            Log.i(TAG, "Servidor de streaming en puerto ${socket.localPort}")
            socket.localPort
        } catch (e: Exception) {
            runCatching { socket.close() }
            serverSocket = null
            throw e
        }
    }

    fun stop() {
        synchronized(stateLock) {
            stopWarmUpLocked()
            closeActiveStreamsLocked()
            synchronized(streamTrackLock) { closedByApp.retainAll(activeStreams.keys) }
            runCatching { serverSocket?.close() }
            serverSocket = null
            sessions.clear()
        }
        WebReceiverHub.onServerStopped()
    }

    fun port(): Int? = serverSocket?.takeIf { !it.isClosed }?.localPort

    fun sessionForUrl(url: String): Session? = sessionIdOf(url)?.let { sessions[it] }

    /** Resuelve el HLS (variante, tipo de segmento) antes de avisar al TV. Bloqueante: llamar desde IO. */
    fun prepareHls(
        sourceUrl: String, headers: Map<String, String>, stats: StreamStats = StreamStats(), choice: StreamChoice = StreamChoice(),
        lowLatency: Boolean = AppSettings.lowLatencyLive.value
    ): Session {
        val prepared = hlsStreamer.prepare(sourceUrl, headers, choice, lowLatency)
        val kind = if (prepared.outputsTs) Kind.HLS_TS else Kind.HLS_FMP4
        return register(Session(newId(), kind, sourceUrl, headers, prepared, stats = stats, conversion = prepared.conversion), withWarmUp = true)
    }

    /** Resuelve un manifiesto MPEG-DASH (.mpd) sin DRM antes de avisar al TV. Bloqueante: llamar desde IO. */
    fun prepareDash(
        sourceUrl: String, headers: Map<String, String>, stats: StreamStats = StreamStats(), choice: StreamChoice = StreamChoice(),
        lowLatency: Boolean = AppSettings.lowLatencyLive.value
    ): Session {
        val prepared = hlsStreamer.prepareDash(sourceUrl, headers, choice, lowLatency)
        val kind = if (prepared.outputsTs) Kind.HLS_TS else Kind.HLS_FMP4
        return register(Session(newId(), kind, sourceUrl, headers, prepared, stats = stats, conversion = prepared.conversion), withWarmUp = true)
    }

    /** Video y audio separados (YouTube en alta calidad): se mezclan en un TS, como un HLS. */
    fun prepareSplit(split: SplitStreams, headers: Map<String, String>, stats: StreamStats = StreamStats(), conversion: Conversion = Conversion.NONE): Session {
        val prepared = hlsStreamer.prepareSplit(split, headers, conversion)
        return register(Session(newId(), Kind.HLS_TS, split.video.url, headers, prepared, stats = stats, conversion = conversion), withWarmUp = true)
    }

    /** La misma sesión con subtítulos (se sirven en /<id>/sub.srt), o sin ellos si es null. */
    fun withSubtitles(session: Session, subtitles: Subtitles.Track?): Session =
        session.copy(subtitles = subtitles).also { updated -> sessions.computeIfPresent(session.id) { _, _ -> updated } }

    fun subtitlesUrlFor(session: Session): String? =
        session.subtitles?.takeIf { !session.burnsSubtitles }?.let { urlFor(session).substringBeforeLast('/') + "/sub.srt" }

    fun subtitlesVttUrlFor(session: Session): String? =
        session.subtitles?.takeIf { !session.burnsSubtitles }?.let { "/${session.id}/sub.vtt" }

    fun hlsPlaylistUrlFor(session: Session): String? =
        session.hls?.let { "/${session.id}/playlist.m3u8" }

    /** Baja y convierte subtítulos (ver [SubtitleLoader]). Bloqueante: llamar desde IO. */
    fun loadSubtitles(
        url: String,
        headers: Map<String, String>,
        cancelled: () -> Boolean = { false }
    ): List<Subtitles.Cue>? = SubtitleLoader(upstream).load(url, headers, cancelled)

    /** Los subtítulos de un vivo, que se bajan a medida que salen. */
    internal fun liveSubtitles(url: String, headers: Map<String, String>): Subtitles.LiveSource = LiveSubtitles(url, headers, upstream)

    /** Un WebSocket con MPEG-TS: el socket se abre recién cuando el TV pide el video. */
    fun prepareWebSocket(sourceUrl: String, headers: Map<String, String>, stats: StreamStats = StreamStats()): Session =
        register(Session(newId(), Kind.WEBSOCKET_TS, sourceUrl, headers, stats = stats))

    /**
     * El sitio no le aceptó el WebSocket al celular y el video pasa por la página: hay que dejarla
     * abierta. CastManager lo avisa.
     */
    @Volatile var onPageRelay: (() -> Unit)? = null

    fun prepareProgressive(sourceUrl: String, headers: Map<String, String>, stats: StreamStats = StreamStats()): Session =
        register(Session(newId(), Kind.PROGRESSIVE, sourceUrl, headers, stats = stats))

    /** Registra un archivo local del teléfono servido por rango HTTP para enviarlo al TV. */
    fun prepareLocalFile(sourceUrl: String, source: LocalMediaSource, stats: StreamStats = StreamStats()): Session =
        register(Session(newId(), Kind.LOCAL_FILE, sourceUrl, emptyMap(), contentType = source.mimeType, stats = stats, localSource = source))

    /** El mismo archivo del teléfono, pero convertido; null si con [conversion] no hay nada que cambiarle. */
    fun prepareConvertedLocal(sourceUrl: String, source: LocalMediaSource, conversion: Conversion, hasSubtitles: Boolean, stats: StreamStats = StreamStats()): Session? =
        registerConverted(sourceUrl, emptyMap(), ExtractedFile(source.sizeBytes, source::open), conversion, hasSubtitles, stats)

    /** Un MP4/MKV de la web, convertido; null si no hace falta o el servidor no deja leerlo por partes. Bloqueante. */
    fun prepareConvertedProgressive(sourceUrl: String, headers: Map<String, String>, conversion: Conversion, hasSubtitles: Boolean, stats: StreamStats = StreamStats()): Session? {
        val size = upstream.execute(sourceUrl, headers, "bytes=0-0", PROBE_TIMEOUT_MS).use { resp ->
            resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.takeIf { resp.code == 206 }
        } ?: return null
        val file = ExtractedFile(size) { offset ->
            val resp = upstream.execute(sourceUrl, headers, "bytes=$offset-")
            val body = resp.body
            if (body == null || resp.code != 206) {
                resp.close()
                throw IOException("la página respondió HTTP ${resp.code}")
            }
            body.byteStream()
        }
        return registerConverted(sourceUrl, headers, file, conversion, hasSubtitles, stats)
    }

    internal fun registerConverted(
        sourceUrl: String, headers: Map<String, String>, file: ConvertibleFile, conversion: Conversion, hasSubtitles: Boolean, stats: StreamStats
    ): Session? {
        if (!file.needs(conversion, hasSubtitles)) return null
        return register(Session(newId(), Kind.CONVERTED_FILE, sourceUrl, headers, stats = stats, convertible = file, conversion = conversion))
    }

    /** Registra una transmisión en vivo de la pantalla del teléfono servida en /<id>/screen.ts. */
    fun prepareScreenMirror(hub: ScreenMirrorHub, stats: StreamStats = StreamStats()): Session =
        register(Session(newId(), Kind.SCREEN_MIRROR, SCREEN_MIRROR_SOURCE, emptyMap(), stats = stats, screenMirrorHub = hub))

    /**
     * Para URLs que no dicen qué son (p.ej. el src de un <video> que pasa por un PHP): mira el
     * Content-Type y los primeros bytes. Bloqueante: llamar desde IO.
     */
    fun isHlsPlaylist(sourceUrl: String, headers: Map<String, String>): Boolean =
        upstream.execute(sourceUrl, headers, "bytes=0-1023", PROBE_TIMEOUT_MS).use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            "mpegurl" in contentType ||
                resp.peekBody(64).string().trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")
        }

    fun isDashManifest(sourceUrl: String, headers: Map<String, String>): Boolean =
        upstream.execute(sourceUrl, headers, "bytes=0-1023", PROBE_TIMEOUT_MS).use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            "dash+xml" in contentType ||
                DashManifest.looksLikeDash(resp.peekBody(1024).string())
        }

    /**
     * Seek en HLS VOD: el TS continuo no tiene largo, asi que el TV no puede saltar dentro de el.
     * Creamos un stream nuevo que arranca en el segmento que contiene [targetSec].
     */
    fun seekHls(session: Session, targetSec: Double): Session {
        val start = session.convertible?.startBefore(targetSec) ?: run {
            val playlist = session.hls?.playlist ?: return session
            HlsStreamer.segmentAt(playlist, targetSec.coerceAtLeast(0.0))?.startSec ?: 0.0
        }
        return register(
            session.copy(id = newId(), startOffsetSec = start, resumeIndex = HlsStreamer.ResumeIndex()),
            withWarmUp = true
        )
    }

    /**
     * Seek DVR en un vivo HLS: recarga el playlist vigente para conocer el
     * borde en vivo actual y arma un stream nuevo a [behindSec] segundos detrás del vivo (`0` = en vivo).
     */
    fun seekLiveHls(session: Session, behindSec: Double): Session {
        val prepared = session.hls ?: return session
        val lowLatency = AppSettings.lowLatencyLive.value
        val freshPlaylist = hlsStreamer.refreshLivePlaylist(prepared, session.headers) ?: prepared.playlist
        val freshAudio = hlsStreamer.refreshLiveAudioPlaylist(prepared, session.headers)
        val freshPrepared = prepared.copy(playlist = freshPlaylist, audio = freshAudio, lowLatency = lowLatency)
        val (_, actualBehind) = HlsStreamer.liveSequenceBehind(freshPlaylist, behindSec.coerceAtLeast(0.0), lowLatency)
        return register(
            session.copy(
                id = newId(),
                hls = freshPrepared,
                liveBehindSec = actualBehind,
                resumeIndex = HlsStreamer.ResumeIndex()
            ),
            withWarmUp = true
        )
    }

    private fun warmUpLocked(session: Session) {
        stopWarmUpLocked()
        cancelWarmUp = session.hls?.let {
            hlsStreamer.warmUp(
                it,
                session.headers,
                session.segmentCache,
                session.startOffsetSec,
                session.stats,
                liveBehindSec = session.liveBehindSec
            )
        }
    }

    private fun stopWarmUpLocked() {
        cancelWarmUp?.invoke()
        cancelWarmUp = null
    }

    fun urlFor(session: Session): String {
        val port = serverSocket?.localPort ?: PREFERRED_PORT
        val file = when (session.kind) {
            Kind.HLS_TS, Kind.CONVERTED_FILE -> "stream.ts"
            Kind.HLS_FMP4 -> "stream.mp4"
            Kind.PROGRESSIVE -> "video.mp4"
            Kind.LOCAL_FILE -> "video.${LocalMediaReader.fileExtensionForMime(session.contentType, session.localSource?.displayName)}"
            Kind.WEBSOCKET_TS -> "live.ts"
            Kind.SCREEN_MIRROR -> "screen.ts"
        }
        // Sin "&": el Philips 43PFG5102 recién prendido acepta una URL con "&" y nunca la va a buscar
        // (queda cargando hasta desenchufarlo). El id cambia en cada video y en cada salto, así que
        // también evita que el TV use lo que tenía en cache (antes lo hacía un t=<hora>).
        return "http://${localIpAddress() ?: "127.0.0.1"}:$port/${session.id}/$file"
    }

    /** El id de "/<id>/stream.ts" o de "http://ip:puerto/<id>/stream.ts"; null si no tiene esa forma. */
    internal fun sessionIdOf(path: String): String? =
        normalizeTargetPath(path).trim('/').split('/').takeIf { it.size == 2 && it[0].isNotEmpty() }?.get(0)

    private fun normalizeTargetPath(target: String): String {
        val raw = target.substringBefore('?')
        return if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            val after = raw.substringAfter("://")
            val slash = after.indexOf('/')
            if (slash < 0) "/" else after.substring(slash)
        } else {
            raw
        }
    }

    /**
     * Corta los streams en curso (al hacer Stop, un seek o castear otro video). Además de avisar,
     * cierra los sockets: un hilo bloqueado escribiendo a un TV en pausa no vería el aviso nunca.
     */
    fun cancelActiveStreams() = synchronized(stateLock) {
        closeActiveStreamsLocked()
    }

    private fun closeActiveStreamsLocked() {
        stopWarmUpLocked()
        synchronized(streamTrackLock) {
            val snapshot = activeStreams.keys.toList()
            closedByApp += snapshot
            snapshot.forEach { socket ->
                activeStreams[socket]?.set(true)
                runCatching { socket.close() }
            }
        }
    }

    /** El TV aceptó el video con otro tipo (ej. video/mp2t): el servidor tiene que contestar con ese. */
    fun setContentType(session: Session, mimeType: String) {
        sessions.computeIfPresent(session.id) { _, current -> current.copy(contentType = mimeType) }
    }

    private fun register(session: Session, withWarmUp: Boolean = false): Session = synchronized(stateLock) {
        stopWarmUpLocked()
        sessions.clear() // un video a la vez
        val activeServer = serverSocket
        if (activeServer == null || activeServer.isClosed) {
            Log.d(TAG, "Servidor detenido: no se registra sesión ${session.id}")
            return@synchronized session
        }
        sessions[session.id] = session
        currentStats = session.stats
        if (withWarmUp) warmUpLocked(session)
        session
    }

    /** 128 bits: con 8 caracteres se podía adivinar el id de un video en curso. */
    private fun newId() = UUID.randomUUID().toString().replace("-", "")

    /**
     * Un error al aceptar no termina el servidor: si el celular rearma su red, accept() puede fallar
     * y antes el servidor quedaba muerto (el TV ya no podía volver a pedir el video). Si sigue
     * fallando, se vuelve a abrir el puerto.
     */
    private fun acceptLoop(server: ServerSocket) {
        var failures = 0
        while (!server.isClosed) {
            val client = try {
                server.accept().also { failures = 0 }
            } catch (e: IOException) {
                if (server.isClosed) break
                Log.w(TAG, "accept falló (${++failures}): ${e.message}")
                if (failures >= MAX_ACCEPT_FAILURES) {
                    reopen(server)
                    break
                }
                Thread.sleep(ACCEPT_RETRY_MS)
                continue
            }
            try {
                executor.execute { handle(client) }
            } catch (e: RejectedExecutionException) {
                Log.w(TAG, "Demasiadas conexiones a la vez: se cierra la de ${client.inetAddress?.hostAddress}")
                runCatching { client.close() }
            }
        }
    }

    /** Reabre el puerto del servidor (el mismo, para que la URL que tiene el TV siga sirviendo). */
    private fun reopen(broken: ServerSocket) = synchronized(stateLock) {
        if (serverSocket !== broken) return@synchronized
        val port = broken.localPort
        runCatching { broken.close() }
        val socket = ServerSocket().apply { reuseAddress = true }
        try {
            try {
                socket.bind(InetSocketAddress(port))
            } catch (e: IOException) {
                Log.e(TAG, "No se pudo reabrir el puerto $port: ${e.message}")
                socket.bind(InetSocketAddress(0))
            }
            executor.execute { acceptLoop(socket) }
            serverSocket = socket
            Log.w(TAG, "Servidor reabierto en el puerto ${socket.localPort}")
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo relanzar el servidor al reabrir: ${e.message}")
            runCatching { socket.close() }
            serverSocket = null
        }
    }

    private fun handle(socket: Socket) {
        val cancelled = AtomicBoolean(false)
        var connection: StreamStats.Connection? = null
        var isWebRoute = false
        var end = "terminó"
        try {
            socket.use { s ->
                val address = remoteAddressOf(s)
                val own = isOwnAddress(address)
                val remoteIp = address?.hostAddress
                if (!isAllowed(remoteIp, own) && !WebReceiverHub.isActive()) {
                    Log.w(TAG, "Pedido rechazado de $remoteIp: no es el TV elegido ($allowedClient)")
                    end = "rechazado: no es el TV elegido"
                    return
                }
                s.tcpNoDelay = true
                s.soTimeout = REQUEST_TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val request = readRequest(input) ?: return
                s.soTimeout = 0
                val out = s.getOutputStream()
                if (request.bodyTooLarge) {
                    writeWebJson(out, 413, "Payload Too Large", WebReceiverJson.objectOf("error" to "payload_too_large"))
                    end = "413 payload demasiado grande"
                    return
                }
                if (isWebReceiverRoute(request.path)) {
                    isWebRoute = true
                    end = handleWebReceiver(request, remoteIp, out, s)
                    return
                }
                if (!isAllowed(remoteIp, own)) {
                    Log.w(TAG, "Pedido rechazado de $remoteIp: no es el TV elegido ($allowedClient)")
                    writeHead(out, 403, "Forbidden", mapOf("Content-Length" to "0", "Connection" to "close"))
                    end = "rechazado: no es el TV elegido"
                    return
                }
                if (request.method == "OPTIONS") {
                    val corsHeaders = linkedMapOf<String, String>()
                    addCorsHeaders(corsHeaders)
                    corsHeaders["Access-Control-Allow-Methods"] = "GET, HEAD, OPTIONS"
                    corsHeaders["Access-Control-Allow-Headers"] = "Range, Origin, Accept, Content-Type"
                    corsHeaders["Access-Control-Max-Age"] = "600"
                    corsHeaders["Content-Length"] = "0"
                    corsHeaders["Connection"] = "close"
                    writeHead(out, 204, "No Content", corsHeaders)
                    end = "204 preflight CORS"
                    return
                }
                synchronized(streamTrackLock) { activeStreams[socket] = cancelled }
                Log.i(TAG, "TV ${s.inetAddress.hostAddress} -> ${request.method} ${request.path} Range=${request.headers["range"]}")
                Log.d(TAG, "Headers TV: ${request.headers}")
                val session = sessionIdOf(request.path)?.let { sessions[it] }
                connection = (session?.stats ?: currentStats)?.connect(request.method, request.headers["range"], request.headers["user-agent"])
                if (session == null) {
                    end = "404, pidió un video que ya no está"
                    writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
                    return
                }
                val fileName = request.path.trim('/').substringAfter('/', "")
                val nativeRoute = if (session.hls != null) HlsNativeProxy.parseRoute(fileName) else null
                end = when {
                    request.path.endsWith("/sub.vtt") -> serveSubtitles(session, request, out, vtt = true)
                    request.path.endsWith("/sub.srt") -> serveSubtitles(session, request, out, vtt = false)
                    nativeRoute != null -> serveNativeHlsRoute(session, nativeRoute, request, out, cancelled, connection)
                    session.kind == Kind.PROGRESSIVE -> serveProgressive(session, request, out, connection)
                    session.kind == Kind.LOCAL_FILE -> serveLocalFile(session, request, out, connection)
                    session.kind == Kind.WEBSOCKET_TS -> serveWebSocket(session, request, out, cancelled, connection)
                    session.kind == Kind.SCREEN_MIRROR -> serveScreenMirror(session, request, out, cancelled, connection)
                    else -> serveHls(session, request, out, cancelled, connection)
                }
            }
        } catch (e: SourceFailed) {
            Log.w(TAG, "La página cortó el video: ${e.message}")
            end = "la página cortó (${e.message})"
        } catch (e: IOException) {
            Log.d(TAG, "Conexion cerrada: ${e.message}")
            val notClosedByApp = synchronized(streamTrackLock) { socket !in closedByApp }
            end = if (!isWebRoute && isPhoneNetworkDrop(e) && notClosedByApp) "$PHONE_NETWORK_DROP (${e.message})" else "el TV cortó (${e.message})"
        } catch (e: Exception) {
            Log.e(TAG, "Error sirviendo al TV", e)
            end = "error (${e.message})"
        } finally {
            val appClosed = synchronized(streamTrackLock) {
                activeStreams.remove(socket)
                closedByApp.remove(socket)
            }
            if (appClosed) end = "la cortó Castly (stop, salto u otro video)"
            connection?.finish(end)
            if (!isWebRoute && end.startsWith(PHONE_NETWORK_DROP)) {
                Log.w(TAG, "Se cortó la red del celular: $end")
                onPhoneNetworkDrop?.invoke()
            }
        }
    }

    private fun isWebReceiverRoute(path: String): Boolean =
        path == "/" || path == "/tv" || path.startsWith("/tv/")

    private fun isPairingTokenPath(path: String): Boolean {
        if (!path.startsWith("/tv/")) return false
        val rest = path.removePrefix("/tv/")
        return rest.isNotEmpty() && '/' !in rest && rest != "assets"
    }

    private fun handleWebReceiver(
        request: HttpRequest,
        remoteIp: String?,
        out: OutputStream,
        socket: Socket
    ): String {
        val path = request.path
        return when {
            path == "/tv/pair" -> handleWebPair(request, remoteIp, out)
            path == "/tv/poll" -> handleWebPoll(request, remoteIp, out, socket)
            path == "/tv/state" -> handleWebState(request, remoteIp, out)
            path == "/tv/disconnect" -> handleWebDisconnect(request, remoteIp, out)
            path.startsWith("/tv/assets/") ->
                handleWebAsset(path.removePrefix("/tv/assets/"), request.method, remoteIp, out)
            path == "/" || path == "/tv" || isPairingTokenPath(path) ->
                handleWebIndex(request.method, remoteIp, out)
            else -> {
                writeWebJson(out, 404, "Not Found", WebReceiverJson.objectOf("error" to "not_found"))
                "404 ruta web"
            }
        }
    }

    private fun handleWebIndex(method: String, remoteIp: String?, out: OutputStream): String {
        if (method != "GET" && method != "HEAD") {
            writeWebJson(out, 405, "Method Not Allowed", WebReceiverJson.objectOf("error" to "method_not_allowed"))
            return "405 metodo web"
        }
        if (!WebReceiverHub.canServePairingAsset(remoteIp)) {
            writeWebJson(out, 403, "Forbidden", WebReceiverJson.objectOf("error" to "forbidden"))
            return "403 receptor cerrado"
        }
        val bytes = assetProvider?.invoke("index.html") ?: run {
            writeWebJson(out, 503, "Service Unavailable", WebReceiverJson.objectOf("error" to "assets_unavailable"))
            return "503 sin index.html"
        }
        writeWebResponse(out, 200, "OK", "text/html; charset=utf-8", bytes, "no-store", sendBody = method != "HEAD")
        return "web index.html"
    }

    private fun handleWebAsset(
        name: String,
        method: String,
        remoteIp: String?,
        out: OutputStream
    ): String {
        if (method != "GET" && method != "HEAD") {
            writeWebJson(out, 405, "Method Not Allowed", WebReceiverJson.objectOf("error" to "method_not_allowed"))
            return "405 metodo asset"
        }
        if (!WebReceiverHub.canServePairingAsset(remoteIp)) {
            writeWebJson(out, 403, "Forbidden", WebReceiverJson.objectOf("error" to "forbidden"))
            return "403 asset cerrado"
        }
        val spec = WEB_ASSETS[name] ?: run {
            writeWebJson(out, 404, "Not Found", WebReceiverJson.objectOf("error" to "not_found"))
            return "404 asset desconocido"
        }
        val bytes = assetProvider?.invoke(name) ?: run {
            writeWebJson(out, 404, "Not Found", WebReceiverJson.objectOf("error" to "not_found"))
            return "404 asset faltante"
        }
        writeWebResponse(out, 200, "OK", spec.first, bytes, spec.second, sendBody = method != "HEAD")
        return "web asset $name"
    }

    private fun handleWebPair(
        request: HttpRequest,
        remoteIp: String?,
        out: OutputStream
    ): String {
        if (request.method != "POST") {
            writeWebJson(out, 405, "Method Not Allowed", WebReceiverJson.objectOf("error" to "method_not_allowed"))
            return "405 metodo pair"
        }
        if (!WebReceiverHub.isPairingOpen()) {
            writeWebJson(
                out, 403, "Forbidden",
                WebReceiverJson.objectOf("ok" to false, "error" to "closed", "message" to "La vinculación está cerrada en Castly.")
            )
            return "403 pairing cerrado"
        }
        val payload = WebReceiverJson.parseObject(String(request.body, Charsets.UTF_8))
        val token = payload.str("token")?.takeIf { it.isNotBlank() }
        val pin = payload.str("pin")?.takeIf { it.isNotBlank() }
        val ua = request.headers["user-agent"]
        val result = when {
            token != null -> WebReceiverHub.pairWithToken(token, remoteIp, ua)
            pin != null -> WebReceiverHub.pairWithPin(pin, remoteIp, ua)
            else -> {
                writeWebJson(
                    out, 400, "Bad Request",
                    WebReceiverJson.objectOf("ok" to false, "error" to "missing_credentials", "message" to "Falta el código.")
                )
                return "400 pair vacio"
            }
        }
        return when (result) {
            is WebReceiverEngine.PairResult.Ok -> {
                writeWebJson(
                    out, 200, "OK",
                    WebReceiverJson.objectOf(
                        "ok" to true,
                        "token" to result.clientToken,
                        "deviceName" to result.deviceName
                    )
                )
                "web vinculado (${result.deviceName})"
            }
            is WebReceiverEngine.PairResult.Invalid -> {
                val msg = if (result.rotated) {
                    "Demasiados intentos. Se generó un código nuevo en Castly."
                } else {
                    "Código incorrecto. Quedan ${result.remainingAttempts} intentos."
                }
                writeWebJson(
                    out, 401, "Unauthorized",
                    WebReceiverJson.objectOf(
                        "ok" to false,
                        "error" to "invalid",
                        "remainingAttempts" to result.remainingAttempts,
                        "rotated" to result.rotated,
                        "message" to msg
                    )
                )
                "401 codigo invalido"
            }
            WebReceiverEngine.PairResult.Closed -> {
                writeWebJson(
                    out, 403, "Forbidden",
                    WebReceiverJson.objectOf("ok" to false, "error" to "closed", "message" to "La vinculación venció en Castly.")
                )
                "403 pairing cerrado"
            }
            WebReceiverEngine.PairResult.Locked -> {
                writeWebJson(
                    out, 429, "Too Many Requests",
                    WebReceiverJson.objectOf(
                        "ok" to false,
                        "error" to "locked",
                        "message" to "Demasiados intentos. Escaneá el QR o tocá «Nuevo código» en Castly."
                    )
                )
                "429 pin bloqueado"
            }
            WebReceiverEngine.PairResult.Cooldown -> {
                writeWebJson(
                    out, 429, "Too Many Requests",
                    WebReceiverJson.objectOf("ok" to false, "error" to "cooldown", "message" to "Esperá unos segundos antes de reintentar.")
                )
                "429 pair cooldown"
            }
        }
    }

    private fun handleWebPoll(request: HttpRequest, remoteIp: String?, out: OutputStream, socket: Socket): String {
        if (request.method != "GET") {
            writeWebJson(out, 405, "Method Not Allowed", WebReceiverJson.objectOf("error" to "method_not_allowed"))
            return "405 metodo poll"
        }
        val token = extractWebToken(request)
        val since = request.query["since"]?.toLongOrNull() ?: 0L
        socket.soTimeout = 0
        return when (val res = WebReceiverHub.awaitCommands(since, WEB_POLL_TIMEOUT_MS, remoteIp, token)) {
            WebReceiverEngine.PollResult.Unauthorized -> {
                writeWebJson(out, 401, "Unauthorized", WebReceiverJson.objectOf("error" to "unauthorized"))
                "401 poll no autorizado"
            }
            is WebReceiverEngine.PollResult.Ok -> {
                val body = WebReceiverJson.objectOf(
                    "seq" to res.seq,
                    "commands" to WebReceiverJson.arrayOfRaw(res.commandsJson)
                )
                writeWebJson(out, 200, "OK", body)
                "web poll (${res.commandsJson.size} cmds)"
            }
        }
    }

    private fun handleWebState(request: HttpRequest, remoteIp: String?, out: OutputStream): String {
        if (request.method != "POST") {
            writeWebJson(out, 405, "Method Not Allowed", WebReceiverJson.objectOf("error" to "method_not_allowed"))
            return "405 metodo state"
        }
        val token = extractWebToken(request)
        val payload = WebReceiverJson.parseObject(String(request.body, Charsets.UTF_8))
        val telemetry = WebReceiverTelemetry(
            state = payload.str("state")?.trim()?.takeIf { it.isNotEmpty() } ?: "STOPPED",
            status = payload.str("status")?.trim()?.takeIf { it.isNotEmpty() } ?: "OK",
            positionMs = payload.long("positionMs"),
            durationMs = payload.long("durationMs"),
            volume = payload.int("volume")?.coerceIn(0, 100),
            muted = payload.bool("muted"),
            trackUri = payload.str("trackUri"),
            error = payload.str("error"),
            mseSupported = payload.bool("mse"),
            nativeHlsSupported = payload.bool("nativeHls")
        )
        return if (WebReceiverHub.updateTelemetry(remoteIp, token, telemetry)) {
            writeWebJson(out, 200, "OK", WebReceiverJson.objectOf("ok" to true))
            "web state ${telemetry.state}"
        } else {
            writeWebJson(out, 401, "Unauthorized", WebReceiverJson.objectOf("error" to "unauthorized"))
            "401 state no autorizado"
        }
    }

    private fun handleWebDisconnect(request: HttpRequest, remoteIp: String?, out: OutputStream): String {
        if (request.method != "POST") {
            writeWebJson(out, 405, "Method Not Allowed", WebReceiverJson.objectOf("error" to "method_not_allowed"))
            return "405 metodo disconnect"
        }
        val token = extractWebToken(request)
        return if (WebReceiverHub.onClientBeaconDisconnect(remoteIp, token)) {
            writeWebJson(out, 200, "OK", WebReceiverJson.objectOf("ok" to true))
            "web desconectado"
        } else {
            writeWebJson(out, 401, "Unauthorized", WebReceiverJson.objectOf("error" to "unauthorized"))
            "401 disconnect no autorizado"
        }
    }

    private fun extractWebToken(request: HttpRequest): String? =
        request.headers["x-castly-token"] ?: request.query["token"]

    private fun writeWebJson(out: OutputStream, code: Int, reason: String, json: String) {
        writeWebResponse(out, code, reason, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8), "no-store")
    }

    private fun addCorsHeaders(headers: MutableMap<String, String>) {
        headers["Access-Control-Allow-Origin"] = "*"
        headers["Access-Control-Expose-Headers"] = "Content-Length, Content-Range, Accept-Ranges"
    }

    private fun writeWebResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        bodyBytes: ByteArray,
        cacheControl: String,
        sendBody: Boolean = true,
        cors: Boolean = false
    ) {
        val headers = linkedMapOf(
            "Content-Type" to contentType,
            "Content-Length" to bodyBytes.size.toString(),
            "Connection" to "close",
            "Cache-Control" to cacheControl,
            "X-Content-Type-Options" to "nosniff"
        )
        if (cors) addCorsHeaders(headers)
        writeHead(out, code, reason, headers)
        if (sendBody && bodyBytes.isNotEmpty()) {
            out.write(bodyBytes)
            out.flush()
        }
    }

    /** Cómo empieza el final de una conexión que cortó el celular al rearmar su red. */
    const val PHONE_NETWORK_DROP = "se cortó la red del celular"

    /** Falló la descarga desde la página (no la conexión con el TV). */
    private class SourceFailed(message: String) : IOException(message)

    /** Formato legible y libre de overflow de `Content-Range` abierto desde [fromByte]. */
    internal fun safeContentRange(fromByte: Long): String {
        val endByte = if (fromByte > Long.MAX_VALUE - OPEN_ENDED_LENGTH) Long.MAX_VALUE else fromByte + OPEN_ENDED_LENGTH - 1
        return "bytes $fromByte-$endByte/*"
    }

    /** Proxy HLS nativo (`.m3u8` + segmentos desencriptados) para navegadores sin MSE como Safari/iOS. */
    private fun serveNativeHlsRoute(
        session: Session,
        route: HlsNativeProxy.Route,
        request: HttpRequest,
        out: OutputStream,
        cancelled: AtomicBoolean,
        connection: StreamStats.Connection?
    ): String {
        val prepared = session.hls ?: run {
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0", "Connection" to "close"))
            return "sin video"
        }
        return when (route) {
            HlsNativeProxy.Route.Master -> {
                val body = HlsNativeProxy.renderMaster(prepared).toByteArray(Charsets.UTF_8)
                writeWebResponse(
                    out, 200, "OK", "application/vnd.apple.mpegurl; charset=utf-8", body, "no-store",
                    sendBody = request.method != "HEAD",
                    cors = true
                )
                "hls master.m3u8"
            }
            HlsNativeProxy.Route.VideoPlaylist, HlsNativeProxy.Route.AudioPlaylist -> {
                val isAudio = route == HlsNativeProxy.Route.AudioPlaylist
                val base = (if (isAudio) prepared.audio?.playlist else prepared.playlist) ?: run {
                    writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0", "Connection" to "close"))
                    return "404 sin pista HLS"
                }
                val active = if (base.isLive) {
                    hlsStreamer.reloadPlaylistForProxy(prepared, session.headers, isAudio) ?: base
                } else {
                    base
                }
                val body = HlsNativeProxy.renderMedia(active, session.startOffsetSec, isAudio, session.nativeHls)
                    .toByteArray(Charsets.UTF_8)
                writeWebResponse(
                    out, 200, "OK", "application/vnd.apple.mpegurl; charset=utf-8", body, "no-store",
                    sendBody = request.method != "HEAD",
                    cors = true
                )
                if (isAudio) "hls audio.m3u8" else "hls video.m3u8"
            }
            is HlsNativeProxy.Route.InitSegment -> {
                val map = session.nativeHls.initMaps[route.key] ?: run {
                    writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0", "Connection" to "close"))
                    return "404 init no encontrado"
                }
                val cached = when {
                    map.url == prepared.playlist.initSegmentUrl && map.byteRange == prepared.playlist.initByteRange ->
                        prepared.videoInit
                    prepared.audio != null && map.url == prepared.audio.playlist.initSegmentUrl &&
                        map.byteRange == prepared.audio.playlist.initByteRange ->
                        prepared.audio.init
                    else -> null
                }
                val bytes = cached ?: try {
                    hlsStreamer.fetchInitForProxy(map, session.headers, session.segmentCache)
                } catch (e: IOException) {
                    writeHead(out, 502, "Bad Gateway", mapOf("Content-Length" to "0", "Connection" to "close"))
                    return "502 error init HLS (${e.message})"
                }
                writeByteArrayResponse(request, out, "video/mp4", "public, max-age=3600", bytes, connection)
            }
            is HlsNativeProxy.Route.VideoSegment, is HlsNativeProxy.Route.AudioSegment -> {
                val isAudio = route is HlsNativeProxy.Route.AudioSegment
                val seq = if (route is HlsNativeProxy.Route.AudioSegment) route.sequence else (route as HlsNativeProxy.Route.VideoSegment).sequence
                val ext = if (route is HlsNativeProxy.Route.AudioSegment) route.ext else (route as HlsNativeProxy.Route.VideoSegment).ext
                val owner = (if (isAudio) prepared.audio?.playlist else prepared.playlist) ?: run {
                    writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0", "Connection" to "close"))
                    return "404 pista no encontrada"
                }
                val seg = (if (isAudio) session.nativeHls.audioSegments[seq] else session.nativeHls.videoSegments[seq])
                    ?: owner.segments.firstOrNull { it.sequence == seq }
                    ?: run {
                        writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0", "Connection" to "close"))
                        return "404 segmento $seq"
                    }
                val bytes = hlsStreamer.fetchSegmentForProxy(
                    seg, owner, session.headers, session.nativeHls.keyCache, session.segmentCache, cancelled, session.stats
                )
                if (bytes == null || cancelled.get()) {
                    writeHead(out, 502, "Bad Gateway", mapOf("Content-Length" to "0", "Connection" to "close"))
                    return "502 segmento $seq no disponible"
                }
                writeByteArrayResponse(
                    request, out, HlsNativeProxy.mimeForSegmentExtension(ext, isAudio), "public, max-age=300", bytes, connection
                )
            }
        }
    }

    private fun writeByteArrayResponse(
        request: HttpRequest,
        out: OutputStream,
        contentType: String,
        cacheControl: String,
        bytes: ByteArray,
        connection: StreamStats.Connection?
    ): String {
        val total = bytes.size.toLong()
        val headers = linkedMapOf(
            "Content-Type" to contentType,
            "Accept-Ranges" to "bytes",
            "Connection" to "close",
            "Cache-Control" to cacheControl
        )
        addCorsHeaders(headers)
        if (request.method == "HEAD") {
            headers["Content-Length"] = total.toString()
            writeHead(out, 200, "OK", headers)
            return "respondido"
        }
        if (total == 0L) {
            headers["Content-Length"] = "0"
            writeHead(out, 200, "OK", headers)
            return "segmento HLS vacío"
        }
        val span = when (val r = parseHttpByteRange(request.headers["range"], total)) {
            ByteRangeResult.None -> LocalSpan(0L, total - 1L, 200, "OK")
            is ByteRangeResult.Valid -> {
                headers["Content-Range"] = "bytes ${r.start}-${r.endInclusive}/$total"
                LocalSpan(r.start, r.endInclusive, 206, "Partial Content")
            }
            ByteRangeResult.Unsatisfiable -> {
                writeHead(out, 416, "Range Not Satisfiable", mapOf(
                    "Content-Range" to "bytes */$total",
                    "Content-Length" to "0",
                    "Connection" to "close"
                ))
                return "416, rango fuera de límite"
            }
        }
        val length = (span.endInclusive - span.start + 1L).toInt().coerceAtLeast(0)
        headers["Content-Length"] = length.toString()
        writeHead(out, span.status, span.reason, headers)
        if (length > 0) {
            val writeStart = System.nanoTime()
            out.write(bytes, span.start.toInt(), length)
            out.flush()
            connection?.sent(length, System.nanoTime() - writeStart)
        }
        return if (span.status == 206) "rango HLS ${span.start}-${span.endInclusive}" else "segmento HLS ($length B)"
    }

    /** @return cómo terminó, para el informe. */
    private fun serveHls(
        session: Session,
        request: HttpRequest,
        out: OutputStream,
        cancelled: AtomicBoolean,
        connection: StreamStats.Connection?
    ): String {
        val file = session.convertible
        val prepared = session.hls
        if (file == null && prepared == null) {
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
            return "sin video"
        }
        val isTs = session.kind == Kind.HLS_TS || file != null
        // Largo desconocido: sin Content-Length ni chunked; el fin del stream es el cierre del socket.
        val headers = linkedMapOf(
            "Content-Type" to (session.contentType ?: if (isTs) DlnaHeaders.TS_MIME else "video/mp4"),
            "Connection" to "close",
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DlnaHeaders.STREAM_FEATURES,
            "Cache-Control" to "no-cache"
        )
        addCaptionHeader(session, headers)
        // Un TV que se cortó (Kodi, tras ~20 s sin datos) se reconecta con "Range: bytes=N-". Si se le
        // contesta 200 desde el principio, lo toma como error y abandona: solo respondemos 206 si el índice lo ubica.
        val requestedFromByte = if (isTs && request.method == "GET") rangeStart(request.headers["range"]) else 0L
        val resumeValid = requestedFromByte > 0L &&
            (prepared?.playlist?.isLive == true || session.resumeIndex.locate(requestedFromByte) != null)
        val effectiveFromByte = if (resumeValid) requestedFromByte else 0L
        if (effectiveFromByte > 0L) {
            headers["Content-Range"] = safeContentRange(effectiveFromByte)
            writeHead(out, 206, "Partial Content", headers)
        } else {
            writeHead(out, 200, "OK", headers)
        }
        if (request.method == "HEAD") return "respondido"
        // Pueden llegar después de armado el stream (o cambiar de desfase): se leen de la sesión vigente
        val subtitles = { sessions[session.id]?.subtitles ?: session.subtitles }
        if (file != null) {
            val cueAt = if (session.conversion.burnSubtitles && subtitles() != null) CueFinder(subtitles)::at else null
            hlsStreamer.streamFile(
                file, session.conversion, out, cancelled, session.startOffsetSec, session.resumeIndex, effectiveFromByte, connection, cueAt
            )
            return "se mandó todo lo que había"
        }
        hlsStreamer.streamTo(
            prepared!!, session.headers, out, cancelled, session.startOffsetSec, session.resumeIndex, effectiveFromByte,
            session.segmentCache, connection, liveBehindSec = session.liveBehindSec, subtitles = subtitles
        )
        return "se mandó todo lo que había"
    }

    /** @return cómo terminó, para el informe. */
    private fun serveScreenMirror(
        session: Session,
        request: HttpRequest,
        out: OutputStream,
        cancelled: AtomicBoolean,
        connection: StreamStats.Connection?
    ): String {
        val hub = session.screenMirrorHub ?: run {
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
            return "sin captura de pantalla"
        }
        val headers = linkedMapOf(
            "Content-Type" to (session.contentType ?: DlnaHeaders.TS_MIME),
            "Connection" to "close",
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DlnaHeaders.STREAM_FEATURES,
            "Cache-Control" to "no-cache"
        )
        val fromByte = if (request.method == "GET") rangeStart(request.headers["range"]) else 0L
        if (request.method == "HEAD") {
            writeHead(out, 200, "OK", headers)
            return "respondido"
        }
        if (cancelled.get()) return "la cortó Castly (stop, salto u otro video)"
        hub.openStream(cancelled).use { source ->
            if (!source.awaitData(SCREEN_MIRROR_WAIT_MS, cancelled)) {
                if (cancelled.get()) return "la cortó Castly (stop, salto u otro video)"
                writeHead(out, 504, "Gateway Timeout", mapOf("Content-Length" to "0", "Connection" to "close"))
                return "el codificador no entregó cuadros a tiempo"
            }
            if (cancelled.get()) return "la cortó Castly (stop, salto u otro video)"
            if (fromByte > 0L) {
                headers["Content-Range"] = safeContentRange(fromByte)
                writeHead(out, 206, "Partial Content", headers)
            } else {
                writeHead(out, 200, "OK", headers)
            }
            copy(source, out, session.stats, connection)
        }
        return "transmisión de pantalla terminada"
    }

    /** @return cómo terminó, para el informe. */
    private fun serveWebSocket(
        session: Session,
        request: HttpRequest,
        out: OutputStream,
        cancelled: AtomicBoolean,
        connection: StreamStats.Connection?
    ): String {
        val headers = linkedMapOf(
            "Content-Type" to (session.contentType ?: DlnaHeaders.TS_MIME),
            "Connection" to "close",
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DlnaHeaders.STREAM_FEATURES,
            "Cache-Control" to "no-cache"
        )
        // En vivo no hay dónde retomar: a un TV que vuelve con "bytes=N-" se le sigue desde ahora
        val fromByte = if (request.method == "GET") rangeStart(request.headers["range"]) else 0L
        if (request.method == "HEAD") {
            writeHead(out, 200, "OK", headers)
            return "respondido"
        }
        if (cancelled.get()) return "la cortó Castly (stop, salto u otro video)"
        openWebSocket(session, cancelled).use { source ->
            if (cancelled.get()) return "la cortó Castly (stop, salto u otro video)"
            if (fromByte > 0L) {
                headers["Content-Range"] = safeContentRange(fromByte)
                writeHead(out, 206, "Partial Content", headers)
            } else {
                writeHead(out, 200, "OK", headers)
            }
            copy(source, out, session.stats, connection)
        }
        return "el WebSocket terminó"
    }

    /**
     * Primero un socket propio; si el sitio no lo acepta o no manda nada (token de un solo uso),
     * lo que recibe el de la página.
     */
    private fun openWebSocket(session: Session, cancelled: AtomicBoolean): InputStream {
        val direct = WebSocketSource.open(upstream, session.sourceUrl, session.headers, cancelled = cancelled)
        if (direct.awaitData(websocketDirectWaitMs, cancelled)) return direct
        val why = direct.failure ?: "no mandó nada en ${websocketDirectWaitMs / 1000} s"
        direct.close()
        if (cancelled.get()) throw SourceFailed("cancelado")
        Log.w(TAG, "WebSocket propio sin datos ($why): se pide a la página")
        val relay = PageRelay.open(session.sourceUrl, cancelled = cancelled)
        if (relay.awaitData(WEBSOCKET_RELAY_WAIT_MS, cancelled)) {
            onPageRelay?.invoke()
            return relay
        }
        relay.close()
        if (cancelled.get()) throw SourceFailed("cancelado")
        val message = "WebSocket: $why; la página tampoco pasó datos"
        session.stats.sourceEnded(message)
        throw SourceFailed(message)
    }

    private fun serveSubtitles(
        session: Session,
        request: HttpRequest,
        out: OutputStream,
        vtt: Boolean = false
    ): String {
        val subtitles = session.subtitles ?: run {
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
            return "404, el video no tiene subtítulos"
        }
        // En HLS cada salto es un stream nuevo que el TV cuenta desde 0
        val offset = if (session.isHls) (session.startOffsetSec * 1000).toLong() else 0L
        val text = if (vtt) subtitles.toVtt(offset) else subtitles.toSrt(offset)
        val body = text.toByteArray(Charsets.UTF_8)
        val contentType = if (vtt) "text/vtt; charset=utf-8" else "text/srt; charset=utf-8"
        val headers = linkedMapOf(
            "Content-Type" to contentType,
            "Content-Length" to body.size.toString(),
            "Connection" to "close",
            "transferMode.dlna.org" to "Interactive"
        )
        addCorsHeaders(headers)
        writeHead(out, 200, "OK", headers)
        if (request.method != "HEAD") {
            out.write(body)
            out.flush()
        }
        return "subtítulos (${subtitles.cues.size} líneas)"
    }

    /** Samsung y otros buscan los subtítulos en este header de la respuesta del video. */
    private fun addCaptionHeader(session: Session, headers: MutableMap<String, String>) {
        subtitlesUrlFor(session)?.let { headers["CaptionInfo.sec"] = it }
    }

    /** "bytes=1234-" o "bytes=1234-5678" -> 1234; 0 si no hay Range o no se entiende. */
    internal fun rangeStart(range: String?): Long =
        range?.trim()?.removePrefix("bytes=")?.substringBefore('-')?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

    internal sealed class ByteRangeResult {
        data object None : ByteRangeResult()
        data class Valid(val start: Long, val endInclusive: Long) : ByteRangeResult()
        data object Unsatisfiable : ByteRangeResult()
    }

    internal fun parseHttpByteRange(rangeHeader: String?, totalLength: Long): ByteRangeResult {
        val header = rangeHeader?.trim()?.takeIf { it.isNotEmpty() } ?: return ByteRangeResult.None
        if (totalLength <= 0L) return ByteRangeResult.Unsatisfiable
        if (!header.startsWith("bytes=", ignoreCase = true)) return ByteRangeResult.None
        val spec = header.substring(6).trim().substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return ByteRangeResult.Unsatisfiable
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
            if (suffix <= 0L) return ByteRangeResult.Unsatisfiable
            val start = (totalLength - suffix).coerceAtLeast(0L)
            return ByteRangeResult.Valid(start, totalLength - 1L)
        }
        val start = startPart.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
        if (start < 0L || start >= totalLength) return ByteRangeResult.Unsatisfiable
        val end = if (endPart.isEmpty()) {
            totalLength - 1L
        } else {
            val parsedEnd = endPart.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
            if (parsedEnd < start) return ByteRangeResult.Unsatisfiable
            parsedEnd.coerceAtMost(totalLength - 1L)
        }
        return ByteRangeResult.Valid(start, end)
    }

    private data class LocalSpan(val start: Long, val endInclusive: Long, val status: Int, val reason: String)

    /** Sirve un archivo local (`LocalMediaSource`) con soporte completo de Range (`206` y `416`). */
    private fun serveLocalFile(session: Session, request: HttpRequest, out: OutputStream, connection: StreamStats.Connection?): String {
        val source = session.localSource ?: run {
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
            return "404, archivo local no disponible"
        }
        val total = source.sizeBytes
        if (total <= 0L) {
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
            return "404, archivo local vacío"
        }
        val headers = linkedMapOf(
            "Content-Type" to (session.contentType ?: source.mimeType),
            "Accept-Ranges" to "bytes",
            "Connection" to "close",
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DlnaHeaders.SEEKABLE_FEATURES
        )
        addCorsHeaders(headers)
        addCaptionHeader(session, headers)
        if (request.method == "HEAD") {
            headers["Content-Length"] = total.toString()
            writeHead(out, 200, "OK", headers)
            return "respondido"
        }
        val span = when (val r = parseHttpByteRange(request.headers["range"], total)) {
            ByteRangeResult.None -> LocalSpan(0L, total - 1L, 200, "OK")
            is ByteRangeResult.Valid -> {
                headers["Content-Range"] = "bytes ${r.start}-${r.endInclusive}/$total"
                LocalSpan(r.start, r.endInclusive, 206, "Partial Content")
            }
            ByteRangeResult.Unsatisfiable -> {
                writeHead(out, 416, "Range Not Satisfiable", mapOf(
                    "Content-Range" to "bytes */$total",
                    "Content-Length" to "0",
                    "Connection" to "close"
                ))
                return "416, rango fuera de límite"
            }
        }
        val length = span.endInclusive - span.start + 1L
        headers["Content-Length"] = length.toString()
        val opened = try {
            source.open(span.start)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo abrir archivo local (${e.message})")
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0", "Connection" to "close"))
            return "404, no se pudo abrir el archivo local"
        }
        opened.use { input ->
            writeHead(out, span.status, span.reason, headers)
            copy(input, out, session.stats, connection, maxBytes = length)
        }
        return if (span.status == 206) "rango local ${span.start}-${span.endInclusive}" else "se mandó archivo local completo"
    }

    /** @return cómo terminó, para el informe. */
    private fun serveProgressive(session: Session, request: HttpRequest, out: OutputStream, connection: StreamStats.Connection?): String {
        // HEAD: muchos CDNs responden 405/403, asi que pedimos 1 byte por GET para conocer el tamaño.
        val range = if (request.method == "HEAD") "bytes=0-0" else request.headers["range"]
        val response = try {
            upstream.execute(session.sourceUrl, session.headers, range)
        } catch (e: IOException) {
            session.stats.sourceEnded("Pedido del video a la página: ${e.message}")
            throw SourceFailed(e.message.orEmpty())
        }
        response.use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || body == null) {
                Log.e(TAG, "Upstream respondió ${resp.code} (${UpstreamClient.hostOf(session.sourceUrl)})")
                session.stats.sourceEnded("La página respondió HTTP ${resp.code} al pedir el video")
                writeHead(out, 502, "Bad Gateway", mapOf("Content-Length" to "0"))
                return "502, la página respondió HTTP ${resp.code}"
            }
            val upstreamType = resp.header("Content-Type").orEmpty()
            val headers = linkedMapOf(
                "Content-Type" to (session.contentType
                    ?: if (upstreamType.startsWith("video/")) upstreamType.substringBefore(';') else "video/mp4"),
                "Accept-Ranges" to "bytes",
                "Connection" to "close",
                "transferMode.dlna.org" to "Streaming",
                "contentFeatures.dlna.org" to DlnaHeaders.SEEKABLE_FEATURES
            )
            addCorsHeaders(headers)
            addCaptionHeader(session, headers)
            val contentRange = resp.header("Content-Range")
            if (request.method == "HEAD") {
                val total = contentRange?.substringAfter('/')?.toLongOrNull()
                    ?: if (resp.code == 206) null else resp.header("Content-Length")?.toLongOrNull()
                total?.let { headers["Content-Length"] = it.toString() }
                writeHead(out, 200, "OK", headers)
                return "respondido"
            }
            resp.header("Content-Length")?.let { headers["Content-Length"] = it }
            val status = if (resp.code == 206 && request.headers["range"] != null) 206 else 200
            if (status == 206 && contentRange != null) headers["Content-Range"] = contentRange
            writeHead(out, status, if (status == 206) "Partial Content" else "OK", headers)
            copy(body.byteStream(), out, session.stats, connection)
            return "se mandó todo lo pedido"
        }
    }

    private fun copy(
        input: InputStream,
        out: OutputStream,
        stats: StreamStats,
        connection: StreamStats.Connection?,
        maxBytes: Long = Long.MAX_VALUE
    ) {
        val buffer = ByteArray(COPY_BUFFER)
        var remaining = maxBytes
        while (remaining > 0L) {
            val readStart = System.nanoTime()
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = try {
                input.read(buffer, 0, toRead)
            } catch (e: IOException) {
                stats.sourceEnded("La descarga desde la página se cortó: ${e.message}")
                throw SourceFailed(e.message.orEmpty())
            }
            connection?.waited(System.nanoTime() - readStart)
            if (read < 0) break
            val writeStart = System.nanoTime()
            out.write(buffer, 0, read)
            connection?.sent(read, System.nanoTime() - writeStart)
            if (maxBytes != Long.MAX_VALUE) remaining -= read
        }
        out.flush()
    }

    // ── HTTP minimo ──────────────────────────────────────────────────────────

    private class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>, // claves en minuscula
        val query: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
        val bodyTooLarge: Boolean = false
    )

    private fun readRequest(input: InputStream): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        var count = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (++count > MAX_HEADERS) return null
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val method = parts[0].uppercase()
        val path = normalizeTargetPath(parts[1])
        val query = parseQuery(parts[1])
        val rawLength = headers["content-length"]
        val contentLength = if (rawLength != null) {
            rawLength.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        } else {
            0
        }
        if (contentLength > MAX_POST_BODY_BYTES) {
            return HttpRequest(method, path, headers, query, bodyTooLarge = true)
        }
        val body = if (method == "POST" && contentLength > 0) {
            val bytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(bytes, offset, contentLength - offset)
                if (read < 0) return null
                offset += read
            }
            bytes
        } else {
            ByteArray(0)
        }
        return HttpRequest(method, path, headers, query, body)
    }

    private fun parseQuery(rawTarget: String): Map<String, String> {
        val rawQuery = rawTarget.substringAfter('?', "")
        if (rawQuery.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            if (key.isNotEmpty()) result[key] = value
        }
        return result
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun writeHead(out: OutputStream, code: Int, reason: String, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
        sb.append("Server: ${DlnaHeaders.SERVER}\r\n")
        for ((k, v) in headers) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    fun localIpAddress(): String? {
        // La IP de la red Wi-Fi o Ethernet según el sistema (C-10); el nombre de interfaz queda de respaldo
        // (equipos donde no se llama wlan0, Ethernet, o los tests sin ConnectivityManager)
        com.personal.castly.cast.LanNetwork.status().ipv4?.let { return it }
        var fallback: String? = null
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (intf in interfaces) {
            if (!intf.isUp || intf.isLoopback) continue
            for (addr in intf.inetAddresses) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                // Preferimos Wi-Fi (wlan) frente a datos moviles (rmnet) o VPN (tun)
                if (intf.name.startsWith("wlan")) return addr.hostAddress
                if (fallback == null && !intf.name.startsWith("rmnet") && !intf.name.startsWith("tun")) {
                    fallback = addr.hostAddress
                }
            }
        }
        return fallback
    }
}
