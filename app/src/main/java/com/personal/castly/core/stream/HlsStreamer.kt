package com.personal.castly.core.stream

import android.util.Log
import com.personal.castly.core.sniffer.SplitStreams
import com.personal.castly.core.stream.convert.AndroidConverters
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.convert.ConversionException
import com.personal.castly.core.stream.convert.ConvertMode
import com.personal.castly.core.stream.convert.ConverterFactory
import com.personal.castly.core.stream.convert.ConvertibleFile
import com.personal.castly.core.stream.convert.CueFinder
import com.personal.castly.core.stream.convert.SampleConverter
import com.personal.castly.core.stream.remux.AudioFeed
import com.personal.castly.core.stream.remux.Fmp4Demuxer
import com.personal.castly.core.stream.remux.Remuxer
import com.personal.castly.core.stream.remux.Sidx
import com.personal.castly.core.stream.remux.UnsupportedMediaException
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Convierte un HLS en un unico stream continuo, como hace Web Video Cast con los TVs
 * DLNA que no soportan HLS (el Philips rechaza application/vnd.apple.mpegurl con error 714).
 *
 * - Segmentos MPEG-TS: se concatenan (desencriptando AES-128 si hace falta) -> video/mpeg.
 * - Segmentos fMP4/CMAF (EXT-X-MAP): se pasan a MPEG-TS ([Remuxer]). Solo si el códec no entra en
 *   un TS se mandan como MP4 fragmentado (init + fragmentos).
 * - Audio en otro playlist (EXT-X-MEDIA TYPE=AUDIO) o video de YouTube en alta calidad: el audio
 *   se baja aparte y se intercala con el video en el mismo TS.
 *
 * Los CDNs de los sitios de streaming se traban seguido. Para que el TV no corte:
 * - se bajan varios segmentos a la vez, así uno lento no frena a los demás;
 * - cada descarga tiene un tope de tiempo y, si se agota, se reintenta o se saltea;
 * - mientras se espera, se mandan paquetes TS nulos para que el TV no corte por inactividad
 *   (Kodi corta a los ~20 s sin datos);
 * - si el TV igual se reconecta pidiendo un Range, se retoma desde ese byte ([ResumeIndex]).
 *
 * Y para que arranque: el Philips corta y reintenta si en ~2 s no recibió suficiente video, y un
 * CDN lento tarda más que eso en entregar el primer segmento. Los primeros segmentos se empiezan a
 * bajar antes de avisarle al TV ([warmUp]) y quedan en un [SegmentCache] que comparten todas las
 * conexiones del stream, así cada reintento recibe al instante lo que ya se descargó.
 */
class HlsStreamer internal constructor(private val upstream: UpstreamClient, private val converters: ConverterFactory) {

    constructor(upstream: UpstreamClient) : this(upstream, AndroidConverters)

    data class Prepared(
        val mediaPlaylistUrl: String,
        val playlist: HlsMediaPlaylist,
        val variant: HlsVariant?,
        /** Audio aparte (otro playlist, o la pista de audio de YouTube): se mezcla con el video. */
        val audio: AudioTrack? = null,
        /** Cada segmento se rearma en un TS propio (fMP4 o audio aparte). */
        val remux: Boolean = audio != null,
        /** El audio venía aparte y no se pudo preparar: el TV lo va a recibir sin sonido. */
        val audioMissing: Boolean = false,
        /** Subtítulos que ofrece el master (EXT-X-MEDIA TYPE=SUBTITLES) para esta variante. */
        val subtitles: List<HlsRendition> = emptyList(),
        /** Init del video fMP4, ya bajado al preparar. */
        val videoInit: ByteArray? = null,
        /** Recarga personalizada para vivos no HLS (p.ej. MPEG-DASH `dynamic`). */
        val reloadPlaylist: (() -> HlsMediaPlaylist?)? = null,
        /** Qué convierte el celular mientras lo manda. */
        val conversion: Conversion = Conversion.NONE,
        /** Modo baja latencia para vivos: arranca en el borde más nuevo, recarga más rápido y salta atrasos. */
        val lowLatency: Boolean = false
    ) {
        /** Lo que recibe el TV es MPEG-TS (si no, MP4 fragmentado). */
        val outputsTs: Boolean get() = remux || !playlist.isFragmentedMp4
    }

    /** Playlist del audio que viene aparte, con su init si es fMP4. */
    class AudioTrack(
        val playlistUrl: String,
        val playlist: HlsMediaPlaylist,
        val init: ByteArray?,
        val reloadPlaylist: (() -> HlsMediaPlaylist?)? = null
    )

    /** Un segmento ya procesado, listo para el TV. */
    private class Chunk(val sequence: Long, val bytes: ByteArray)

    /**
     * Dónde empieza cada segmento dentro del stream enviado (en bytes), para retomar un VOD
     * cuando el TV se reconecta con "Range: bytes=N-". Uno por stream (se comparte entre las
     * conexiones del mismo stream).
     */
    class ResumeIndex {
        private class Entry(val sequence: Long, val size: Int)
        private val starts = ConcurrentSkipListMap<Long, Entry>()

        internal fun record(position: Long, sequence: Long, size: Int) {
            starts[position] = Entry(sequence, size)
        }

        /** Segmento desde el que regenerar para llegar a [byte] y cuántos bytes descartar de él. */
        internal fun locate(byte: Long): Pair<Long, Long>? {
            if (byte < 0L) return null
            val (start, entry) = starts.floorEntry(byte)?.let { it.key to it.value } ?: return null
            val entryEnd = start + entry.size
            // Cayó entre segmentos (en paquetes nulos de espera cortos): sigue con el próximo; lejos no es válido
            return when {
                byte < entryEnd -> entry.sequence to (byte - start)
                byte - entryEnd <= MAX_RESUME_GAP -> entry.sequence + 1 to 0L
                else -> null
            }
        }
    }

    /**
     * Los últimos segmentos descargados (sin procesar), compartidos entre las conexiones de un
     * stream. Si un segmento se está bajando, quien lo pide espera esa descarga en vez de empezar otra.
     */
    class SegmentCache(
        private val capacity: Int = SEGMENT_CACHE_SIZE + AUDIO_CACHE_SIZE,
        private val maxBytes: Long = SEGMENT_CACHE_MAX_BYTES
    ) {
        private val entries = LinkedHashMap<String, CompletableFuture<ByteArray?>>()
        private val sizes = HashMap<String, Int>()
        private var totalBytes = 0L

        fun clear() {
            synchronized(entries) {
                entries.clear()
                sizes.clear()
                totalBytes = 0L
            }
        }

        internal fun cachedBytes(): Long = synchronized(entries) { totalBytes }

        internal fun cachedCount(): Int = synchronized(entries) { entries.size }

        internal fun load(key: String, loader: () -> ByteArray?): ByteArray? {
            repeat(2) {
                var owner = false
                val future = synchronized(entries) {
                    entries[key] ?: CompletableFuture<ByteArray?>().also {
                        owner = true
                        entries[key] = it
                        evictLocked(keepKey = key)
                    }
                }
                if (owner) {
                    val result = try {
                        loader()
                    } catch (e: Throwable) {
                        future.completeExceptionally(e)
                        forget(key, future)
                        throw e
                    }
                    future.complete(result)
                    if (result == null) {
                        forget(key, future)
                    } else {
                        synchronized(entries) {
                            if (entries[key] === future) {
                                val prev = sizes.put(key, result.size) ?: 0
                                totalBytes += result.size - prev
                                evictLocked(keepKey = key)
                            }
                        }
                    }
                    return result
                }
                val result = try { future.get() } catch (e: ExecutionException) { null }
                if (result != null) return result
                // La bajaba una conexión que se cortó (o falló): se intenta de nuevo
            }
            return loader()
        }

        private fun forget(key: String, future: CompletableFuture<ByteArray?>) {
            synchronized(entries) {
                if (entries.remove(key, future)) {
                    totalBytes = (totalBytes - (sizes.remove(key) ?: 0)).coerceAtLeast(0L)
                }
            }
        }

        private fun evictLocked(keepKey: String) {
            while (entries.size > capacity || (totalBytes > maxBytes && entries.size > 1)) {
                val victim = entries.keys.firstOrNull { it != keepKey } ?: break
                entries.remove(victim)
                totalBytes = (totalBytes - (sizes.remove(victim) ?: 0)).coerceAtLeast(0L)
            }
        }
    }

    /**
     * Empieza a bajar los primeros segmentos que va a pedir el TV, mientras se le avisa que hay
     * video. Sin esto el Philips llega a cortar antes de que el CDN entregue el primero.
     */
    fun warmUp(
        prepared: Prepared,
        headers: Map<String, String>,
        cache: SegmentCache,
        startSec: Double = 0.0,
        stats: StreamStats? = null,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        liveBehindSec: Double = 0.0
    ): () -> Unit {
        val playlist = prepared.playlist
        val lowLatency = prepared.lowLatency && playlist.isLive && liveBehindSec <= 0.0
        val first = startSequence(playlist, startSec, null, liveBehindSec, prepared.lowLatency)
        val videoWarmupCount = if (lowLatency) 1 else PARALLEL_DOWNLOADS
        val segments = playlist.segments.filter { it.sequence >= first }.take(videoWarmupCount)
        if (segments.isEmpty()) return { cancelled.set(true) }
        val audio = prepared.audio
        val audioSegments = audio?.let { a ->
            val before = timeBefore(playlist, first)
            val start = AudioFeed.startSequence(a.playlist, before, playlist.totalDurationSec - before, lowLatency)
            val audioWarmupCount = if (lowLatency) 1 else AUDIO_PARALLEL
            a.playlist.segments.filter { it.sequence >= start }.take(audioWarmupCount)
        }.orEmpty()
        val jobs = segments.map { it to playlist } + audioSegments.map { it to audio!!.playlist }
        val pool = Executors.newFixedThreadPool(jobs.size) { task -> Thread(task, "hls-warmup").apply { isDaemon = true } }
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        val attempts = if (playlist.isLive) LIVE_SEGMENT_ATTEMPTS else VOD_SEGMENT_ATTEMPTS
        jobs.forEach { (segment, owner) ->
            val hasMaps = owner.segments.any { it.initMap != null }
            val segIsFmp4 = segment.initMap != null || (owner.isFragmentedMp4 && !hasMaps)
            pool.execute {
                if (cancelled.get()) return@execute
                try {
                    cache.load(cacheKey(segment)) {
                        fetchSegment(segment, headers, keyCache, segIsFmp4, segmentTimeoutMs(owner), attempts, cancelled, stats)
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: Exception) {
                    if (!cancelled.get()) Log.w(TAG, "Precarga del segmento ${segment.sequence} falló: ${e.message}")
                }
            }
        }
        pool.shutdown()
        return {
            cancelled.set(true)
            pool.shutdownNow()
        }
    }

    /**
     * Resuelve master -> variante -> media playlist. Valida acceso antes de avisar al TV.
     * Los vivos se recargan desde [Prepared.mediaPlaylistUrl], la URL original: si redirige a una
     * con token, la redirección de cada recarga trae el token nuevo.
     */
    fun prepare(
        sourceUrl: String, headers: Map<String, String>, choice: StreamChoice = StreamChoice(), lowLatency: Boolean = false
    ): Prepared = prepareMedia(sourceUrl, headers, choice).copy(lowLatency = lowLatency)

    private fun prepareMedia(sourceUrl: String, headers: Map<String, String>, choice: StreamChoice): Prepared {
        val first = upstream.fetchText(sourceUrl, headers)
        if (DashManifest.looksLikeDash(first.body)) {
            return prepareDashFromText(sourceUrl, first.body, first.finalUrl, headers, choice)
        }
        if (!first.body.trimStart().startsWith("#EXTM3U")) throw IOException("La URL no devolvio un playlist HLS")
        if (!HlsPlaylist.isMaster(first.body)) {
            return withRemux(Prepared(sourceUrl, checkSupported(HlsPlaylist.parseMedia(first.body, first.finalUrl)), null), headers, choice.conversion)
        }
        val variant = HlsPlaylist.pickVariant(
            HlsPlaylist.parseMaster(first.body, first.finalUrl, choice.audioKey),
            choice.maxHeight ?: StreamOptions.DEFAULT_MAX_HEIGHT
        )
            ?: throw IOException("Master playlist sin variantes")
        Log.i(TAG, "Variante elegida: ${variant.height}p ${variant.bandwidth}bps ${variant.url}")
        val media = upstream.fetchText(variant.url, headers)
        val playlist = checkSupported(HlsPlaylist.parseMedia(media.body, media.finalUrl))
        val subtitles = HlsPlaylist.parseRenditions(first.body, first.finalUrl)
            .filter { it.type == "SUBTITLES" && it.url != null && (variant.subtitleGroup == null || it.groupId == variant.subtitleGroup) }
        val audio = variant.audioUrl?.let { url ->
            try {
                loadAudio(url, headers, choice.conversion)
            } catch (e: IOException) {
                if (isDrm(e)) throw e
                Log.w(TAG, "No se pudo preparar el audio aparte: ${e.message}")
                null
            }
        }
        return withRemux(
            Prepared(variant.url, playlist, variant, audio, audioMissing = variant.audioUrl != null && audio == null, subtitles = subtitles),
            headers, choice.conversion
        )
    }

    /** Recarga el media playlist (video o audio aparte) para servirlo directo como `.m3u8` nativo. */
    internal fun reloadPlaylistForProxy(
        prepared: Prepared,
        headers: Map<String, String>,
        audio: Boolean
    ): HlsMediaPlaylist? = try {
        if (audio) {
            val track = prepared.audio ?: return null
            track.reloadPlaylist?.invoke()
                ?: upstream.fetchText(track.playlistUrl, headers).let { resp ->
                    if (resp.body.trimStart().startsWith("#EXTM3U")) {
                        HlsPlaylist.parseMedia(resp.body, resp.finalUrl)
                    } else {
                        null
                    }
                }
        } else {
            prepared.reloadPlaylist?.invoke()
                ?: upstream.fetchText(prepared.mediaPlaylistUrl, headers).let { resp ->
                    if (resp.body.trimStart().startsWith("#EXTM3U")) {
                        HlsPlaylist.parseMedia(resp.body, resp.finalUrl)
                    } else {
                        null
                    }
                }
        }
    } catch (e: IOException) {
        Log.w(TAG, "Recarga de playlist para proxy web falló: ${e.message}")
        null
    }

    /** Descarga (y desencripta AES-128 si aplica) un segmento HLS reutilizando el [SegmentCache]. */
    internal fun fetchSegmentForProxy(
        segment: HlsSegment,
        owner: HlsMediaPlaylist,
        headers: Map<String, String>,
        keyCache: ConcurrentHashMap<String, ByteArray>,
        cache: SegmentCache,
        cancelled: AtomicBoolean,
        stats: StreamStats?
    ): ByteArray? {
        val hasMaps = owner.segments.any { it.initMap != null }
        val segIsFmp4 = segment.initMap != null || (owner.isFragmentedMp4 && !hasMaps)
        val attempts = if (owner.isLive) LIVE_SEGMENT_ATTEMPTS else VOD_SEGMENT_ATTEMPTS
        return cache.load(cacheKey(segment)) {
            fetchSegment(segment, headers, keyCache, segIsFmp4, segmentTimeoutMs(owner), attempts, cancelled, stats)
        }
    }

    /** Descarga un segmento de inicialización fMP4 (`EXT-X-MAP`) cacheándolo en la sesión. */
    internal fun fetchInitForProxy(
        initMap: HlsInitMap,
        headers: Map<String, String>,
        cache: SegmentCache
    ): ByteArray {
        val key = "init:${initMap.url}:${initMap.byteRange?.first}:${initMap.byteRange?.last}"
        return cache.load(key) {
            upstream.fetchBytes(initMap.url, headers, initMap.byteRange, SEGMENT_TIMEOUT_MAX_MS)
        } ?: throw IOException("No se pudo descargar el init fMP4")
    }

    /** Prepara un manifiesto MPEG-DASH (.mpd) sin DRM, con soporte multi-audio, multi-calidad y subtítulos. */
    fun prepareDash(
        sourceUrl: String, headers: Map<String, String>, choice: StreamChoice = StreamChoice(), lowLatency: Boolean = false
    ): Prepared {
        val first = upstream.fetchText(sourceUrl, headers)
        if (!DashManifest.looksLikeDash(first.body)) {
            throw IOException("La URL no devolvió un manifiesto DASH (.mpd)")
        }
        return prepareDashFromText(sourceUrl, first.body, first.finalUrl, headers, choice).copy(lowLatency = lowLatency)
    }

    private fun prepareDashFromText(
        sourceUrl: String,
        xml: String,
        finalUrl: String,
        headers: Map<String, String>,
        choice: StreamChoice
    ): Prepared {
        val parsed = DashManifest.parse(xml, finalUrl)
        val fetchIndex: (String, LongRange) -> ByteArray = { url, range ->
            upstream.fetchBytes(url, headers, range, SEGMENT_TIMEOUT_MAX_MS)
        }
        val selected = DashManifest.selectAndBuild(parsed, choice, fetchIndex = fetchIndex)
        Log.i(
            TAG,
            "Variante DASH elegida: ${selected.variant.height}p ${selected.variant.bandwidth}bps (${selected.videoPlaylist.segments.size} segs)"
        )
        val reloadDash: (Boolean) -> HlsMediaPlaylist? = { wantAudio ->
            val fresh = upstream.fetchText(sourceUrl, headers)
            if (!DashManifest.looksLikeDash(fresh.body)) null
            else {
                val reparsed = DashManifest.parse(fresh.body, fresh.finalUrl)
                val rebuilt = DashManifest.selectAndBuild(reparsed, choice, fetchIndex = fetchIndex)
                if (wantAudio) rebuilt.audioPlaylist else rebuilt.videoPlaylist
            }
        }
        val videoReload = if (parsed.isLive) ({ reloadDash(false) }) else null
        val audioReload = if (parsed.isLive) ({ reloadDash(true) }) else null
        val audio = selected.audioPlaylist?.let { audioPlaylist ->
            try {
                val audioInit = fetchInit(audioPlaylist, headers)
                audioInit?.let { Fmp4Demuxer(it, choice.conversion.mode != ConvertMode.NONE) }
                Log.i(TAG, "Audio DASH aparte: ${audioPlaylist.segments.size} segmentos${if (audioInit != null) " fMP4" else ""}")
                AudioTrack(selected.audioUrl ?: sourceUrl, audioPlaylist, audioInit, reloadPlaylist = audioReload)
            } catch (e: IOException) {
                if (isDrm(e)) throw e
                Log.w(TAG, "No se pudo preparar el audio DASH aparte: ${e.message}")
                null
            }
        }
        return withRemux(
            Prepared(
                mediaPlaylistUrl = sourceUrl,
                playlist = selected.videoPlaylist,
                variant = selected.variant,
                audio = audio,
                audioMissing = selected.audioPlaylist != null && audio == null,
                subtitles = selected.subtitles,
                reloadPlaylist = videoReload
            ),
            headers, choice.conversion
        )
    }

    /** Qué calidades y audios ofrece un HLS o DASH (vacío si no es un manifiesto adaptable). */
    fun options(sourceUrl: String, headers: Map<String, String>): StreamOptions {
        val text = upstream.fetchText(sourceUrl, headers)
        if (DashManifest.looksLikeDash(text.body)) return DashManifest.options(text.body, text.finalUrl)
        if (!HlsPlaylist.isMaster(text.body)) return StreamOptions()
        return HlsPlaylist.options(text.body, text.finalUrl)
    }

    /**
     * Video y audio separados de YouTube (DASH): con el índice (sidx) de cada archivo se arma una
     * lista de segmentos con byte ranges, como un HLS de un solo archivo.
     */
    fun prepareSplit(split: SplitStreams, headers: Map<String, String>, conversion: Conversion = Conversion.NONE): Prepared {
        val video = dashPlaylist(split.video, headers)
        val audio = split.audio?.let { part ->
            val playlist = dashPlaylist(part, headers)
            AudioTrack(part.url, playlist, fetchInit(playlist, headers))
        }
        val init = fetchInit(video, headers)!!
        Fmp4Demuxer(init, conversion.mode == ConvertMode.ALL) // si el códec no entra en un TS, mejor saberlo ahora
        return Prepared(split.video.url, video, null, audio, remux = true, videoInit = init, conversion = conversion)
    }

    private fun dashPlaylist(part: SplitStreams.Part, headers: Map<String, String>): HlsMediaPlaylist {
        val index = upstream.fetchBytes(part.url, headers, part.indexRange, SEGMENT_TIMEOUT_MAX_MS)
        val refs = Sidx.parse(index, part.indexRange.first)
        if (refs.isEmpty()) throw IOException("el índice del video está vacío")
        val initMap = HlsInitMap(part.url, part.initRange)
        val segments = refs.mapIndexed { i, ref ->
            HlsSegment(part.url, ref.durationSec, i.toLong(), null, ref.range, false, initMap)
        }
        return HlsMediaPlaylist(
            targetDurationSec = refs.maxOf { it.durationSec }, mediaSequence = 0, segments = segments,
            endList = true, initSegmentUrl = part.url, initByteRange = part.initRange
        )
    }

    private fun loadAudio(url: String, headers: Map<String, String>, conversion: Conversion): AudioTrack {
        val text = upstream.fetchText(url, headers)
        val playlist = checkSupported(HlsPlaylist.parseMedia(text.body, text.finalUrl))
        if (playlist.segments.isEmpty()) throw IOException("el playlist del audio está vacío")
        val init = fetchInit(playlist, headers)
        init?.let { Fmp4Demuxer(it, conversion.mode != ConvertMode.NONE) }
        Log.i(TAG, "Audio aparte: ${playlist.segments.size} segmentos${if (init != null) " fMP4" else ""} ($url)")
        return AudioTrack(url, playlist, init)
    }

    private fun fetchInit(playlist: HlsMediaPlaylist, headers: Map<String, String>): ByteArray? =
        playlist.initSegmentUrl?.let { upstream.fetchBytes(it, headers, playlist.initByteRange, SEGMENT_TIMEOUT_MAX_MS) }

    /**
     * fMP4: se pasa a MPEG-TS, que es lo que abren todos los TVs, si el códec entra en un TS. Si no
     * (AV1, VP9...), se manda como MP4 fragmentado y el audio aparte se pierde.
     */
    private fun withRemux(prepared: Prepared, headers: Map<String, String>, conversion: Conversion): Prepared {
        val init = fetchInit(prepared.playlist, headers)
            ?: return if (conversion.isActive) prepared.copy(remux = true, conversion = conversion) else prepared
        return try {
            Fmp4Demuxer(init, conversion.mode == ConvertMode.ALL, conversion.mode != ConvertMode.NONE)
            prepared.copy(remux = true, videoInit = init, conversion = conversion)
        } catch (e: UnsupportedMediaException) {
            if (isDrm(e)) throw IOException(e.message, e)
            Log.w(TAG, "El fMP4 no se puede pasar a TS (${e.message}): va como MP4 fragmentado")
            prepared.copy(remux = false, audio = null, audioMissing = prepared.audio != null || prepared.audioMissing, videoInit = init)
        }
    }

    private fun isDrm(e: IOException) = e.message.orEmpty().contains("DRM")

    /** SAMPLE-AES y otros DRM no se pueden desencriptar: mejor fallar acá que mandarle al TV un stream vacío. */
    private fun checkSupported(playlist: HlsMediaPlaylist): HlsMediaPlaylist {
        val method = playlist.segments.firstNotNullOfOrNull { s -> s.key?.method?.takeIf { it != "AES-128" } }
        if (method != null) throw IOException("el video está protegido con DRM ($method) y no se puede enviar al TV")
        return playlist
    }

    /**
     * Escribe el stream en [out] hasta terminar el VOD, que el TV cierre la conexion o [cancelled].
     * Un hilo productor descarga segmentos por adelantado para que el TV nunca se quede sin datos.
     *
     * @param resumeIndex dónde va cada segmento en bytes (se completa mientras se envía).
     * @param fromByte el TV pidió "Range: bytes=N-": en VOD se retoma exactamente desde ese byte;
     *        en vivo, desde el borde del vivo.
     * @param cache segmentos ya bajados por [warmUp] u otra conexión del mismo stream.
     * @param connection para el informe del cast: cuánto video recibió el TV y cuánto se esperó a la página.
     */
    fun streamTo(
        prepared: Prepared,
        headers: Map<String, String>,
        out: OutputStream,
        cancelled: AtomicBoolean,
        startSec: Double = 0.0,
        resumeIndex: ResumeIndex? = null,
        fromByte: Long = 0L,
        cache: SegmentCache? = null,
        connection: StreamStats.Connection? = null,
        liveBehindSec: Double = 0.0,
        subtitles: () -> Subtitles.Track? = { null }
    ) {
        val playlist = prepared.playlist
        val isTs = prepared.outputsTs
        val resumeAt = if (fromByte > 0 && isTs && !playlist.isLive) resumeIndex?.locate(fromByte) else null
        // Lo convertido no sale igual dos veces: se retoma desde el principio de ese pedazo
        val rawSkip = if (prepared.conversion.isActive) 0L else resumeAt?.second ?: 0L
        val skip = if (prepared.remux && rawSkip > 0L) (rawSkip / TS_PACKET) * TS_PACKET else rawSkip
        val trackResume = isTs && !playlist.isLive && (fromByte == 0L || resumeAt != null)
        // Posición del próximo segmento en el stream completo (sin corrimiento por alinear a paquete TS)
        val position = if (resumeAt != null) fromByte - rawSkip else 0L
        if (resumeAt != null) Log.i(TAG, "Retomando en el byte $fromByte (segmento ${resumeAt.first})")

        val produce: (BlockingQueue<Chunk>) -> Unit = { queue ->
            withConversionSlot(prepared.conversion.isActive, cancelled) {
                produce(prepared, headers, queue, cancelled, startSec, resumeAt?.first, cache, connection?.stats, liveBehindSec, subtitles)
            }
        }
        pump(
            out, cancelled, isTs, if (trackResume) resumeIndex else null, position, skip, connection,
            queueSize = if (prepared.conversion.isActive) PREFETCH_PIECES else PREFETCH_SEGMENTS, produce = produce
        ) {
            playlist.initSegmentUrl?.takeIf { !isTs }?.let { url ->
                val init = prepared.videoInit ?: try {
                    upstream.fetchBytes(url, headers, playlist.initByteRange, SEGMENT_TIMEOUT_MAX_MS)
                } catch (e: IOException) {
                    connection?.stats?.sourceEnded("Inicio del video (EXT-X-MAP): ${e.message}")
                    throw e
                }
                write(out, init, 0, init.size, connection)
            }
        }
    }

    /** Manda un archivo entero como MPEG-TS, convirtiéndolo a medida que la TV lo pide. */
    fun streamFile(
        file: ConvertibleFile,
        conversion: Conversion,
        out: OutputStream,
        cancelled: AtomicBoolean,
        startSec: Double,
        resumeIndex: ResumeIndex,
        fromByte: Long,
        connection: StreamStats.Connection?,
        cueAt: ((Long) -> String?)?
    ) {
        val startMs = resumeIndex.locate(fromByte)?.first?.takeIf { fromByte > 0 } ?: Math.round(startSec * 1000)
        pump(out, cancelled, true, resumeIndex, fromByte, 0L, connection, PREFETCH_PIECES, produce = { queue ->
            withConversionSlot(true, cancelled) {
                val continuity = TsContinuity()
                file.stream(conversion, startMs, cancelled, cueAt, { connection?.stats?.sourceError("Conversión: $it") }) { at, bytes ->
                    queue.offerUnless(cancelled, Chunk(at, continuity.process(bytes, false)))
                }
            }
        }) {}
    }

    /**
     * Los códecs del celular alcanzan para una conversión a la vez: si la TV abre otra conexión,
     * vale la nueva y se corta la anterior.
     */
    private fun withConversionSlot(needed: Boolean, cancelled: AtomicBoolean, block: () -> Unit) {
        if (!needed) return block()
        synchronized(conversionSlot) {
            converting?.set(true)
            converting = cancelled
        }
        if (!conversionSlot.tryAcquire(CONVERSION_WAIT_MS, TimeUnit.MILLISECONDS)) throw IOException("la conversión anterior no terminó")
        try {
            block()
        } finally {
            conversionSlot.release()
        }
    }

    /** Un hilo produce pedazos y este los manda, rellenando si se demoran, hasta terminar o [cancelled]. */
    private fun pump(
        out: OutputStream,
        cancelled: AtomicBoolean,
        isTs: Boolean,
        resumeIndex: ResumeIndex?,
        startPosition: Long,
        startSkip: Long,
        connection: StreamStats.Connection?,
        queueSize: Int,
        produce: (BlockingQueue<Chunk>) -> Unit,
        preamble: () -> Unit
    ) {
        var position = startPosition
        var skip = startSkip
        val queue = ArrayBlockingQueue<Chunk>(queueSize)
        val done = AtomicBoolean(false)
        val producer = Thread({
            try {
                produce(queue)
            } catch (e: InterruptedException) {
                // El TV cerró la conexión
            } catch (e: Exception) {
                Log.e(TAG, "Productor HLS detenido: ${e.message}")
                if (!cancelled.get()) connection?.stats?.sourceEnded("Se dejó de bajar el video: ${e.message}")
            } finally {
                done.set(true)
            }
        }, "hls-producer").apply { isDaemon = true; start() }

        try {
            preamble()
            var lastWrite = 0L // 0 = todavía no se mandó nada
            while (!cancelled.get()) {
                val waitStart = System.nanoTime()
                val chunk = queue.poll(POLL_MS, TimeUnit.MILLISECONDS)
                connection?.waited(System.nanoTime() - waitStart)
                if (chunk == null) {
                    if (done.get() && queue.isEmpty()) break
                    // Solo después del primer dato: antes el TV todavía está detectando el formato
                    if (isTs && lastWrite > 0 && System.currentTimeMillis() - lastWrite > KEEPALIVE_AFTER_MS) {
                        out.write(NULL_PACKET)
                        out.flush()
                        position += NULL_PACKET.size
                    }
                    continue
                }
                resumeIndex?.record(position, chunk.sequence, chunk.bytes.size)
                val offset = minOf(skip, chunk.bytes.size.toLong()).toInt()
                skip -= offset
                write(out, chunk.bytes, offset, chunk.bytes.size - offset, connection)
                position += chunk.bytes.size
                lastWrite = System.currentTimeMillis()
            }
        } finally {
            cancelled.set(true)
            producer.interrupt()
        }
    }

    /**
     * De a pedazos: un segmento puede pesar 8 MB y, si el TV corta a la mitad, el informe tiene que
     * saber cuánto le llegó (con una sola escritura quedaba en 0).
     */
    private fun write(out: OutputStream, bytes: ByteArray, offset: Int, length: Int, connection: StreamStats.Connection?) {
        var position = offset
        val end = offset + length
        while (position < end) {
            val slice = minOf(WRITE_SLICE, end - position)
            val start = System.nanoTime()
            out.write(bytes, position, slice)
            connection?.sent(slice, System.nanoTime() - start)
            position += slice
        }
        out.flush()
    }

    private fun produce(
        prepared: Prepared,
        headers: Map<String, String>,
        queue: BlockingQueue<Chunk>,
        cancelled: AtomicBoolean,
        startSec: Double,
        startSequence: Long?,
        cache: SegmentCache?,
        stats: StreamStats?,
        liveBehindSec: Double,
        subtitles: () -> Subtitles.Track?
    ) {
        var playlist = prepared.playlist
        val lowLatency = prepared.lowLatency && playlist.isLive && liveBehindSec <= 0.0
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        var nextSeq = startSequence(playlist, startSec, startSequence, liveBehindSec, prepared.lowLatency)
        var idleReloads = 0
        var droppedInARow = 0
        var forceDiscontinuity = false
        val continuity = if (prepared.outputsTs) TsContinuity() else null
        val window = ArrayDeque<Pair<HlsSegment, Future<ByteArray?>>>()
        var remuxer: Remuxer? = null

        try {
            val loadInit: (HlsInitMap) -> ByteArray = { map ->
                upstream.fetchBytes(map.url, headers, map.byteRange, SEGMENT_TIMEOUT_MAX_MS)
            }
            remuxer = if (prepared.remux) {
                Remuxer(prepared, prepared.audio?.let { audioFeed(it, prepared, playlist, nextSeq, headers, cancelled, cache, stats, loadInit, prepared.conversion) }, loadInit, converterFor(prepared.conversion, subtitles, stats), CueFinder(subtitles)::at)
            } else {
                null
            }
            while (!cancelled.get()) {
                val pending = playlist.segments.filter { it.sequence >= nextSeq }
                val timeoutMs = segmentTimeoutMs(playlist)
                val attempts = if (playlist.isLive) LIVE_SEGMENT_ATTEMPTS else VOD_SEGMENT_ATTEMPTS
                val fragmentedMp4 = playlist.isFragmentedMp4
                val hasSegmentMaps = playlist.segments.any { it.initMap != null }
                // Ventana de descargas simultáneas; los segmentos se entregan en orden
                val upcoming = pending.iterator()
                window.clear()
                fun refill() {
                    while (window.size < PARALLEL_DOWNLOADS && upcoming.hasNext()) {
                        val segment = upcoming.next()
                        val segIsFmp4 = segment.initMap != null || (fragmentedMp4 && !hasSegmentMaps)
                        window.addLast(segment to downloadPool.submit(Callable {
                            val fetch = { fetchSegment(segment, headers, keyCache, segIsFmp4, timeoutMs, attempts, cancelled, stats) }
                            // Si falla, no se reintenta afuera: fetchSegment ya hizo sus intentos
                            if (cache != null) cache.load(cacheKey(segment), fetch) else fetch()
                        }))
                    }
                }
                refill()
                while (window.isNotEmpty()) {
                    if (cancelled.get()) return
                    val (segment, download) = window.removeFirst()
                    val data = try {
                        download.get()
                    } catch (e: ExecutionException) {
                        // Algo que no es de red (p. ej. una clave AES que no descifra): se saltea el segmento
                        Log.e(TAG, "Segmento ${segment.sequence} inválido: ${e.cause?.message}")
                        stats?.sourceError("Segmento ${segment.sequence} inválido: ${e.cause?.message}", lostVideo = true)
                        null
                    }
                    refill()
                    if (data == null) {
                        nextSeq = segment.sequence + 1
                        forceDiscontinuity = true
                        // Un segmento suelto se saltea; muchos seguidos en un VOD son el enlace que venció
                        // o el servidor que se cayó: seguir salteando dejaba al TV minutos sin video.
                        if (!playlist.isLive && ++droppedInARow >= MAX_DROPPED_IN_A_ROW) {
                            Log.e(TAG, "$droppedInARow segmentos seguidos perdidos, fin del stream")
                            stats?.sourceEnded("La página dejó de entregar el video: $droppedInARow segmentos seguidos perdidos (desde el ${segment.sequence - droppedInARow + 1})")
                            return
                        }
                        continue
                    }
                    val activeRemuxer = remuxer
                    if (activeRemuxer != null && prepared.conversion.isActive) {
                        var cut = segment.discontinuity || forceDiscontinuity
                        try {
                            activeRemuxer.convert(segment, data, forceDiscontinuity, timeBefore(playlist, segment.sequence)) { piece ->
                                queue.offerUnless(cancelled, Chunk(segment.sequence, continuity?.process(piece, cut) ?: piece))
                                cut = false
                            }
                        } catch (e: ConversionException) {
                            stats?.sourceEnded("No se pudo convertir el video: ${e.message}")
                            throw e
                        }
                        droppedInARow = 0
                        forceDiscontinuity = false
                        nextSeq = segment.sequence + 1
                        continue
                    }
                    val muxed = if (activeRemuxer == null) {
                        // El caché guarda el array compartido: no mutarlo en el lugar con TsContinuity
                        if (cache != null && continuity != null) data.copyOf() else data
                    } else try {
                        val positionSec = timeBefore(playlist, segment.sequence)
                        activeRemuxer.remux(segment, data, forceDiscontinuity, positionSec)
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Segmento ${segment.sequence} no se pudo rearmar: ${e.message}")
                        stats?.sourceError("Segmento ${segment.sequence} no se pudo rearmar: ${e.message}", lostVideo = true)
                        ByteArray(0)
                    }
                    if (muxed.isEmpty()) {
                        nextSeq = segment.sequence + 1
                        forceDiscontinuity = true
                        if (!playlist.isLive && ++droppedInARow >= MAX_DROPPED_IN_A_ROW) {
                            Log.e(TAG, "$droppedInARow segmentos seguidos inválidos, fin del stream")
                            stats?.sourceEnded("La página dejó de entregar el video: $droppedInARow segmentos seguidos inválidos (desde el ${segment.sequence - droppedInARow + 1})")
                            return
                        }
                        continue
                    }
                    droppedInARow = 0
                    val bytes = continuity?.process(muxed, segment.discontinuity || forceDiscontinuity) ?: muxed
                    forceDiscontinuity = false
                    val chunk = Chunk(segment.sequence, bytes)
                    while (!queue.offer(chunk, POLL_MS, TimeUnit.MILLISECONDS)) {
                        if (cancelled.get()) return
                    }
                    nextSeq = segment.sequence + 1
                }
                if (!playlist.isLive) {
                    remuxer?.finish { queue.offerUnless(cancelled, Chunk(nextSeq, continuity?.process(it, false) ?: it)) }
                    return
                }

                idleReloads = if (pending.isEmpty()) idleReloads + 1 else 0
                val reloadPollMs = if (lowLatency) {
                    LOW_LATENCY_RELOAD_POLL_MS
                } else {
                    (playlist.targetDurationSec * 500).toLong().coerceAtLeast(1000)
                }
                val maxIdle = if (lowLatency) {
                    (LOW_LATENCY_MAX_IDLE_MS / reloadPollMs).toInt().coerceAtLeast(MAX_IDLE_RELOADS)
                } else {
                    MAX_IDLE_RELOADS
                }
                if (idleReloads > maxIdle) {
                    Log.w(TAG, "Live sin segmentos nuevos, fin del stream")
                    stats?.sourceEnded("El vivo dejó de agregar segmentos")
                    return
                }
                Thread.sleep(reloadPollMs)
                playlist = reloadLive(prepared, headers, cancelled, stats) ?: return

                // Algunos orígenes reinician la numeración (cambio de servidor, reinicio del encoder):
                // si todo el playlist quedó muy por detrás de lo enviado, se sigue desde el final
                val newest = playlist.segments.lastOrNull()?.sequence
                if (newest != null && newest < nextSeq - 1 - playlist.segments.size) {
                    Log.w(TAG, "El vivo reinició la numeración ($newest < ${nextSeq - 1}), sigo desde el final")
                    nextSeq = liveStart(playlist, prepared.lowLatency)
                    forceDiscontinuity = true
                    cache?.clear()
                } else if (lowLatency) {
                    // En baja latencia, si un microcorte dejó el envío atrasado respecto al borde, salta directo al borde
                    val targetEdge = liveStart(playlist, lowLatency = true)
                    val maxLagSegs = if (playlist.targetDurationSec >= 4.0) 2L else 3L
                    if (targetEdge - nextSeq >= maxLagSegs) {
                        Log.i(TAG, "Baja latencia: saltando ${targetEdge - nextSeq} segmentos atrasados al borde ($targetEdge)")
                        nextSeq = targetEdge
                        forceDiscontinuity = true
                        cache?.clear()
                    }
                }
            }
        } finally {
            window.forEach { (_, future) -> future.cancel(true) }
            window.clear()
            remuxer?.close()
        }
    }

    private fun converterFor(
        conversion: Conversion,
        subtitles: () -> Subtitles.Track?,
        stats: StreamStats?
    ): (((Long) -> String?) -> SampleConverter)? {
        if (!conversion.isActive) return null
        return { cueAt ->
            SampleConverter(conversion, converters, cueAt.takeIf { conversion.burnSubtitles && subtitles() != null }) {
                stats?.sourceError("Conversión: $it")
            }
        }
    }

    private fun BlockingQueue<Chunk>.offerUnless(cancelled: AtomicBoolean, chunk: Chunk) {
        while (!offer(chunk, POLL_MS, TimeUnit.MILLISECONDS)) if (cancelled.get()) throw InterruptedException()
    }

    /** El audio aparte, arrancando en el segmento que acompaña al video desde [videoSequence]. */
    private fun audioFeed(
        audio: AudioTrack,
        prepared: Prepared,
        playlist: HlsMediaPlaylist,
        videoSequence: Long,
        headers: Map<String, String>,
        cancelled: AtomicBoolean,
        cache: SegmentCache?,
        stats: StreamStats?,
        loadInit: (HlsInitMap) -> ByteArray,
        conversion: Conversion
    ): AudioFeed {
        val before = timeBefore(playlist, videoSequence)
        val lowLatency = prepared.lowLatency && playlist.isLive
        val start = AudioFeed.startSequence(audio.playlist, before, playlist.totalDurationSec - before, lowLatency)
        val mixedContainers = playlist.isFragmentedMp4 != audio.playlist.isFragmentedMp4
        Log.i(TAG, "Audio aparte desde su segmento $start (video desde el $videoSequence)")
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        return AudioFeed(
            audio, start,
            fetch = { segment, owner ->
                val attempts = if (owner.isLive) LIVE_SEGMENT_ATTEMPTS else VOD_SEGMENT_ATTEMPTS
                val hasMaps = owner.segments.any { it.initMap != null }
                val isFmp4 = segment.initMap != null || (owner.isFragmentedMp4 && !hasMaps)
                val load = { fetchSegment(segment, headers, keyCache, isFmp4, segmentTimeoutMs(owner), attempts, cancelled, stats) }
                if (cache != null) cache.load(cacheKey(segment), load) else load()
            },
            reload = {
                try {
                    audio.reloadPlaylist?.invoke() ?: run {
                        val text = upstream.fetchText(audio.playlistUrl, headers)
                        HlsPlaylist.parseMedia(text.body, text.finalUrl)
                    }
                } catch (e: IOException) {
                    Log.w(TAG, "Recarga del audio falló: ${e.message}")
                    null
                }
            },
            cancelled = cancelled,
            stats = stats,
            loadInit = loadInit,
            mixedContainers = mixedContainers,
            videoStartSec = before,
            lowLatency = lowLatency,
            convertible = conversion.mode != ConvertMode.NONE
        )
    }

    /** Segundos del playlist antes del segmento [sequence]. */
    private fun timeBefore(playlist: HlsMediaPlaylist, sequence: Long): Double =
        playlist.segments.takeWhile { it.sequence < sequence }.sumOf { it.durationSec }

    /**
     * En vivo arrancamos cerca del final (o [liveBehindSec] segundos atrás si el usuario retrocedió
     * en la ventana DVR). En VOD, desde el segmento que contiene startSec o el de reconexión.
     */
    private fun startSequence(
        playlist: HlsMediaPlaylist,
        startSec: Double,
        resumeSequence: Long?,
        liveBehindSec: Double = 0.0,
        lowLatency: Boolean = false
    ): Long = when {
        playlist.isLive -> if (liveBehindSec > 0.0) liveSequenceBehind(playlist, liveBehindSec, lowLatency).first else liveStart(playlist, lowLatency)
        resumeSequence != null -> resumeSequence
        else -> segmentAt(playlist, startSec)?.sequence ?: playlist.mediaSequence
    }

    /** Recarga una sola vez el playlist de un vivo (p. ej. al retroceder o volver al borde en vivo). */
    fun refreshLivePlaylist(prepared: Prepared, headers: Map<String, String>): HlsMediaPlaylist? {
        if (!prepared.playlist.isLive) return null
        return runCatching {
            prepared.reloadPlaylist?.invoke() ?: run {
                val text = upstream.fetchText(prepared.mediaPlaylistUrl, headers)
                if (text.body.trimStart().startsWith("#EXTM3U")) HlsPlaylist.parseMedia(text.body, text.finalUrl) else null
            }
        }.getOrNull()
    }

    /** Recarga una sola vez el playlist del audio aparte de un vivo (para que goLive arranque al día). */
    fun refreshLiveAudioPlaylist(prepared: Prepared, headers: Map<String, String>): AudioTrack? {
        val audio = prepared.audio ?: return null
        if (!audio.playlist.isLive) return audio
        val fresh = runCatching {
            audio.reloadPlaylist?.invoke() ?: run {
                val text = upstream.fetchText(audio.playlistUrl, headers)
                if (text.body.trimStart().startsWith("#EXTM3U")) HlsPlaylist.parseMedia(text.body, text.finalUrl) else null
            }
        }.getOrNull() ?: return audio
        return AudioTrack(audio.playlistUrl, fresh, audio.init, audio.reloadPlaylist)
    }

    internal fun cacheKey(segment: HlsSegment): String = buildString {
        append(segment.sequence)
        append('|')
        append(segment.url)
        segment.byteRange?.let { append('#').append(it) }
        segment.key?.uri?.let { append("|k:").append(it) }
    }

    private fun liveStart(playlist: HlsMediaPlaylist, lowLatency: Boolean = false): Long =
        playlist.segments.getOrNull(liveEdgeIndex(playlist, lowLatency))?.sequence
            ?: playlist.segments.firstOrNull()?.sequence
            ?: playlist.mediaSequence

    /**
     * Recarga el playlist de un vivo. Un error suelto del CDN (timeout, 5xx, 403 momentáneo) no debe
     * cortar la transmisión: se reintenta mientras el TV todavía tenga video en el buffer.
     */
    private fun reloadLive(prepared: Prepared, headers: Map<String, String>, cancelled: AtomicBoolean, stats: StreamStats?): HlsMediaPlaylist? {
        for (attempt in 1..RELOAD_ATTEMPTS) {
            if (cancelled.get()) return null
            try {
                val custom = prepared.reloadPlaylist?.invoke()
                if (custom != null) return custom
                val text = upstream.fetchText(prepared.mediaPlaylistUrl, headers)
                if (text.body.trimStart().startsWith("#EXTM3U")) return HlsPlaylist.parseMedia(text.body, text.finalUrl)
                Log.w(TAG, "Recarga del vivo sin playlist (intento $attempt)")
                stats?.sourceError("Recarga del vivo sin playlist")
            } catch (e: IOException) {
                Log.w(TAG, "Recarga del vivo falló (intento $attempt): ${e.message}")
                stats?.sourceError("Recarga del vivo: ${e.message}")
            }
            Thread.sleep(RELOAD_RETRY_MS)
        }
        Log.e(TAG, "El vivo dejó de responder, fin del stream")
        stats?.sourceEnded("El vivo dejó de responder")
        return null
    }

    private fun fetchSegment(
        segment: HlsSegment,
        headers: Map<String, String>,
        keyCache: ConcurrentHashMap<String, ByteArray>,
        fragmentedMp4: Boolean,
        timeoutMs: Long,
        attempts: Int,
        cancelled: AtomicBoolean,
        stats: StreamStats? = null
    ): ByteArray? {
        for (attempt in 1..attempts) {
            if (cancelled.get()) return null
            try {
                val start = System.currentTimeMillis()
                var data = upstream.fetchBytes(segment.url, headers, segment.byteRange, timeoutMs)
                stats?.segmentLoaded(data.size, System.currentTimeMillis() - start)
                val key = segment.key
                if (key != null && key.method == "AES-128" && key.uri != null) {
                    // computeIfAbsent: con descargas en paralelo, una sola pide la clave y las demás la esperan
                    val keyBytes = keyCache.computeIfAbsent(key.uri) {
                        val fetched = upstream.fetchBytes(it, headers, timeoutMs = timeoutMs)
                        if (fetched.size != 16) throw IOException("Clave AES-128 inválida (${fetched.size} bytes)")
                        fetched
                    }
                    data = decryptAes128(data, keyBytes, key.iv ?: HlsPlaylist.sequenceIv(segment.sequence))
                } else if (key != null && key.method != "AES-128") {
                    // Un vivo puede pasar a DRM en una recarga del playlist
                    Log.e(TAG, "Encriptacion ${key.method} no soportada")
                    stats?.sourceError("Segmento ${segment.sequence}: encriptación ${key.method}", lostVideo = true)
                    return null
                }
                return if (fragmentedMp4 || com.personal.castly.core.stream.remux.PackedAudio.looksLikePackedAudio(data)) data else stripToTsSync(data)
            } catch (e: IOException) {
                Log.w(TAG, "Segmento ${segment.sequence} intento $attempt fallo: ${e.message}")
                if (!cancelled.get()) stats?.sourceError("Segmento ${segment.sequence} (intento $attempt de $attempts): ${e.message}")
                if (attempt < attempts) Thread.sleep(SEGMENT_RETRY_MS * attempt)
            }
        }
        Log.e(TAG, "Segmento ${segment.sequence} descartado tras $attempts intentos")
        stats?.segmentDropped(segment.sequence, attempts)
        return null
    }

    companion object {
        private const val TAG = "HlsStreamer"
        private const val PREFETCH_SEGMENTS = 2
        /** Al convertir, cada pedazo es medio segundo: se adelantan unos 6 s. */
        private const val PREFETCH_PIECES = 12
        private const val CONVERSION_WAIT_MS = 8_000L
        private val conversionSlot = java.util.concurrent.Semaphore(1)
        private var converting: AtomicBoolean? = null
        /** Descargas simultáneas: con 3 un segmento lento no deja al TV sin datos. */
        private const val PARALLEL_DOWNLOADS = 3
        private const val SHARED_DOWNLOAD_THREADS = 6
        /** Presupuesto de memoria compartida para cachear segmentos crudos por sesión. */
        internal const val SEGMENT_CACHE_MAX_BYTES = 28L * 1024L * 1024L
        /** Lo que llega a bajar una conexión por adelantado, más el que está enviando. */
        private const val SEGMENT_CACHE_SIZE = PARALLEL_DOWNLOADS + PREFETCH_SEGMENTS + 1
        /** Descargas simultáneas del audio aparte (sus segmentos también pasan por el cache). */
        private const val AUDIO_PARALLEL = 2
        private const val AUDIO_CACHE_SIZE = AUDIO_PARALLEL + 2
        private val downloadPool: ExecutorService = ThreadPoolExecutor(
            SHARED_DOWNLOAD_THREADS,
            SHARED_DOWNLOAD_THREADS,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue()
        ) { task ->
            Thread(task, "hls-download").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
        private const val VOD_SEGMENT_ATTEMPTS = 3
        /** Segmentos perdidos seguidos con que un VOD se da por cortado. */
        private const val MAX_DROPPED_IN_A_ROW = 5
        /** En vivo conviene saltear antes: esperar un segmento que no llega atrasa todo lo demás. */
        private const val LIVE_SEGMENT_ATTEMPTS = 2
        private const val SEGMENT_RETRY_MS = 400L
        private const val SEGMENT_TIMEOUT_MIN_MS = 10_000L
        private const val SEGMENT_TIMEOUT_MAX_MS = 30_000L
        private const val LIVE_START_OFFSET = 3
        private const val LOW_LATENCY_RELOAD_POLL_MS = 500L
        private const val LOW_LATENCY_MAX_IDLE_MS = 35_000L
        private const val MAX_IDLE_RELOADS = 10
        /** 6 intentos cada 2 s: unos 12 s, menos de lo que un TV tiene en buffer. */
        private const val RELOAD_ATTEMPTS = 6
        private const val RELOAD_RETRY_MS = 2000L
        private const val POLL_MS = 500L
        /** Sin datos por más de esto, se mandan paquetes nulos para que el TV no corte la conexión. */
        private const val KEEPALIVE_AFTER_MS = 2_000L
        private const val TS_PACKET = 188
        private const val WRITE_SLICE = 64 * 1024
        /** Máximo de relleno nulo aceptado entre segmentos consecutivos para retomar por Range. */
        private const val MAX_RESUME_GAP = 64 * 1024L

        /** Paquete MPEG-TS nulo (PID 0x1FFF): los decodificadores lo descartan sin más. */
        private val NULL_PACKET = ByteArray(TS_PACKET) { 0xFF.toByte() }.apply {
            this[0] = 0x47
            this[1] = 0x1F
            this[2] = 0xFF.toByte()
            this[3] = 0x10
        }

        /** Tope por descarga: el doble de lo que dura el segmento, entre 10 y 30 s. */
        private fun segmentTimeoutMs(playlist: HlsMediaPlaylist): Long =
            (playlist.targetDurationSec * 2000).toLong().coerceIn(SEGMENT_TIMEOUT_MIN_MS, SEGMENT_TIMEOUT_MAX_MS)

        /** Segmento que contiene [seconds] y el segundo exacto en que empieza. */
        data class SegmentStart(val sequence: Long, val startSec: Double)

        fun segmentAt(playlist: HlsMediaPlaylist, seconds: Double): SegmentStart? {
            var elapsed = 0.0
            for (segment in playlist.segments) {
                if (seconds < elapsed + segment.durationSec) return SegmentStart(segment.sequence, elapsed)
                elapsed += segment.durationSec
            }
            return playlist.segments.lastOrNull()?.let { SegmentStart(it.sequence, elapsed - it.durationSec) }
        }

        /** Mínimo de ventana retrocedible (en segundos) para ofrecer controles DVR en un vivo */
        const val MIN_LIVE_DVR_SEC = 20.0

        /**
         * Índice del segmento considerado "borde en vivo":
         * - Normal: 3 segmentos atrás ([LIVE_START_OFFSET]) para máxima estabilidad.
         * - Baja latencia: último segmento si dura >= 3 s (ej. 4 s / 6 s / 10 s), o penúltimo si son chunks chicos (< 3 s).
         */
        fun liveEdgeIndex(playlist: HlsMediaPlaylist, lowLatency: Boolean = false): Int {
            val segments = playlist.segments
            if (segments.isEmpty()) return 0
            if (!lowLatency) return (segments.size - 1 - LIVE_START_OFFSET).coerceAtLeast(0)
            val lastDur = segments.last().durationSec.takeIf { it > 0.0 } ?: playlist.targetDurationSec
            val back = if (lastDur >= 3.0) 0 else 1
            return (segments.size - 1 - back).coerceAtLeast(0)
        }

        /**
         * Cuántos segundos hacia atrás desde el borde en vivo ofrece el playlist (ventana DVR).
         * Devuelve 0 si no es un vivo o si la ventana es demasiado corta (< [MIN_LIVE_DVR_SEC]).
         */
        fun liveDvrDurationSec(playlist: HlsMediaPlaylist, lowLatency: Boolean = false): Double {
            if (!playlist.isLive || playlist.segments.size <= 1) return 0.0
            val liveEdgeIdx = liveEdgeIndex(playlist, lowLatency)
            if (liveEdgeIdx <= 0) return 0.0
            var dvr = 0.0
            for (i in 0 until liveEdgeIdx) {
                dvr += playlist.segments[i].durationSec
            }
            return if (dvr >= MIN_LIVE_DVR_SEC) dvr else 0.0
        }

        /**
         * Elige el segmento a [behindSec] segundos detrás del borde en vivo y devuelve
         * `(sequence, actualBehindSec)`. Con `behindSec <= 0` devuelve el borde en vivo.
         */
        fun liveSequenceBehind(playlist: HlsMediaPlaylist, behindSec: Double, lowLatency: Boolean = false): Pair<Long, Double> {
            val segments = playlist.segments
            if (segments.isEmpty()) return playlist.mediaSequence to 0.0
            val liveEdgeIdx = liveEdgeIndex(playlist, lowLatency)
            if (behindSec <= 0.0) return segments[liveEdgeIdx].sequence to 0.0
            var accumulated = 0.0
            var idx = liveEdgeIdx
            while (idx > 0 && accumulated < behindSec) {
                idx--
                accumulated += segments[idx].durationSec
            }
            return segments[idx].sequence to accumulated
        }

        fun decryptAes128(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return cipher.doFinal(data)
        }

        /**
         * Algunos CDNs camuflan los segmentos TS con una cabecera falsa (PNG/JPG/GIF) delante.
         * Recortamos hasta el primer byte de sync 0x47 que se repite cada 188 bytes.
         */
        fun stripToTsSync(data: ByteArray): ByteArray {
            if (data.size >= TS_PACKET * 2 && data[0] == 0x47.toByte() && data[TS_PACKET] == 0x47.toByte()) {
                return data
            }
            val limit = minOf(data.size - TS_PACKET * 2, 64 * 1024)
            for (i in 0 until limit) {
                if (data[i] == 0x47.toByte() && data[i + TS_PACKET] == 0x47.toByte() &&
                    data[i + TS_PACKET * 2] == 0x47.toByte()
                ) {
                    return if (i == 0) data else data.copyOfRange(i, data.size)
                }
            }
            return data
        }
    }
}
