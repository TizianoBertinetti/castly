package com.personal.castly.core.stream

import android.util.Log
import com.personal.castly.core.sniffer.SplitStreams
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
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
 *  - /<id>/sub.srt    Subtítulos del video (si tiene), corridos al inicio del stream
 */
object MediaStreamServer {

    private const val TAG = "MediaStreamServer"
    private const val PREFERRED_PORT = 46000
    private const val COPY_BUFFER = 64 * 1024

    enum class Kind { HLS_TS, HLS_FMP4, PROGRESSIVE, WEBSOCKET_TS }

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
        val subtitles: Subtitles.Track? = null
    ) {
        val isHls: Boolean get() = kind != Kind.PROGRESSIVE
        val isLive: Boolean get() = kind == Kind.WEBSOCKET_TS || hls?.playlist?.isLive == true
        /** Duracion total conocida (solo HLS VOD); 0 si se desconoce. */
        val durationSec: Double get() = hls?.playlist?.takeIf { !it.isLive }?.totalDurationSec ?: 0.0
    }

    /** Headers DLNA de respuesta. Centralizados para ajustarlos con lo que capture tools/spy_renderer.py. */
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
    private const val MAX_SUBTITLE_SEGMENTS = 600
    private const val SUBTITLE_DOWNLOADS = 6
    private const val ACCEPT_RETRY_MS = 200L
    private const val WEBSOCKET_DIRECT_WAIT_MS = 6_000L
    private const val WEBSOCKET_RELAY_WAIT_MS = 10_000L

    private val sessions = ConcurrentHashMap<String, Session>()
    private val activeStreams = ConcurrentHashMap<Socket, AtomicBoolean>()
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
        val allowed = allowedClient ?: return false
        return ip == allowed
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

    lateinit var upstream: UpstreamClient
        private set
    private lateinit var hlsStreamer: HlsStreamer

    @Synchronized
    fun start(client: UpstreamClient): Int {
        serverSocket?.let { return it.localPort }
        upstream = client
        hlsStreamer = HlsStreamer(client)
        val socket = ServerSocket().apply { reuseAddress = true }
        try {
            socket.bind(InetSocketAddress(PREFERRED_PORT))
        } catch (e: IOException) {
            Log.w(TAG, "Puerto $PREFERRED_PORT ocupado, usando uno libre")
            socket.bind(InetSocketAddress(0))
        }
        serverSocket = socket
        executor.execute { acceptLoop(socket) }
        Log.i(TAG, "Servidor de streaming en puerto ${socket.localPort}")
        return socket.localPort
    }

    @Synchronized
    fun stop() {
        closeActiveStreams()
        runCatching { serverSocket?.close() }
        serverSocket = null
        sessions.clear()
    }

    /** Resuelve el HLS (variante, tipo de segmento) antes de avisar al TV. Bloqueante: llamar desde IO. */
    fun prepareHls(sourceUrl: String, headers: Map<String, String>, stats: StreamStats = StreamStats(), choice: StreamChoice = StreamChoice()): Session {
        val prepared = hlsStreamer.prepare(sourceUrl, headers, choice)
        val kind = if (prepared.outputsTs) Kind.HLS_TS else Kind.HLS_FMP4
        return register(Session(newId(), kind, sourceUrl, headers, prepared, stats = stats)).also { warmUp(it) }
    }

    /** Video y audio separados (YouTube en alta calidad): se mezclan en un TS, como un HLS. */
    fun prepareSplit(split: SplitStreams, headers: Map<String, String>, stats: StreamStats = StreamStats()): Session {
        val prepared = hlsStreamer.prepareSplit(split, headers)
        return register(Session(newId(), Kind.HLS_TS, split.video.url, headers, prepared, stats = stats)).also { warmUp(it) }
    }

    /** La misma sesión con subtítulos (se sirven en /<id>/sub.srt). */
    fun withSubtitles(session: Session, subtitles: Subtitles.Track): Session =
        session.copy(subtitles = subtitles).also { updated -> sessions.computeIfPresent(session.id) { _, _ -> updated } }

    fun subtitlesUrlFor(session: Session): String? =
        session.subtitles?.let { urlFor(session).substringBeforeLast('/') + "/sub.srt" }

    /**
     * Baja y convierte subtítulos: un .vtt/.srt suelto o un playlist HLS de pedazos WebVTT (solo
     * VOD). null si no hay cues. Bloqueante: llamar desde IO.
     */
    fun loadSubtitles(url: String, headers: Map<String, String>): List<Subtitles.Cue>? {
        val first = upstream.fetchText(url, headers)
        if (!first.body.trimStart().startsWith("#EXTM3U")) return Subtitles.parse(first.body).takeIf { it.isNotEmpty() }
        val playlist = HlsPlaylist.parseMedia(first.body, first.finalUrl)
        if (playlist.isLive || playlist.segments.isEmpty() || playlist.segments.size > MAX_SUBTITLE_SEGMENTS) return null
        val pool = Executors.newFixedThreadPool(SUBTITLE_DOWNLOADS)
        try {
            val parts = playlist.segments.map { segment ->
                pool.submit<List<Subtitles.Cue>> { Subtitles.parse(upstream.fetchText(segment.url, headers).body) }
            }.map { it.get(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            return Subtitles.merge(parts).takeIf { it.isNotEmpty() }
        } finally {
            pool.shutdownNow()
        }
    }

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

    /**
     * Seek en HLS VOD: el TS continuo no tiene largo, asi que el TV no puede saltar dentro de el.
     * Creamos un stream nuevo que arranca en el segmento que contiene [targetSec].
     */
    fun seekHls(session: Session, targetSec: Double): Session {
        val playlist = session.hls?.playlist ?: return session
        val start = HlsStreamer.segmentAt(playlist, targetSec.coerceAtLeast(0.0))?.startSec ?: 0.0
        return register(session.copy(id = newId(), startOffsetSec = start, resumeIndex = HlsStreamer.ResumeIndex()))
            .also { warmUp(it) }
    }

    private fun warmUp(session: Session) {
        session.hls?.let { hlsStreamer.warmUp(it, session.headers, session.segmentCache, session.startOffsetSec, session.stats) }
    }

    fun urlFor(session: Session): String {
        val port = serverSocket?.localPort ?: PREFERRED_PORT
        val file = when (session.kind) {
            Kind.HLS_TS -> "stream.ts"
            Kind.HLS_FMP4 -> "stream.mp4"
            Kind.PROGRESSIVE -> "video.mp4"
            Kind.WEBSOCKET_TS -> "live.ts"
        }
        // Sin "&": el Philips 43PFG5102 recién prendido acepta una URL con "&" y nunca la va a buscar
        // (queda cargando hasta desenchufarlo). El id cambia en cada video y en cada salto, así que
        // también evita que el TV use lo que tenía en cache (antes lo hacía un t=<hora>).
        return "http://${localIpAddress() ?: "127.0.0.1"}:$port/${session.id}/$file"
    }

    /** El id de "/<id>/stream.ts"; null si el camino no tiene esa forma. */
    internal fun sessionIdOf(path: String): String? =
        path.trim('/').split('/').takeIf { it.size == 2 && it[0].isNotEmpty() }?.get(0)

    /**
     * Corta los streams en curso (al hacer Stop, un seek o castear otro video). Además de avisar,
     * cierra los sockets: un hilo bloqueado escribiendo a un TV en pausa no vería el aviso nunca.
     */
    fun cancelActiveStreams() {
        closeActiveStreams()
    }

    private fun closeActiveStreams() {
        closedByApp += activeStreams.keys
        activeStreams.values.forEach { it.set(true) }
        activeStreams.keys.forEach { runCatching { it.close() } }
    }

    /** El TV aceptó el video con otro tipo (ej. video/mp2t): el servidor tiene que contestar con ese. */
    fun setContentType(session: Session, mimeType: String) {
        sessions.computeIfPresent(session.id) { _, current -> current.copy(contentType = mimeType) }
    }

    private fun register(session: Session): Session {
        sessions.clear() // un video a la vez
        sessions[session.id] = session
        currentStats = session.stats
        return session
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
    @Synchronized
    private fun reopen(broken: ServerSocket) {
        if (serverSocket !== broken) return
        val port = broken.localPort
        runCatching { broken.close() }
        val socket = ServerSocket().apply { reuseAddress = true }
        try {
            socket.bind(InetSocketAddress(port))
        } catch (e: IOException) {
            Log.e(TAG, "No se pudo reabrir el puerto $port: ${e.message}")
            socket.bind(InetSocketAddress(0))
        }
        serverSocket = socket
        executor.execute { acceptLoop(socket) }
        Log.w(TAG, "Servidor reabierto en el puerto ${socket.localPort}")
    }

    private fun handle(socket: Socket) {
        val cancelled = AtomicBoolean(false)
        activeStreams[socket] = cancelled
        var connection: StreamStats.Connection? = null
        var end = "terminó"
        try {
            socket.use { s ->
                if (!isAllowed(s.inetAddress?.hostAddress, isOwnAddress(s.inetAddress))) {
                    Log.w(TAG, "Pedido rechazado de ${s.inetAddress?.hostAddress}: no es el TV elegido ($allowedClient)")
                    end = "rechazado: no es el TV elegido"
                    return
                }
                s.tcpNoDelay = true
                s.soTimeout = REQUEST_TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val request = readRequest(input) ?: return
                s.soTimeout = 0
                Log.i(TAG, "TV ${s.inetAddress.hostAddress} -> ${request.method} ${request.path} Range=${request.headers["range"]}")
                Log.d(TAG, "Headers TV: ${request.headers}")
                val out = s.getOutputStream()
                val session = sessionIdOf(request.path)?.let { sessions[it] }
                connection = (session?.stats ?: currentStats)?.connect(request.method, request.headers["range"], request.headers["user-agent"])
                if (session == null) {
                    end = "404, pidió un video que ya no está"
                    writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
                    return
                }
                end = when {
                    request.path.endsWith("/sub.srt") -> serveSubtitles(session, request, out)
                    session.kind == Kind.PROGRESSIVE -> serveProgressive(session, request, out, connection)
                    session.kind == Kind.WEBSOCKET_TS -> serveWebSocket(session, request, out, connection)
                    else -> serveHls(session, request, out, cancelled, connection)
                }
            }
        } catch (e: SourceFailed) {
            Log.w(TAG, "La página cortó el video: ${e.message}")
            end = "la página cortó (${e.message})"
        } catch (e: IOException) {
            Log.d(TAG, "Conexion cerrada: ${e.message}")
            end = if (isPhoneNetworkDrop(e) && socket !in closedByApp) "$PHONE_NETWORK_DROP (${e.message})" else "el TV cortó (${e.message})"
        } catch (e: Exception) {
            Log.e(TAG, "Error sirviendo al TV", e)
            end = "error (${e.message})"
        } finally {
            activeStreams.remove(socket)
            if (closedByApp.remove(socket)) end = "la cortó Castly (stop, salto u otro video)"
            connection?.finish(end)
            if (end.startsWith(PHONE_NETWORK_DROP)) {
                Log.w(TAG, "Se cortó la red del celular: $end")
                onPhoneNetworkDrop?.invoke()
            }
        }
    }

    /** Cómo empieza el final de una conexión que cortó el celular al rearmar su red. */
    const val PHONE_NETWORK_DROP = "se cortó la red del celular"

    /** Falló la descarga desde la página (no la conexión con el TV). */
    private class SourceFailed(message: String) : IOException(message)

    /** @return cómo terminó, para el informe. */
    private fun serveHls(
        session: Session,
        request: HttpRequest,
        out: OutputStream,
        cancelled: AtomicBoolean,
        connection: StreamStats.Connection?
    ): String {
        val isTs = session.kind == Kind.HLS_TS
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
        // contesta 200 desde el principio, lo toma como error y abandona: se retoma desde ese byte.
        val fromByte = if (isTs && request.method == "GET") rangeStart(request.headers["range"]) else 0L
        if (fromByte > 0) {
            headers["Content-Range"] = "bytes $fromByte-${fromByte + OPEN_ENDED_LENGTH - 1}/*"
            writeHead(out, 206, "Partial Content", headers)
        } else {
            writeHead(out, 200, "OK", headers)
        }
        if (request.method == "HEAD") return "respondido"
        hlsStreamer.streamTo(
            session.hls ?: return "sin video", session.headers, out, cancelled, session.startOffsetSec, session.resumeIndex, fromByte,
            session.segmentCache, connection
        )
        return "se mandó todo lo que había"
    }

    /** @return cómo terminó, para el informe. */
    private fun serveWebSocket(session: Session, request: HttpRequest, out: OutputStream, connection: StreamStats.Connection?): String {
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
        openWebSocket(session).use { source ->
            if (fromByte > 0) {
                headers["Content-Range"] = "bytes $fromByte-${fromByte + OPEN_ENDED_LENGTH - 1}/*"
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
    private fun openWebSocket(session: Session): InputStream {
        val direct = WebSocketSource.open(upstream, session.sourceUrl, session.headers)
        if (direct.awaitData(WEBSOCKET_DIRECT_WAIT_MS)) return direct
        val why = direct.failure ?: "no mandó nada en ${WEBSOCKET_DIRECT_WAIT_MS / 1000} s"
        direct.close()
        Log.w(TAG, "WebSocket propio sin datos ($why): se pide a la página")
        val relay = PageRelay.open(session.sourceUrl)
        if (relay.awaitData(WEBSOCKET_RELAY_WAIT_MS)) {
            onPageRelay?.invoke()
            return relay
        }
        relay.close()
        val message = "WebSocket: $why; la página tampoco pasó datos"
        session.stats.sourceEnded(message)
        throw SourceFailed(message)
    }

    private fun serveSubtitles(session: Session, request: HttpRequest, out: OutputStream): String {
        val subtitles = session.subtitles ?: run {
            writeHead(out, 404, "Not Found", mapOf("Content-Length" to "0"))
            return "404, el video no tiene subtítulos"
        }
        // En HLS cada salto es un stream nuevo que el TV cuenta desde 0
        val offset = if (session.isHls) (session.startOffsetSec * 1000).toLong() else 0L
        val body = subtitles.toSrt(offset).toByteArray(Charsets.UTF_8)
        writeHead(out, 200, "OK", linkedMapOf(
            "Content-Type" to "text/srt; charset=utf-8",
            "Content-Length" to body.size.toString(),
            "Connection" to "close",
            "transferMode.dlna.org" to "Interactive"
        ))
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
                Log.e(TAG, "Upstream respondio ${resp.code} para ${session.sourceUrl}")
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
            addCaptionHeader(session, headers)
            val contentRange = resp.header("Content-Range")
            if (request.method == "HEAD") {
                val total = contentRange?.substringAfter('/')?.toLongOrNull() ?: resp.header("Content-Length")?.toLongOrNull()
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

    private fun copy(input: InputStream, out: OutputStream, stats: StreamStats, connection: StreamStats.Connection?) {
        val buffer = ByteArray(COPY_BUFFER)
        while (true) {
            val readStart = System.nanoTime()
            val read = try {
                input.read(buffer)
            } catch (e: IOException) {
                stats.sourceEnded("La descarga desde la página se cortó: ${e.message}")
                throw SourceFailed(e.message.orEmpty())
            }
            connection?.waited(System.nanoTime() - readStart)
            if (read < 0) break
            val writeStart = System.nanoTime()
            out.write(buffer, 0, read)
            connection?.sent(read, System.nanoTime() - writeStart)
        }
        out.flush()
    }

    // ── HTTP minimo ──────────────────────────────────────────────────────────

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String> // claves en minuscula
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
        return HttpRequest(parts[0].uppercase(), parts[1].substringBefore('?'), headers)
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
        for (intf in NetworkInterface.getNetworkInterfaces()) {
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
