package com.personal.castly.cast

import android.util.Log
import com.personal.castly.core.resolver.PageVideoResolver
import com.personal.castly.core.sniffer.SplitStreams
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.AudioOption
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.LocalMediaSource
import com.personal.castly.core.stream.MediaStreamServer
import com.personal.castly.core.stream.StreamChoice
import com.personal.castly.core.stream.StreamOptions
import com.personal.castly.core.stream.StreamStats
import com.personal.castly.core.stream.SubtitleOption
import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.toSubtitleOptions
import com.personal.castly.core.stream.TrackLanguage
import com.personal.castly.core.stream.UpstreamClient
import com.personal.castly.core.stream.readableLanguageLabel
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/** Acceso al backend de streaming y resolución de páginas; desacoplado para poder testear en JVM pura. */
internal interface StreamBackend {
    fun options(url: String, headers: Map<String, String>): StreamOptions
    fun prepareSplit(split: SplitStreams, headers: Map<String, String>, stats: StreamStats, conversion: Conversion): MediaStreamServer.Session
    fun prepareLocalFile(uri: String, stats: StreamStats): MediaStreamServer.Session
    fun prepareProgressive(url: String, headers: Map<String, String>, stats: StreamStats): MediaStreamServer.Session
    fun prepareWebSocket(url: String, headers: Map<String, String>, stats: StreamStats): MediaStreamServer.Session
    fun prepareHls(url: String, headers: Map<String, String>, stats: StreamStats, choice: StreamChoice): MediaStreamServer.Session
    fun prepareDash(url: String, headers: Map<String, String>, stats: StreamStats, choice: StreamChoice): MediaStreamServer.Session
    fun isHlsPlaylist(url: String, headers: Map<String, String>): Boolean
    fun isDashManifest(url: String, headers: Map<String, String>): Boolean
    /** El archivo (del teléfono o de la web) convertido; null si no hay nada que convertirle. */
    fun prepareConverted(
        url: String, headers: Map<String, String>, stats: StreamStats, conversion: Conversion, hasSubtitles: Boolean
    ): MediaStreamServer.Session? = null
    fun loadSubtitles(url: String, headers: Map<String, String>, cancelled: () -> Boolean): List<Subtitles.Cue>?
    /** false solo si el servidor contesta que no (4xx); sin conexión no se sabe y vale true. */
    fun isServed(url: String, headers: Map<String, String>): Boolean = true
    fun liveSubtitles(url: String, headers: Map<String, String>): Subtitles.LiveSource? = null
    fun resolveSite(pageUrl: String): PageVideoResolver.Site?
    suspend fun resolvePage(pageUrl: String): PageVideoResolver.Resolution
}

internal class DefaultStreamBackend(
    private val cookieProvider: () -> ((String) -> String?),
    private val localSubtitleReader: (String) -> List<Subtitles.Cue>? = { null },
    private val localFileOpener: (String) -> LocalMediaSource? = { null }
) : StreamBackend {
    override fun options(url: String, headers: Map<String, String>): StreamOptions =
        HlsStreamer(UpstreamClient(publicOnly = true, cookieProvider = cookieProvider())).options(url, headers)

    override fun prepareSplit(split: SplitStreams, headers: Map<String, String>, stats: StreamStats, conversion: Conversion): MediaStreamServer.Session =
        MediaStreamServer.prepareSplit(split, headers, stats, conversion)

    override fun prepareConverted(
        url: String, headers: Map<String, String>, stats: StreamStats, conversion: Conversion, hasSubtitles: Boolean
    ): MediaStreamServer.Session? =
        if (url.startsWith("http", ignoreCase = true)) {
            MediaStreamServer.prepareConvertedProgressive(url, headers, conversion, hasSubtitles, stats)
        } else {
            localFileOpener(url)?.let { MediaStreamServer.prepareConvertedLocal(url, it, conversion, hasSubtitles, stats) }
        }

    override fun prepareLocalFile(uri: String, stats: StreamStats): MediaStreamServer.Session {
        val source = localFileOpener(uri) ?: throw IOException("No se pudo abrir el archivo del teléfono")
        return MediaStreamServer.prepareLocalFile(uri, source, stats)
    }

    override fun prepareProgressive(url: String, headers: Map<String, String>, stats: StreamStats): MediaStreamServer.Session =
        MediaStreamServer.prepareProgressive(url, headers, stats)

    override fun prepareWebSocket(url: String, headers: Map<String, String>, stats: StreamStats): MediaStreamServer.Session =
        MediaStreamServer.prepareWebSocket(url, headers, stats)

    override fun prepareHls(url: String, headers: Map<String, String>, stats: StreamStats, choice: StreamChoice): MediaStreamServer.Session =
        MediaStreamServer.prepareHls(url, headers, stats, choice)

    override fun prepareDash(url: String, headers: Map<String, String>, stats: StreamStats, choice: StreamChoice): MediaStreamServer.Session =
        MediaStreamServer.prepareDash(url, headers, stats, choice)

    override fun isHlsPlaylist(url: String, headers: Map<String, String>): Boolean =
        MediaStreamServer.isHlsPlaylist(url, headers)

    override fun isDashManifest(url: String, headers: Map<String, String>): Boolean =
        MediaStreamServer.isDashManifest(url, headers)

    override fun loadSubtitles(url: String, headers: Map<String, String>, cancelled: () -> Boolean): List<Subtitles.Cue>? {
        if (cancelled()) return null
        if (url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)) return localSubtitleReader(url)
        return MediaStreamServer.loadSubtitles(url, headers, cancelled)
    }

    override fun isServed(url: String, headers: Map<String, String>): Boolean = try {
        UpstreamClient(publicOnly = true, cookieProvider = cookieProvider()).execute(url, headers, "bytes=0-0", timeoutMs = 8_000L).use { it.code !in GONE_CODES }
    } catch (e: IOException) {
        true
    }

    private companion object { val GONE_CODES = setOf(401, 403, 404, 410) }

    override fun liveSubtitles(url: String, headers: Map<String, String>): Subtitles.LiveSource =
        MediaStreamServer.liveSubtitles(url, headers)

    override fun resolveSite(pageUrl: String): PageVideoResolver.Site? =
        PageVideoResolver.siteOf(pageUrl)

    override suspend fun resolvePage(pageUrl: String): PageVideoResolver.Resolution =
        PageVideoResolver.resolve(pageUrl)
}

/**
 * Prepara el stream local para el TV: reconstruye headers del navegador (`User-Agent`, `Referer`,
 * `Origin`), sondea opciones de calidad/audio/subtítulos con caché, arma sesiones HLS/MP4/WebSocket/split,
 * descarga subtítulos en español y renueva enlaces de resolvers (YouTube/VK/Dailymotion/Vimeo).
 */
internal class CastStreamPreparer(
    private val backend: StreamBackend,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** Subtítulos sin idioma que ya se miraron por dentro: dirección -> idioma ("" = no se pudo saber). */
    private val guessedLanguages = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile
    private var cachedProbe: Triple<String, Long, StreamOptions>? = null

    /** Los últimos subtítulos bajados: cambiar el desfase o la calidad no los vuelve a pedir. */
    @Volatile
    private var cachedCues: Pair<String, List<Subtitles.Cue>>? = null

    private fun cuesFor(url: String, headers: Map<String, String>, cancelled: () -> Boolean): List<Subtitles.Cue>? =
        cachedCues?.takeIf { it.first == url }?.second
            ?: backend.loadSubtitles(url, headers, cancelled)?.also { cachedCues = url to it }

    /**
     * Headers para el CDN. Las URLs detectadas por JS no traen headers, así que reconstruimos
     * Referer/Origin desde la página y usamos el User-Agent del navegador (las cookies las agrega
     * [UpstreamClient] en cada petición).
     */
    fun upstreamHeaders(userAgent: String, video: VideoUrl): Map<String, String> {
        val headers = video.headers.toMutableMap()
        fun has(name: String) = headers.keys.any { it.equals(name, ignoreCase = true) }
        if (userAgent.isNotEmpty() && !has("User-Agent")) headers["User-Agent"] = userAgent
        val page = video.sourceFrame?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: video.pageUrl?.takeIf {
                (video.sourceFrame == null || video.sourceFrame == "subframe") &&
                    it.startsWith("http", ignoreCase = true)
            }
        if (page != null && !has("Referer")) headers["Referer"] = page
        if (page != null && !has("Origin")) {
            extractOrigin(page)?.let { headers["Origin"] = it }
        }
        return headers
    }

    /**
     * Qué se puede elegir para este video (calidades, audios, subtítulos). En un HLS hay que bajar el
     * master; en fuentes con split ya lo sabe el resolver. Llamar desde IO.
     */
    fun probeOptions(video: VideoUrl, userAgent: String): StreamOptions =
        optionsOf(identifySubtitles(video, upstreamHeaders(userAgent, video)), userAgent)

    /**
     * Muchas páginas dan el archivo de subtítulos sin decir el idioma ("/subs/8841.vtt"). Se baja el
     * texto y se reconoce por las palabras, para ofrecerlo con nombre y mandarlo solo si está en español.
     */
    private fun identifySubtitles(video: VideoUrl, headers: Map<String, String>, cancelled: () -> Boolean = { false }): VideoUrl {
        val unknown = video.subtitles.filter {
            it.preference == 0 && it.language == null && TrackLanguage.isGenericName(it.label) && isHttpUrl(it.url)
        }
        if (unknown.isEmpty()) return video
        for (track in unknown.filter { !guessedLanguages.containsKey(it.url) }.take(MAX_SUBTITLE_GUESSES)) {
            if (cancelled()) return video
            val language = try {
                backend.loadSubtitles(track.url, headers, cancelled)?.let(TrackLanguage::guess)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo reconocer el idioma de unos subtítulos: ${e.message}")
                continue // no se anota: la próxima vez puede andar
            }
            if (cancelled()) return video
            if (guessedLanguages.size > MAX_REMEMBERED_GUESSES) guessedLanguages.clear()
            guessedLanguages[track.url] = language.orEmpty()
        }
        return video.copy(
            subtitles = video.subtitles.map { s ->
                val language = guessedLanguages[s.url]?.takeIf { it.isNotEmpty() && s in unknown }
                if (language != null) s.copy(language = language) else s
            }
        )
    }

    private fun optionsOf(video: VideoUrl, userAgent: String): StreamOptions {
        val spanishSubs = video.subtitles.any { it.preference >= 2 && it.autoSelect }
        val pageSubs = pageSubtitleOptions(video)
        if (isLocalMediaUri(video.url)) return StreamOptions(hasSpanishSubtitles = spanishSubs, subtitles = pageSubs)
        video.split?.let { split ->
            return StreamOptions(
                heights = split.videoOptions.mapNotNull { it.height }.distinct().sortedDescending(),
                audios = split.audioOptions.filter { it.key != null }
                    .map { AudioOption(it.key!!, it.label ?: it.key) }
                    .takeIf { it.size > 1 }.orEmpty(),
                hasSpanishSubtitles = spanishSubs,
                subtitles = pageSubs
            )
        }
        val looksAdaptive = video.type == StreamType.HLS || video.type == StreamType.DASH ||
            video.url.contains(".m3u8", ignoreCase = true) || video.url.contains(".mpd", ignoreCase = true)
        if (!looksAdaptive) return StreamOptions(hasSpanishSubtitles = spanishSubs, subtitles = pageSubs)
        val cached = cachedProbe?.takeIf {
            it.first == video.url && clock() - it.second < PROBE_CACHE_MS
        }?.third
        if (cached != null) {
            return cached.copy(
                hasSpanishSubtitles = cached.hasSpanishSubtitles || spanishSubs,
                subtitles = (pageSubs + cached.subtitles).distinctBy { it.url }
            )
        }
        return try {
            val options = backend.options(video.url, upstreamHeaders(userAgent, video))
            cachedProbe = Triple(video.url, clock(), options)
            options.copy(
                hasSpanishSubtitles = options.hasSpanishSubtitles || spanishSubs,
                subtitles = (pageSubs + options.subtitles).distinctBy { it.url }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudieron ver las opciones del video: ${e.message}")
            StreamOptions(hasSpanishSubtitles = spanishSubs, subtitles = pageSubs)
        }
    }

    /**
     * Como [probeOptions], pero si el video viene de historial o cola sin pistas [SplitStreams]
     * y pertenece a un sitio con resolver (p. ej. Vimeo), refresca la página para mostrar
     * calidades, audios y subtítulos antes de elegir TV.
     */
    suspend fun probeOptionsForSheet(video: VideoUrl, userAgent: String): StreamOptions {
        val direct = probeOptions(video, userAgent)
        if (video.split != null || direct.heights.size > 1 || direct.audios.size > 1) return direct
        val page = video.pageUrl?.takeIf { backend.resolveSite(it) != null } ?: return direct
        val resolved = when (val res = backend.resolvePage(page)) {
            is PageVideoResolver.Resolution.Found -> res.video.copy(
                title = video.title ?: res.video.title,
                subtitles = (video.subtitles + res.video.subtitles).distinctBy { it.url }
            )
            is PageVideoResolver.Resolution.Failed -> return direct
        }
        val probed = probeOptions(resolved, userAgent)
        return probed.copy(
            hasSpanishSubtitles = probed.hasSpanishSubtitles || direct.hasSpanishSubtitles,
            subtitles = (direct.subtitles + probed.subtitles).distinctBy { it.url }
        )
    }

    private fun pageSubtitleOptions(video: VideoUrl): List<SubtitleOption> =
        video.subtitles
            .filter { isHttpUrl(it.url) }
            .sortedByDescending { it.preference }
            .distinctBy { it.url }
            .let { subs ->
                val labels = TrackLanguage.uniqueLabels(subs.map { subtitleLabel(it) to null })
                subs.mapIndexed { i, sub -> SubtitleOption(key = sub.url, label = labels[i], url = sub.url, language = sub.language) }
            }

    private fun subtitleLabel(sub: SubtitleTrack): String {
        val fallbackName = sub.url.substringBefore('?').substringBefore('#')
            .substringAfterLast('/').takeIf { it.isNotBlank() && it.length <= 32 }
        return sub.label?.takeIf { !TrackLanguage.isGenericName(it) }
            ?: readableLanguageLabel(sub.language)
            ?: fallbackName
            ?: "Subtítulos"
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun isLocalMediaUri(url: String): Boolean =
        url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)

    /**
     * Arma el stream local con la calidad y el audio elegidos. Devuelve también la calidad que
     * quedó (para mostrarla y para saber a cuál bajar si la tele se traba).
     */
    fun prepareStream(
        video: VideoUrl,
        headers: Map<String, String>,
        choice: StreamChoice,
        autoCapHeight: Int?,
        report: CastReport
    ): Pair<MediaStreamServer.Session, Int?> {
        val maxHeight = listOfNotNull(choice.maxHeight, autoCapHeight).minOrNull()
        val effective = choice.copy(maxHeight = maxHeight)
        video.split?.let { split ->
            val chosen = split.choose(maxHeight, choice.audioKey)
            return try {
                backend.prepareSplit(chosen, headers, report.stats, choice.conversion) to chosen.video.height
            } catch (e: Exception) {
                // Si no se puede armar la alta calidad, cae a HLS con audio o al MP4 de 360p (no a video mudo)
                Log.w(TAG, "No se pudo armar video + audio separados (${e.message}): se intenta fallback con audio")
                report.step("Video y audio separados no se pudieron preparar (${e.message}): se intenta fallback con audio")
                if (video.type == StreamType.HLS || video.url.contains(".m3u8", ignoreCase = true)) {
                    // Mismo idioma que iba a sonar: el HLS solo, por defecto, elegiría el doblaje al español
                    val sameAudio = effective.copy(audioKey = choice.audioKey ?: chosen.audio?.key)
                    val hlsSession = backend.prepareHls(video.url, headers, report.stats, sameAudio)
                    return hlsSession to hlsSession.hls?.variant?.height
                }
                backend.prepareProgressive(video.url, headers, report.stats) to null
            }
        }
        if (video.type == StreamType.WEBSOCKET) return backend.prepareWebSocket(video.url, headers, report.stats) to null
        if (isLocalMediaUri(video.url)) {
            return (convertedOrNull(video, headers, choice, report) ?: backend.prepareLocalFile(video.url, report.stats)) to null
        }
        if (video.type == StreamType.DASH || video.url.contains(".mpd", ignoreCase = true)) {
            val session = backend.prepareDash(video.url, headers, report.stats, effective)
            return session to session.hls?.variant?.height
        }
        val isHls = when {
            video.type == StreamType.HLS || video.url.contains(".m3u8", ignoreCase = true) -> true
            video.url.contains(".mp4", ignoreCase = true) -> false
            // Sin extensión (p.ej. el src de un <video> que pasa por un PHP): mirar qué devuelve
            else -> backend.isHlsPlaylist(video.url, headers)
        }
        if (!isHls) {
            val noMp4Ext = !video.url.contains(".mp4", ignoreCase = true) && video.type != StreamType.HLS
            if (noMp4Ext && backend.isDashManifest(video.url, headers)) {
                val session = backend.prepareDash(video.url, headers, report.stats, effective)
                return session to session.hls?.variant?.height
            }
            return (convertedOrNull(video, headers, choice, report) ?: backend.prepareProgressive(video.url, headers, report.stats)) to null
        }
        val session = backend.prepareHls(video.url, headers, report.stats, effective)
        return session to session.hls?.variant?.height
    }

    /** Si para esta TV hay que convertir el archivo. Un problema acá no corta el envío: va como vino. */
    private fun convertedOrNull(video: VideoUrl, headers: Map<String, String>, choice: StreamChoice, report: CastReport): MediaStreamServer.Session? {
        if (!choice.conversion.isActive) return null
        val mayHaveSubtitles = choice.subtitles != false && (choice.subtitleUrl != null || video.subtitles.isNotEmpty())
        return try {
            backend.prepareConverted(video.url, headers, report.stats, choice.conversion, mayHaveSubtitles)
                ?.also { report.step("El celular convierte el archivo (${it.convertible?.description})") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se puede convertir: ${e.message}")
            report.step("No se pudo convertir (${e.message}): se manda como viene")
            null
        }
    }

    /**
     * Subtítulos en español para el TV: los que dio la página o el resolver, o los del master HLS si
     * el audio no está ya en español. null si no hay o están apagados en Ajustes.
     */
    fun loadSubtitles(
        video: VideoUrl,
        stream: MediaStreamServer.Session,
        headers: Map<String, String>,
        choice: StreamChoice,
        subtitlesEnabledDefault: Boolean,
        cancelled: () -> Boolean = { false }
    ): Subtitles.Track? {
        if (cancelled() || choice.subtitles == false) return null
        val shift = choice.subtitleOffsetMs.coerceIn(Subtitles.MIN_OFFSET_MS, Subtitles.MAX_OFFSET_MS)
        val explicitUrl = choice.subtitleUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (stream.hls?.playlist?.isLive == true) return liveSubtitles(stream, headers, choice, subtitlesEnabledDefault, shift)
        if (explicitUrl != null) {
            val cues = try {
                cuesFor(explicitUrl, headers, cancelled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No se pudieron cargar los subtítulos elegidos: ${e.message}")
                null
            } ?: return null
            val language = video.subtitles.firstOrNull { it.url == explicitUrl }?.let { it.language ?: it.label }
                ?: stream.hls?.subtitles?.firstOrNull { it.url == explicitUrl }?.let { it.language ?: it.name }
                ?: choice.subtitleLabel
            return Subtitles.Track(cues, explicitUrl, language, shiftMs = shift)
        }
        if (!(choice.subtitles ?: subtitlesEnabledDefault)) return null
        val hls = stream.hls
        // La pista de siempre en esta serie: el archivo cambia en cada capítulo, el nombre no
        val remembered = choice.subtitleLabel?.takeIf { choice.subtitles == true }?.let { label ->
            (pageSubtitleOptions(video) + hls?.subtitles.orEmpty().toSubtitleOptions()).firstOrNull { it.label == label }
        }
        if (remembered != null) {
            return loadSubtitles(video, stream, headers, choice.copy(subtitleUrl = remembered.url), subtitlesEnabledDefault, cancelled)
        }
        val wantsAny = choice.subtitles == true || hls?.variant?.audioSpanish != true
        val hasSpanish = video.subtitles.any { it.preference >= 2 } || hls?.subtitles.orEmpty().any { it.preference >= 2 }
        val pageSubtitles = (if (wantsAny && !hasSpanish) identifySubtitles(video, headers, cancelled) else video).subtitles
        val candidates = buildList {
            pageSubtitles.filter { it.preference >= 2 && isHttpUrl(it.url) && (it.autoSelect || choice.subtitles == true) }
                .forEach { add(Triple(it.preference, it.url, it.language ?: it.label)) }
            if (wantsAny) {
                hls?.subtitles?.forEach { rendition ->
                    val url = rendition.url
                    if (rendition.preference >= 2 && url != null && isHttpUrl(url)) {
                        add(Triple(rendition.preference, url, rendition.language ?: rendition.name))
                    }
                }
            }
        }.sortedByDescending { it.first }
        for ((_, url, language) in candidates.take(MAX_SUBTITLE_TRIES)) {
            if (cancelled()) return null
            val cues = try {
                cuesFor(url, headers, cancelled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No se pudieron bajar los subtítulos: ${e.message}")
                null
            }
            if (cues != null) return Subtitles.Track(cues, url, language, shiftMs = shift)
        }
        return null
    }

    /**
     * false si el enlace guardado ya no sirve (venció o lo borraron). Solo hace falta en archivos: un
     * HLS o DASH vencido falla al prepararlo, pero un MP4 recién fallaría en el TV.
     */
    fun stillServed(video: VideoUrl, userAgent: String): Boolean {
        if (video.type != StreamType.MP4 || video.split != null || !isHttpUrl(video.url)) return true
        return backend.isServed(video.url, upstreamHeaders(userAgent, video))
    }

    /** En vivo solo los puede mostrar el celular, dibujados: una TV baja el archivo una sola vez, al empezar. */
    private fun liveSubtitles(
        stream: MediaStreamServer.Session, headers: Map<String, String>, choice: StreamChoice, enabledDefault: Boolean, shift: Long
    ): Subtitles.Track? {
        if (!stream.burnsSubtitles) return null
        val all = stream.hls?.subtitles.orEmpty().filter { it.url != null && isHttpUrl(it.url) }
        val wanted = all.firstOrNull { it.url == choice.subtitleUrl }
            ?: all.toSubtitleOptions().firstOrNull { it.label == choice.subtitleLabel }?.let { o -> all.firstOrNull { it.url == o.url } }
            ?: all.filter { it.preference >= 2 }.maxByOrNull { it.preference }?.takeIf {
                choice.subtitles ?: (enabledDefault && stream.hls?.variant?.audioSpanish != true)
            }
            ?: return null
        val url = wanted.url!!
        return backend.liveSubtitles(url, headers)?.let { Subtitles.Track(emptyList(), url, wanted.language ?: wanted.name, shift, it) }
    }

    /** De YouTube/VK/Dailymotion/Vimeo saca el stream de nuevo (el guardado vence); del resto, el mismo. */
    suspend fun fresh(video: VideoUrl, onError: (String) -> Unit): VideoUrl? {
        val page = video.pageUrl
        if (page == null || backend.resolveSite(page) == null) return video
        return when (val resolution = backend.resolvePage(page)) {
            is PageVideoResolver.Resolution.Found -> resolution.video.copy(title = video.title ?: resolution.video.title)
            is PageVideoResolver.Resolution.Failed -> {
                onError(resolution.message)
                null
            }
        }
    }

    companion object {
        private const val TAG = "CastStreamPreparer"
        internal const val PROBE_CACHE_MS = 60_000L
        private const val MAX_SUBTITLE_TRIES = 2
        private const val MAX_SUBTITLE_GUESSES = 3
        private const val MAX_REMEMBERED_GUESSES = 200
        private val ORIGIN_FALLBACK_REGEX = Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE)

        internal fun extractOrigin(url: String): String? {
            val parsed = try {
                val uri = URI(url)
                val scheme = uri.scheme
                val host = uri.host
                if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
                    val port = uri.port
                    "$scheme://$host" + if (port > 0) ":$port" else ""
                } else {
                    null
                }
            } catch (_: URISyntaxException) {
                null
            }
            return parsed ?: ORIGIN_FALLBACK_REGEX.find(url)?.groupValues?.get(1)
        }
    }
}
