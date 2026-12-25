package com.personal.castly.core.sniffer

import android.graphics.Bitmap
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.personal.castly.core.stream.InlinePlaylists
import com.personal.castly.core.adblocker.AdBlockEngine
import com.personal.castly.data.settings.AppSettings
import com.personal.castly.core.stream.PageRelay
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.util.Base64

/**
 * WebViewClient central de Castly.
 *
 * Responsabilidades:
 * 1. [AdBlock] Interceptar y bloquear peticiones a dominios publicitarios.
 * 2. [Sniff - Pasivo] Detectar URLs de video (.m3u8, .mpd, .mp4 en la ruta) en shouldInterceptRequest.
 * 3. [Sniff - Activo] video_sniffer.js (document-start en todos los frames si el WebView lo
 *    soporta, ver [installDocumentStartScripts]) y ad_cleaner.js al terminar la carga (solo
 *    oculta los huecos de anuncios bloqueados; los popups los frena onCreateWindow).
 * 4. Callbacks de estado (loading, página cargada, errores).
 *
 * @param onVideoDetected Callback invocado cuando se detecta una URL de video.
 *                        Se llama en el hilo principal o de IO — el ViewModel debe
 *                        usar launch{} si quiere actualizar StateFlow.
 * @param onPageStateChanged Callback con el estado de carga de la página.
 */
open class VideoSnifferClient(
    private val onVideoDetected: (VideoUrl) -> Unit,
    private val onPageStateChanged: (PageState) -> Unit,
    /** La página reprodujo esta URL en un <audio>: si se había tomado como el video, no lo era. */
    private val onAudioOnly: (String) -> Unit = {},
    /** Subtítulos que cargó el player (un <track>, su configuración o un pedido .vtt/.srt). */
    private val onSubtitleDetected: (SubtitleTrack) -> Unit = {},
    /** El .vtt que se había tomado como subtítulos trae las miniaturas de la barra. */
    private val onSubtitleDiscarded: (String) -> Unit = {},
    /** Calidades y pedazos que nombra un playlist: son parte de un video, no otros. */
    private val onPlaylistParts: (Set<String>) -> Unit = {},
    /** El player trae el video de una forma que no se puede mandar (p.ej. un WebSocket sin MPEG-TS). */
    private val onUnsupportedPlayer: () -> Unit = {},
    /** El proceso de render del WebView se cayó (C-7): la pantalla arma uno nuevo en la URL que se pasa. */
    private val onRenderGone: (String?) -> Unit = {}
) : WebViewClient() {

    /** Sin esto, si el render del WebView se cae (sitios pesados, falta de memoria), se cae toda la app. */
    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
        Log.w(TAG, "Se cayó el render del WebView (crash=${detail.didCrash()}): se arma uno nuevo")
        val url = view.url
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        view.destroy()
        onRenderGone(url)
        return true
    }

    /** true si video_sniffer.js ya corre como document-start script en todos los frames. */
    private var snifferRunsAtDocumentStart = false

    /** Host normalizado de la página actual del frame principal, para respetar pausa por sitio. */
    @Volatile
    private var currentPageHost: String? = null

    /** URLs que la página usa en un <audio> (música de fondo): aunque terminen en .mp4 no son video. */
    private val audioSources: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Lo que nombran los playlists que leyó la página (ver [AndroidBridge.onPlaylistParts]). */
    private val playlistParts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    companion object {
        private const val TAG = "VideoSnifferClient"

        private const val SNIFFER_SCRIPT = "js/video_sniffer.js"
        private const val AD_CLEANER_SCRIPT = "js/ad_cleaner.js"

        /**
         * Marcas en la ruta que identifican streams de video. Los mime types no aparecen en
         * la URL y "manifest" a secas matchea manifest.json/site.webmanifest de cualquier sitio.
         */
        private val VIDEO_EXTENSION = Regex("""\.(m3u8|mpd|mp4)(/|$)""")
        /** En una carpeta /hls/ o /dash/, solo lo que no tiene extensión: ahí también hay .js, .css e imágenes. */
        private val VIDEO_DIRECTORY = Regex("""/(hls|dash)/(.*/)?[^/.]+$""")
        /** Pedazos de un MP4 cortado ("init.mp4", "seg-12-v1.mp4"): el video es el manifiesto que los nombra. */
        private val MP4_PIECE = Regex("""/(init([-_.]?(stream|video|audio)?[-_]?\w{0,4})?|(seg|segment|chunk|frag|fragment)[-_.]?\d+([-_.][^/]*)?)\.mp4$""")
        private val SUBTITLE_EXTENSIONS = listOf(".vtt", ".webvtt", ".srt", ".ass", ".ssa", ".ttml", ".dfxp")

        private const val MAX_AUDIO_SOURCES = 200
        private const val MAX_PLAYLIST_PARTS = 20_000


        /** Caché global en memoria para scripts JS */
        private val scriptCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        /** Instancia activa atendiendo pedidos de Service Workers mientras el navegador esté montado. */
        @Volatile
        private var activeServiceWorkerOwner: VideoSnifferClient? = null

        private val delegatingServiceWorkerClient = object : ServiceWorkerClientCompat() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                activeServiceWorkerOwner?.intercept(request, RequestLog.Source.WORKER)
        }

        private val noopServiceWorkerClient = object : ServiceWorkerClientCompat() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = null
        }

        /** "seg12", "chunk_3": pedazos, no «perseguidos» ni «el-segundo-acto». */
        private val SUBTITLE_PIECE = Regex("(^|[-_.])(seg|segment|chunk|frag|fragment)[-_.]?\\d+")

        /**
         * Un archivo de subtítulos suelto (.vtt, .srt, .ass, .ttml). No los pedazos de un HLS de subtítulos
         * (esos se toman del master) ni las miniaturas de la barra, que también vienen en .vtt.
         */
        internal fun isSubtitleUrl(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#').lowercase()
            if (SUBTITLE_EXTENSIONS.none { path.endsWith(it) }) return false
            val name = path.substringAfterLast('/')
            return listOf("thumb", "sprite", "preview", "storyboard").none { it in name } && !SUBTITLE_PIECE.containsMatchIn(name)
        }

        /**
         * Solo cuenta la ruta: en los parámetros suele venir otra URL que no es el video en sí
         * (el ping de estadísticas de JW Player lleva "…mpd" en el query, la página de un player
         * lleva "?url=…m3u8").
         */
        internal fun isVideoUrl(url: String): Boolean {
            val path = pathOf(url)
            return (VIDEO_EXTENSION.containsMatchIn(path) && !MP4_PIECE.containsMatchIn(path)) || VIDEO_DIRECTORY.containsMatchIn(path)
        }

        internal fun detectStreamType(url: String): StreamType {
            val path = pathOf(url)
            return when {
                ".m3u8" in path -> StreamType.HLS
                ".mpd" in path -> StreamType.DASH
                ".mp4" in path -> StreamType.MP4
                else -> StreamType.UNKNOWN
            }
        }

        /**
         * Lo que llega por el puente JS puede venir de cualquier frame, incluida la publicidad (S-2): se acepta
         * solo http(s) o ws(s) hacia Internet. Una dirección de la red local, del propio celular o un esquema
         * raro haría que el celular pida eso con las cookies del navegador y se lo pase a la TV.
         */
        internal fun isPublicMediaUrl(url: String): Boolean {
            val trimmed = url.trim()
            val scheme = trimmed.substringBefore("://", "").lowercase()
            if (scheme !in setOf("http", "https", "ws", "wss")) return false
            val rawAuthority = trimmed.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            val rawHostPart = rawAuthority.substringAfterLast('@')
            if (rawHostPart.startsWith('[')) {
                val closing = rawHostPart.indexOf(']')
                if (closing < 0 || '%' in rawHostPart.substring(0, closing)) return false
            } else {
                val rawHost = rawHostPart.substringBefore(':').lowercase().trimEnd('.')
                if (rawHost.isEmpty()) return false
                val numericLabel = Regex("""^(?:0x[0-9a-f]+|\d+)$""")
                val rawLabels = rawHost.split('.')
                if (rawLabels.all { numericLabel.matches(it) }) {
                    if (rawLabels.size != 4) return false // decimal/hex/shorthand (2130706433, 0x7f000001, 127.1)
                    for (label in rawLabels) {
                        if (label != "0" && label.startsWith('0')) return false // rechaza octal (0177.0.0.1)
                    }
                }
            }
            val normalizedUrl = when (scheme) {
                "ws" -> "http://" + trimmed.substring(5)
                "wss" -> "https://" + trimmed.substring(6)
                else -> trimmed
            }
            val httpUrl = normalizedUrl.toHttpUrlOrNull() ?: return false
            val host = httpUrl.host.lowercase().trim('[', ']').trimEnd('.')
            if (host.isEmpty()) return false
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
                host.endsWith(".lan") || host.endsWith(".internal") || host.endsWith(".home.arpa")
            ) return false
            if (':' in host) {
                if ('%' in host) return false
                // Literales IPv6 se validan sin DNS vía InetAddress.getByName
                val addr = runCatching { java.net.InetAddress.getByName("[$host]") }.getOrNull() ?: return false
                return addr !is java.net.Inet4Address && isPublicAddress(addr)
            }
            val labels = host.split('.')
            val numericLabel = Regex("""^(?:0x[0-9a-f]+|\d+)$""")
            if (labels.all { numericLabel.matches(it) }) {
                if (labels.size != 4) return false
                val octets = ByteArray(4)
                for (i in 0 until 4) {
                    val value = labels[i].toIntOrNull() ?: return false
                    if (value !in 0..255) return false
                    octets[i] = value.toByte()
                }
                return !isPrivateOrSpecialV4(octets)
            }
            return true
        }

        /** La misma regla para una dirección ya resuelta: así tampoco se llega a la red local por DNS o redirección. */
        internal fun isPublicAddress(addr: java.net.InetAddress): Boolean {
            val bytes = addr.address
            if (bytes.size == 4) return !isPrivateOrSpecialV4(bytes)
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress || addr.isMulticastAddress
            ) return false
            if ((bytes[0].toInt() and 0xFE) == 0xFC) return false // ULA fc00::/7
            if ((0..11).all { bytes[it] == 0.toByte() }) return false
            val isNat64 = bytes[0] == 0x00.toByte() && bytes[1] == 0x64.toByte() &&
                bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() &&
                (4..11).all { bytes[it] == 0.toByte() }
            return !(isNat64 && isPrivateOrSpecialV4(bytes.copyOfRange(12, 16)))
        }

        private fun isPrivateOrSpecialV4(bytes: ByteArray): Boolean {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            return a == 0 || a == 10 || a == 127 || (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) || (a == 172 && b in 16..31) || (a == 192 && b == 168) || a >= 224
        }

        /** Ruta de la URL en minúsculas, sin esquema, dominio, parámetros ni fragmento. */
        private fun pathOf(url: String): String {
            val rest = url.substringBefore('#').substringBefore('?').substringAfter("://")
            val slash = rest.indexOf('/')
            return if (slash < 0) "/" else rest.substring(slash).lowercase()
        }
    }

    /** JavaScript bridge para comunicación JS → Kotlin */
    inner class AndroidBridge {
        @JavascriptInterface
        fun onVideoDetected(url: String, sourceFrame: String?) {
            if (!isPublicMediaUrl(url)) return  // S-2: ningún frame puede mandar a la TV algo de la red local
            Log.d(TAG, "JS Bridge detectó: $url (frame: $sourceFrame)")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, detected = true))
            onVideoDetected(VideoUrl(url = url, type = detectStreamType(url), sourceFrame = sourceFrame))
        }

        /** Respuesta que es un playlist HLS (por Content-Type o por contenido) aunque la URL no lo diga. */
        @JavascriptInterface
        fun onHlsDetected(url: String, sourceFrame: String?) {
            if (!isPublicMediaUrl(url)) return  // S-2: ningún frame puede mandar a la TV algo de la red local
            Log.d(TAG, "JS Bridge detectó HLS por contenido: $url (frame: $sourceFrame)")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, detected = true, note = "HLS por contenido"))
            onVideoDetected(VideoUrl(url = url, type = StreamType.HLS, sourceFrame = sourceFrame))
        }

        /** Respuesta HLS cuyo contenido trae #EXT-X-STREAM-INF (master real con variantes y/o audio aparte). */
        @JavascriptInterface
        fun onHlsMasterDetected(url: String, sourceFrame: String?) {
            if (!isPublicMediaUrl(url)) return  // S-2: ningún frame puede mandar a la TV algo de la red local
            Log.d(TAG, "JS Bridge detectó master HLS por contenido: $url (frame: $sourceFrame)")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, detected = true, note = "Master HLS por contenido"))
            onVideoDetected(VideoUrl(url = url, type = StreamType.HLS, sourceFrame = sourceFrame, isMasterPlaylist = true))
        }

        @JavascriptInterface
        fun onDashDetected(url: String, sourceFrame: String?) {
            if (!isPublicMediaUrl(url)) return  // S-2: ningún frame puede mandar a la TV algo de la red local
            Log.d(TAG, "JS Bridge detectó DASH (.mpd) por contenido: $url (frame: $sourceFrame)")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, detected = true, note = "DASH por contenido"))
            onVideoDetected(VideoUrl(url = url, type = StreamType.DASH, sourceFrame = sourceFrame))
        }

        /**
         * src de un <video>: es video aunque la URL no lo diga (p.ej. /p.php?v=… que redirige a un
         * MP4). Sin extensión se asume MP4; al castear se revisa el contenido por si es un HLS.
         */
        @JavascriptInterface
        fun onMediaSource(url: String, sourceFrame: String?) {
            if (!isPublicMediaUrl(url)) return  // S-2: ningún frame puede mandar a la TV algo de la red local
            Log.d(TAG, "JS Bridge detectó src de <video>: $url (frame: $sourceFrame)")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, detected = true, note = "src de <video>"))
            val type = detectStreamType(url).takeIf { it != StreamType.UNKNOWN } ?: StreamType.MP4
            onVideoDetected(VideoUrl(url = url, type = type, sourceFrame = sourceFrame))
        }

        /** Un <track> de subtítulos del player, con su idioma y nombre. */
        @JavascriptInterface
        fun onSubtitleSource(url: String, language: String?, label: String?) {
            if (!isPublicMediaUrl(url)) return  // S-2: ningún frame puede mandar a la TV algo de la red local
            Log.d(TAG, "JS Bridge detectó subtítulos: $url ($language, $label)")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, note = "subtítulos ${language.orEmpty()}"))
            onSubtitleDetected(SubtitleTrack(url, language?.ifBlank { null }, label?.ifBlank { null }))
        }

        /** Direcciones, una por renglón, que nombra un playlist HLS: ninguna es un video aparte. */
        @JavascriptInterface
        fun onPlaylistParts(urls: String, sourceFrame: String?) {
            val parts = urls.lineSequence().filter { it.isNotBlank() }.toSet()
            if (playlistParts.size + parts.size > MAX_PLAYLIST_PARTS) playlistParts.clear()
            playlistParts += parts
            this@VideoSnifferClient.onPlaylistParts.invoke(parts)
        }

        @JavascriptInterface
        fun onSubtitleDiscarded(url: String) {
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, note = "miniaturas de la barra, no son subtítulos"))
            this@VideoSnifferClient.onSubtitleDiscarded.invoke(url)
        }

        /**
         * Playlist HLS que la página armó en memoria (ver [InlinePlaylists]). Devuelve la dirección
         * con la que quedó guardado, o "" si no sirve; con [report] además se avisa como video.
         */
        @JavascriptInterface
        fun onInlinePlaylist(text: String, sourceFrame: String?, report: Boolean): String {
            val url = InlinePlaylists.register(text) ?: return ""
            if (report) {
                Log.d(TAG, "JS Bridge detectó un playlist armado en memoria (frame: $sourceFrame)")
                RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, detected = true, note = "HLS armado en memoria"))
                onVideoDetected(VideoUrl(url = url, type = StreamType.HLS, sourceFrame = sourceFrame))
            }
            return url
        }

        /** src de un <audio> (p.ej. música de fondo de un sitio, un .mp4): nunca es el video. */
        @JavascriptInterface
        fun onAudioSource(url: String, sourceFrame: String?) {
            Log.d(TAG, "JS Bridge detectó src de <audio>: $url (frame: $sourceFrame)")
            if (audioSources.size >= MAX_AUDIO_SOURCES) audioSources.clear()
            audioSources += url
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, note = "src de <audio>, no se castea"))
            onAudioOnly(url)
        }

        /**
         * WebSocket que trae MPEG-TS (players JSMpeg): no hay URL de video, el celular abre el
         * socket y le pasa los bytes al TV.
         */
        @JavascriptInterface
        fun onWebSocketStream(url: String, sourceFrame: String?) {
            if (!isPublicMediaUrl(url)) return  // S-2: ningún frame puede mandar a la TV algo de la red local
            Log.d(TAG, "JS Bridge detectó WebSocket con MPEG-TS: $url (frame: $sourceFrame)")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, detected = true, note = "WebSocket con MPEG-TS"))
            onVideoDetected(VideoUrl(url = url, type = StreamType.WEBSOCKET, sourceFrame = sourceFrame))
        }

        /** Si el celular quiere que la página le pase lo que recibe su WebSocket (ver [PageRelay]). */
        @JavascriptInterface
        fun isRelaying(url: String): Boolean = PageRelay.isWanted(url)

        @JavascriptInterface
        fun onWebSocketData(url: String, base64: String) {
            val bytes = try {
                Base64.getDecoder().decode(base64)
            } catch (e: IllegalArgumentException) {
                return
            }
            PageRelay.push(url, bytes)
        }

        @JavascriptInterface
        fun onUnsupportedPlayer(kind: String, url: String) {
            Log.d(TAG, "JS Bridge: player que no se puede mandar ($kind): $url")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, RequestLog.Source.SCRIPT, note = "$kind sin MPEG-TS, no se puede mandar"))
            onUnsupportedPlayer()
        }
    }

    /**
     * Registra video_sniffer.js para que corra antes que los scripts de cada documento,
     * incluidos los iframes cross-origin donde viven casi todos los players (evaluateJavascript
     * solo llega al frame principal y, en onPageStarted, a menudo al documento anterior).
     */
    fun installDocumentStartScripts(view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val script = loadAssetScript(view, SNIFFER_SCRIPT)
            if (script.isEmpty()) return
            try {
                WebViewCompat.addDocumentStartJavaScript(view, script, setOf("*"))
                snifferRunsAtDocumentStart = true
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo registrar el sniffer document-start: ${e.message}")
            }
        } else {
            Log.w(TAG, "DOCUMENT_START_SCRIPT no soportado: sniffer solo en el frame principal")
        }
    }

    // ── shouldInterceptRequest: el punto más importante ──────────────────────

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? = intercept(request, if (request.isForMainFrame) RequestLog.Source.PAGE else RequestLog.Source.FRAME)

    /**
     * Pedidos que hacen los service workers: no pasan por el WebViewClient, así que sin esto los
     * sitios que cargan el player o el stream desde un service worker esquivaban adblock y detección.
     */
    fun installServiceWorkerClient() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) return
        activeServiceWorkerOwner = this
        ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(delegatingServiceWorkerClient)
    }

    /** Libera la referencia global del Service Worker al desmontar el WebView. */
    fun uninstallServiceWorkerClient() {
        if (activeServiceWorkerOwner !== this) return
        activeServiceWorkerOwner = null
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) return
        runCatching {
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(noopServiceWorkerClient)
        }
    }

    /** AdBlock y detección pasiva de video, comunes a la página, sus iframes y los service workers. */
    private fun intercept(request: WebResourceRequest, source: RequestLog.Source): WebResourceResponse? {
        val url = request.url.toString()
        val host = request.url.host?.lowercase() ?: ""
        if (source == RequestLog.Source.PAGE) {
            currentPageHost = AppSettings.normalizeSiteHost(url)
        }

        // ── Capa 1: AdBlock ────────────────────────────────────────────────
        // Nunca bloquear players de video conocidos ni cuando está pausado en este sitio
        if (isAdBlockActiveForCurrentPage() && !isKnownPlayer(host) && AdBlockEngine.isBlocked(host)) {
            Log.v(TAG, "BLOQUEADO: $host")
            RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, source, blocked = true))
            // Una instancia por petición: el stream de una respuesta no se comparte entre hilos
            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }

        // ── Capa 2: Detección pasiva de video ──────────────────────────────
        val isAudio = url in audioSources
        val isPublic = isPublicMediaUrl(url)
        val isVideoRequest = request.method.equals("GET", ignoreCase = true) && !isAudio && url !in playlistParts && isVideoUrl(url) && isPublic
        RequestLog.add(RequestLog.Entry(System.currentTimeMillis(), url, source, detected = isVideoRequest, note = "audio de la página".takeIf { isAudio }))

        if (isVideoRequest) {
            val streamType = detectStreamType(url)
            Log.i(TAG, "VIDEO DETECTADO [${streamType.name}]: $url")

            val referer = request.requestHeaders.entries
                .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                ?.value
                ?.takeIf { it.startsWith("http", ignoreCase = true) }
            val videoUrl = VideoUrl(
                url = url,
                type = streamType,
                headers = request.requestHeaders,
                sourceFrame = if (source == RequestLog.Source.PAGE) null else (referer ?: "subframe")
            )
            onVideoDetected(videoUrl)
            // NO bloqueamos la petición — el player del sitio necesita cargar el video
        } else if (request.method.equals("GET", ignoreCase = true) && url !in playlistParts && isSubtitleUrl(url) && isPublic) {
            onSubtitleDetected(SubtitleTrack(url))
        }

        return null // null = permitir la petición normalmente
    }

    // ── Callbacks de ciclo de vida de la página ───────────────────────────────

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        currentPageHost = AppSettings.normalizeSiteHost(url)
        onPageStateChanged(PageState.Loading(url))

        // Sin document-start scripts, inyectar lo antes posible (best effort)
        if (!snifferRunsAtDocumentStart) injectScript(view, SNIFFER_SCRIPT)
    }

    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        if (url != null) currentPageHost = AppSettings.normalizeSiteHost(url)
        onPageStateChanged(PageState.Finished(url))

        // Sin document-start, re-inyectar: en onPageStarted pudo correr sobre el documento anterior
        if (!snifferRunsAtDocumentStart) injectScript(view, SNIFFER_SCRIPT)
        if (isAdBlockActiveForCurrentPage()) injectScript(view, AD_CLEANER_SCRIPT)
    }

    /** Cambios de historial (incluye pushState de SPAs): actualiza atrás/adelante y la URL. */
    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        if (url != null) currentPageHost = AppSettings.normalizeSiteHost(url)
        onPageStateChanged(PageState.HistoryUpdated(url, view.canGoBack(), view.canGoForward(), isReload))
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: android.webkit.WebResourceError
    ) {
        super.onReceivedError(view, request, error)
        if (request.isForMainFrame) {
            onPageStateChanged(PageState.Error(error.description.toString()))
        }
    }

    // ── Bloqueo de popups (complementado por WebChromeClient) ─────────────────

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        val host = request.url.host?.lowercase() ?: ""
        val scheme = request.url.scheme?.lowercase()

        // intent://, market://, etc. son el truco típico de los popunders para abrir apps/Play Store;
        // el WebView no los sabe abrir y mostraría ERR_UNKNOWN_URL_SCHEME.
        if (scheme != "http" && scheme != "https") {
            Log.d(TAG, "Esquema no web bloqueado: $url")
            return true
        }

        val adBlockActive = if (request.isForMainFrame) {
            AppSettings.adBlockEnabled.value && !AppSettings.isSiteAdBlockPaused(host)
        } else {
            isAdBlockActiveForCurrentPage()
        }

        // Bloquear redirecciones a dominios de ads que pasan como navegación
        if (adBlockActive && !isKnownPlayer(host) && AdBlockEngine.isBlocked(host)) {
            Log.d(TAG, "Redirección bloqueada: $url")
            return true // true = nosotros manejamos (bloqueamos), no el WebView
        }

        // Recién acá: una redirección bloqueada no cambia de página, y pisaba la pausa del bloqueo en ese sitio
        if (request.isForMainFrame) currentPageHost = AppSettings.normalizeSiteHost(url)
        return false // false = dejar que el WebView lo maneje normalmente
    }

    // ── Helpers privados ─────────────────────────────────────────────────────

    private fun isAdBlockActiveForCurrentPage(): Boolean =
        AppSettings.adBlockEnabled.value && !AppSettings.isSiteAdBlockPaused(currentPageHost)

    /** Players genéricos (JW Player) que nunca se bloquean: ningún sitio en particular. */
    private val playerDomains = setOf("jwplatform.com", "jwpcdn.com")

    private fun isKnownPlayer(host: String): Boolean =
        playerDomains.any { host == it || host.endsWith(".$it") }

    private fun injectScript(view: WebView, assetPath: String) {
        val script = loadAssetScript(view, assetPath)
        if (script.isNotEmpty()) {
            view.evaluateJavascript(script, null)
        }
    }

    private fun loadAssetScript(view: WebView, assetPath: String): String {
        scriptCache[assetPath]?.let { return it }
        return try {
            view.context.assets.open(assetPath).bufferedReader().readText()
                .also { scriptCache[assetPath] = it } // los fallos no se cachean: se reintenta
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo cargar $assetPath: ${e.message}")
            ""
        }
    }
}

/** Estado de carga de la página actual en el WebView */
sealed class PageState {
    data class Loading(val url: String?) : PageState()
    data class Finished(val url: String?) : PageState()
    data class HistoryUpdated(
        val url: String?,
        val canGoBack: Boolean,
        val canGoForward: Boolean,
        val isReload: Boolean = false
    ) : PageState()
    data class Error(val message: String) : PageState()
}
