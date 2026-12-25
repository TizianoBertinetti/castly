package com.personal.castly.core.stream

import com.personal.castly.core.sniffer.VideoSnifferClient
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Cliente HTTP hacia el CDN original. Inyecta los headers capturados en el navegador
 * (Referer, Origin, User-Agent) y las cookies vigentes del WebView en CADA peticion
 * (playlist, segmentos y claves), que es lo que exigen los CDNs con anti-hotlinking.
 *
 * Con [publicOnly] no se pide nada a la red local ni al propio celular, aunque se llegue ahí por una
 * redirección o por DNS (S-2): es para las URLs que propone una página web.
 */
class UpstreamClient(
    private val publicOnly: Boolean = false,
    private val cookieProvider: (String) -> String? = { null }
) {
    /** El mismo cliente para todos (P-2): comparten el pool de conexiones y los hilos de OkHttp. */
    private val client: OkHttpClient get() = if (publicOnly) PUBLIC_ONLY else SHARED

    /**
     * @param timeoutMs tope para el pedido completo (incluida la descarga). Solo para segmentos y
     *        claves: el proxy de MP4 es una única descarga larga y no puede tener tope.
     */
    fun execute(url: String, headers: Map<String, String>, range: String? = null, timeoutMs: Long? = null): Response {
        val builder = requestWithHeaders(url, headers).get()
        if (range != null) builder.header("Range", range)
        // newBuilder comparte conexiones y threads con el cliente base: crearlo por pedido es barato
        val http = if (timeoutMs == null) client else client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        return http.newCall(builder.build()).execute()
    }

    /**
     * WebSocket con los headers de la página (Origin, User-Agent, cookies), como lo abre el player.
     * Sin timeout de lectura: el que lee decide cuánto esperar (ver [ByteQueueStream]).
     * Tampoco sigue redirecciones, igual que los navegadores.
     */
    fun openWebSocket(url: String, headers: Map<String, String>, listener: WebSocketListener): WebSocket =
        webSocketClient.newWebSocket(requestWithHeaders(url, headers).build(), listener)

    private val webSocketClient: OkHttpClient by lazy {
        client.newBuilder().readTimeout(0, TimeUnit.SECONDS).followRedirects(false)
            // OkHttp no corre los interceptores de red en un WebSocket: ahí el destino se revisa al resolver el nombre
            .apply { if (publicOnly) dns(PUBLIC_DNS) }
            .build()
    }

    private fun requestWithHeaders(url: String, headers: Map<String, String>): Request.Builder {
        // OkHttp acepta ws:// y wss://; las cookies del WebView están guardadas con http(s)://
        val builder = Request.Builder().url(url)
        for ((k, v) in headers) {
            val key = k.lowercase()
            if (key in DROPPED_HEADERS || key.startsWith("sec-websocket")) continue
            builder.header(k, v)
        }
        // Si la misma cookie está capturada y en el navegador, vale la del navegador: es la más nueva
        val cookies = listOfNotNull(
            headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value,
            cookieProvider(url.replaceFirst(Regex("^ws", RegexOption.IGNORE_CASE), "http"))
        ).flatMap { it.split(';') }.map { it.trim() }.filter { it.isNotEmpty() }
            .associateBy { it.substringBefore('=') }.values.joinToString("; ")
        if (cookies.isNotBlank()) builder.header("Cookie", cookies)
        return builder
    }

    /** Un playlist y la URL de la que vino de verdad (después de las redirecciones). */
    class Text(val body: String, val finalUrl: String)

    /** Cuerpo crudo acotado en bytes y URL final, para respuestas donde importa detectar el charset. */
    class Raw(val bytes: ByteArray, val finalUrl: String)

    /**
     * Las rutas relativas de un playlist se resuelven contra [Text.finalUrl], como hace el
     * navegador: si "canal.m3u8" redirige a otro servidor, los segmentos están en ese servidor.
     */
    fun fetchText(url: String, headers: Map<String, String>): Text =
        execute(url, headers).use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} en ${hostOf(url)}")
            Text(String(readCapped(resp, MAX_TEXT_BYTES, url), Charsets.UTF_8), resp.request.url.toString())
        }

    fun fetchRaw(url: String, headers: Map<String, String>, timeoutMs: Long? = null): Raw =
        execute(url, headers, timeoutMs = timeoutMs).use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} en ${hostOf(url)}")
            Raw(readCapped(resp, MAX_TEXT_BYTES, url), resp.request.url.toString())
        }

    fun fetchBytes(url: String, headers: Map<String, String>, range: LongRange? = null, timeoutMs: Long? = null): ByteArray =
        execute(url, headers, range?.let { "bytes=${it.first}-${it.last}" }, timeoutMs).use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} en ${hostOf(url)}")
            readCapped(resp, MAX_SEGMENT_BYTES, url)
        }

    internal companion object {
        internal fun sharedOkHttpClient(): OkHttpClient = SHARED
        internal fun publicOnlyOkHttpClient(): OkHttpClient = PUBLIC_ONLY
        internal val droppedRequestHeaders: Set<String> get() = DROPPED_HEADERS

        val SHARED: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .addInterceptor(InlinePlaylists.interceptor)
                .build()
        }

        /** [SHARED] sin acceso a la red local. Corre en cada salto, así que también revisa las redirecciones. */
        private val PUBLIC_ONLY: OkHttpClient by lazy {
            SHARED.newBuilder().addNetworkInterceptor { chain ->
                val route = chain.connection()?.route()
                // Con proxy el socket apunta al proxy, que puede ser local: ahí solo se puede mirar la URL
                val allowed = if (route != null && route.proxy.type() == Proxy.Type.DIRECT) {
                    route.socketAddress.address?.let(VideoSnifferClient::isPublicAddress) == true
                } else {
                    VideoSnifferClient.isPublicMediaUrl(chain.request().url.toString())
                }
                if (!allowed) throw IOException(LOCAL_NETWORK_REFUSED)
                chain.proceed(chain.request())
            }.build()
        }

        internal val PUBLIC_DNS = object : Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                Dns.SYSTEM.lookup(hostname).filter(VideoSnifferClient::isPublicAddress)
                    .ifEmpty { throw UnknownHostException(LOCAL_NETWORK_REFUSED) }
        }

        const val LOCAL_NETWORK_REFUSED = "La página apunta a un equipo de la red local y Castly no lo abre"

        /** Solo el dominio: la ruta y los parámetros de un CDN suelen llevar tokens y esto termina en el log. */
        fun hostOf(url: String): String =
            url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')

        /** Topes de lo que se baja entero a memoria (S-7): una respuesta gigante no tira la app. */
        const val MAX_TEXT_BYTES = 4L * 1024 * 1024        // playlists y subtítulos
        const val MAX_SEGMENT_BYTES = 64L * 1024 * 1024    // un segmento, una clave o un init

        fun readCapped(resp: Response, max: Long, url: String): ByteArray {
            val body = resp.body ?: return ByteArray(0)
            val declared = body.contentLength()
            if (declared > max) throw IOException("Respuesta demasiado grande ($declared bytes) en ${hostOf(url)}")
            val out = java.io.ByteArrayOutputStream(if (declared in 1..max) declared.toInt() else 64 * 1024)
            body.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > max) throw IOException("Respuesta demasiado grande (más de $max bytes) en ${hostOf(url)}")
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }

        /** Hop-by-hop o que OkHttp debe manejar solo (Accept-Encoding: si lo pasamos, no descomprime). */
        val DROPPED_HEADERS = setOf(
            "host", "range", "connection", "content-length", "accept-encoding",
            "transfer-encoding", "upgrade", "cookie", "if-range", "if-none-match", "if-modified-since"
        )
    }
}
