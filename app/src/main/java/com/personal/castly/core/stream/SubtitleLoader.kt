package com.personal.castly.core.stream

import com.personal.castly.core.stream.remux.Box
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Baja unos subtítulos y los pasa a cues, vengan como vengan: un archivo suelto (.vtt, .srt, .ass,
 * .ttml), un playlist HLS de pedazos o una pista de un manifiesto DASH ([DashManifest.SUBTITLE_FRAGMENT]).
 * Solo VOD: los de una transmisión en vivo los sigue [LiveSubtitles].
 */
internal class SubtitleLoader(private val upstream: UpstreamClient) {

    /** Bloqueante: llamar desde IO. null si no hay cues o se cancela antes. */
    fun load(url: String, headers: Map<String, String>, cancelled: () -> Boolean = { false }): List<Subtitles.Cue>? {
        if (cancelled()) return null
        DashManifest.subtitleTrackOf(url)?.let { (manifest, track) ->
            val xml = upstream.fetchText(manifest, headers)
            val pieces = DashManifest.subtitlePlaylists(DashManifest.parse(xml.body, xml.finalUrl), track) { u, range ->
                upstream.fetchBytes(u, headers, range, TOTAL_TIMEOUT_MS)
            }
            return Subtitles.merge(pieces.mapNotNull { (playlist, shiftMs) ->
                loadSegments(playlist, headers, cancelled)?.map { it.copy(startMs = it.startMs + shiftMs, endMs = it.endMs + shiftMs) }
            }).filter { it.endMs > 0 }.takeIf { it.isNotEmpty() }
        }
        val first = upstream.fetchRaw(url, headers, TOTAL_TIMEOUT_MS)
        if (cancelled()) return null
        val text = Subtitles.decodeBytes(first.bytes)
        if (!text.trimStart().startsWith("#EXTM3U")) return Subtitles.parse(text).takeIf { it.isNotEmpty() }
        return loadSegments(HlsPlaylist.parseMedia(text, first.finalUrl), headers, cancelled, alignToStart = true)
            ?.takeIf { it.isNotEmpty() }
    }

    /** Un pedazo ya leído: sus cues y a qué momento del video apunta su reloj (WebVTT) o dónde empieza (MP4). */
    internal class Piece(val cues: List<Subtitles.Cue>, val clockMs: Long?, val mp4StartMs: Long? = null) {
        /** Lo que duran los pedazos de adelante. */
        var elapsedMs = 0L
    }

    private fun loadSegments(
        playlist: HlsMediaPlaylist,
        headers: Map<String, String>,
        cancelled: () -> Boolean,
        alignToStart: Boolean = false
    ): List<Subtitles.Cue>? {
        if (playlist.isLive || playlist.segments.isEmpty() || playlist.segments.size > MAX_SEGMENTS) return null
        val keys = ConcurrentHashMap<String, ByteArray>()
        val inits = ConcurrentHashMap<HlsInitMap, Mp4Subtitles>()
        val deadline = System.currentTimeMillis() + TOTAL_TIMEOUT_MS
        val pool = Executors.newFixedThreadPool(DOWNLOADS) { Thread(it, "subtitulos").apply { isDaemon = true } }
        try {
            val futures = playlist.segments.map { segment ->
                pool.submit<Piece?> { if (cancelled()) null else readPiece(segment, headers, keys, inits) }
            }
            val pieces = ArrayList<Piece>(futures.size)
            var elapsedSec = 0.0
            for ((i, future) in futures.withIndex()) {
                if (cancelled()) return null
                val before = elapsedSec
                elapsedSec += playlist.segments[i].durationSec
                try {
                    future.get((deadline - System.currentTimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)?.let {
                        it.elapsedMs = (before * 1000).toLong()
                        pieces += it
                    }
                } catch (_: TimeoutException) {
                    break // Mejor los subtítulos que ya bajaron que ninguno
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                } catch (_: ExecutionException) {
                    // Si falla un segmento aislado, conservamos el resto de los subtítulos
                }
            }
            return Subtitles.merge(if (alignToStart) align(pieces) else pieces.map { it.cues })
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Cada pedazo dice con qué momento del video coincide su reloj (X-TIMESTAMP-MAP en WebVTT, `tfdt`
     * en MP4). Lo normal es que sea el mismo en todos, pero algunos empaquetadores cuentan desde cero
     * en cada pedazo: sin corregirlo, todos los subtítulos caen en los primeros segundos.
     */
    internal fun align(pieces: List<Piece>): List<List<Subtitles.Cue>> {
        // En MP4 los cues ya vienen en el reloj del video, que puede no arrancar en cero
        // (si faltan los primeros pedazos, se descuenta lo que duraban)
        pieces.firstOrNull { it.mp4StartMs != null }?.let { it.mp4StartMs!! - it.elapsedMs }?.takeIf { it > 0L }?.let { start ->
            return pieces.map { p -> p.cues.map { it.copy(startMs = it.startMs - start, endMs = it.endMs - start) } }
        }
        val timed = pieces.filter { it.clockMs != null }
        val first = timed.firstOrNull() ?: return pieces.map { it.cues }
        // Con un reloj por pedazo, los del principio pueden venir vacíos y sin reloj: se descuenta lo que duraron
        val perPiece = timed.any { it.clockMs != first.clockMs }
        val base = first.clockMs!! - if (perPiece) first.elapsedMs else 0L
        return pieces.map { piece ->
            var shift = (piece.clockMs ?: base) - base
            if (shift < -PTS_WRAP_MS / 2) shift += PTS_WRAP_MS // el reloj del video da la vuelta cada 26,5 h
            if (shift == 0L) piece.cues else piece.cues.map { it.copy(startMs = it.startMs + shift, endMs = it.endMs + shift) }
        }
    }

    private fun readPiece(
        segment: HlsSegment,
        headers: Map<String, String>,
        keys: ConcurrentHashMap<String, ByteArray>,
        inits: ConcurrentHashMap<HlsInitMap, Mp4Subtitles>
    ): Piece? {
        val key = segment.key
        if (key != null && (key.method != "AES-128" || key.uri == null)) return null
        var bytes = fetch(segment.url, headers, segment.byteRange)
        if (key != null) {
            val secret = keys.computeIfAbsent(key.uri!!) {
                fetch(it, headers, null).also { k -> if (k.size != 16) throw IOException("Clave AES-128 de subtítulos inválida (${k.size} bytes)") }
            }
            bytes = HlsStreamer.decryptAes128(bytes, secret, key.iv ?: HlsPlaylist.sequenceIv(segment.sequence))
        }
        val map = segment.initMap
        if (map != null && isMp4(bytes)) {
            val reader = inits.computeIfAbsent(map) { Mp4Subtitles(fetch(it.url, headers, it.byteRange)) }
            return Piece(reader.cues(bytes), null, reader.startMs(bytes))
        }
        val text = Subtitles.decodeBytes(bytes)
        return Piece(Subtitles.parse(text), Subtitles.timestampMapMs(text))
    }

    /** Un pedazo de una transmisión en vivo, con los tiempos en el reloj del video. */
    fun liveCues(
        segment: HlsSegment,
        headers: Map<String, String>,
        keys: ConcurrentHashMap<String, ByteArray>,
        inits: ConcurrentHashMap<HlsInitMap, Mp4Subtitles>
    ): List<Subtitles.Cue> {
        val piece = readPiece(segment, headers, keys, inits) ?: return emptyList()
        val shift = piece.clockMs ?: return piece.cues
        return piece.cues.map { it.copy(startMs = it.startMs + shift, endMs = it.endMs + shift) }
    }

    private fun fetch(url: String, headers: Map<String, String>, range: LongRange?): ByteArray =
        upstream.fetchBytes(url, headers, range, SEGMENT_TIMEOUT_MS).let { body ->
            // Un servidor que ignora el Range manda el archivo entero
            if (range != null && body.size > range.last - range.first + 1 && body.size > range.last) {
                body.copyOfRange(range.first.toInt(), range.last.toInt() + 1)
            } else {
                body
            }
        }

    private fun isMp4(d: ByteArray): Boolean = Box.children(d, 0, d.size).firstOrNull()?.type in MP4_BOXES

    companion object {
        /** Una película de 3 horas en pedazos de 4 s son 2.700. */
        const val MAX_SEGMENTS = 4_000
        private const val DOWNLOADS = 16
        private const val TOTAL_TIMEOUT_MS = 20_000L
        private const val SEGMENT_TIMEOUT_MS = 5_000L
        private const val PTS_WRAP_MS = (1L shl 33) / 90L
        private val MP4_BOXES = setOf("styp", "moof", "sidx", "emsg", "prft", "ftyp", "free")
    }
}
