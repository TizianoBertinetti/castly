package com.personal.castly.core.stream.remux

import android.util.Log
import com.personal.castly.core.stream.HlsMediaPlaylist
import com.personal.castly.core.stream.HlsSegment
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.StreamStats
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Rearma cada segmento de video en un MPEG-TS propio: pasa fMP4 a TS y, si el audio viene aparte,
 * le intercala el audio que corresponde a ese pedazo de tiempo ([AudioFeed]).
 *
 * Uno por conexión del TV (es con estado).
 */
internal class Remuxer(prepared: HlsStreamer.Prepared, private val audio: AudioFeed?) {

    private val videoDemuxer = prepared.videoInit?.let { Fmp4Demuxer(it) }
    private val stableTracks = ArrayList<EsTrack>()
    private var muxer: TsMuxer? = null

    /** El segmento listo para el TV; vacío si no traía cuadros. */
    fun remux(segment: HlsSegment, data: ByteArray): ByteArray {
        val demuxed = videoDemuxer?.demux(data) ?: TsDemuxer.demux(data)
        // Con audio aparte, el que viniera adentro del video (raro) se ignora
        val video = if (audio != null) demuxed.of(EsKind.VIDEO) else demuxed
        if (video.samples.isEmpty()) return ByteArray(0)
        val start = video.samples.minOf { it.dts }
        val end = start + (segment.durationSec * 90_000).toLong()
        val audioSamples = audio?.take(start, end).orEmpty()

        // El audio entra al PMT apenas se conoce (ya con el primer segmento) y no sale más: si los PIDs
        // cambiaran en un hueco de audio, el TV perdería la pista
        val tracks = video.tracks + listOfNotNull(audio?.track)
        val mapping = stabilize(tracks)
        val samples = (video.samples + audioSamples)
            .mapNotNull { s -> mapping[s.track]?.let { if (it === s.track) s else EsSample(it, s.pts, s.dts, s.keyframe, s.data) } }
            .sortedWith(compareBy<EsSample> { it.dts }.thenBy { if (it.track.kind == EsKind.VIDEO) 0 else 1 })
        return muxer!!.mux(samples)
    }

    fun close() {
        audio?.close()
    }

    /**
     * El TsDemuxer crea pistas nuevas en cada segmento: se usan siempre las mismas instancias (y los
     * mismos PIDs) mientras no cambie el formato. Si cambia, se arma un PMT nuevo.
     */
    private fun stabilize(tracks: List<EsTrack>): Map<EsTrack, EsTrack> {
        val same = tracks.size == stableTracks.size && tracks.indices.all { tracks[it].sameFormat(stableTracks[it]) }
        if (!same || muxer == null) {
            stableTracks.clear()
            stableTracks += tracks
            muxer = TsMuxer(stableTracks.toList())
        }
        return tracks.indices.associate { tracks[it] to stableTracks[it] }
    }
}

/**
 * El audio que viene en otro playlist: lo baja por su cuenta (dos segmentos a la vez) y entrega los
 * cuadros que caen en el tiempo de cada segmento de video.
 *
 * Si el audio falla (formato que no se puede leer, servidor caído), se sigue sin sonido en vez de
 * cortar el video.
 */
internal class AudioFeed(
    private val audio: HlsStreamer.AudioTrack,
    startSequence: Long,
    private val fetch: (HlsSegment, HlsMediaPlaylist) -> ByteArray?,
    private val reload: () -> HlsMediaPlaylist?,
    private val cancelled: AtomicBoolean,
    private val stats: StreamStats?
) {
    /** La pista de audio, cuando ya se leyó el primer segmento. */
    var track: EsTrack? = null
        private set

    private var playlist = audio.playlist
    private var nextSeq = startSequence
    private val demuxer = audio.init?.let { Fmp4Demuxer(it) }
    private val buffer = ArrayDeque<EsSample>()
    private val pool = Executors.newFixedThreadPool(PARALLEL) { Thread(it, "hls-audio").apply { isDaemon = true } }
    private val inFlight = ArrayDeque<Pair<HlsSegment, Future<ByteArray?>>>()
    /** Corrección si el audio usa otra línea de tiempo que el video (pasa en algunos empaquetadores). */
    private var shift: Long? = null
    /** Dónde debería empezar el próximo segmento de audio empaquetado sin tag ID3. */
    private var expectedTime: Long? = null
    private var firstTake = true
    @Volatile private var disabled = false

    /** Los cuadros de audio con DTS antes de [end] (descarta los que ya quedaron atrás de [start]). */
    fun take(start: Long, end: Long): List<EsSample> {
        if (disabled) return emptyList()
        try {
            var liveWaits = 0
            while (!cancelled.get() && (buffer.lastOrNull()?.dts ?: Long.MIN_VALUE) < end) {
                when (loadNext(start)) {
                    Load.LOADED -> liveWaits = 0
                    Load.WAITING -> if (++liveWaits > MAX_LIVE_WAITS) break
                    Load.END -> break
                }
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            disable("el audio aparte no se pudo leer: ${e.message}")
            return emptyList()
        }
        // El primer pedazo arranca justo con el video; después se tolera un poco de audio atrasado
        val tolerance = if (firstTake) 0L else LATE_TOLERANCE
        firstTake = false
        while (buffer.isNotEmpty() && buffer.first().dts < start - tolerance) buffer.removeFirst()
        val out = ArrayList<EsSample>()
        while (buffer.isNotEmpty() && buffer.first().dts < end) out += buffer.removeFirst()
        return out
    }

    fun close() {
        pool.shutdownNow()
    }

    private enum class Load { LOADED, WAITING, END }

    private fun refill() {
        val pending = playlist.segments.filter { it.sequence >= nextSeq }
        for (segment in pending) {
            if (inFlight.size >= PARALLEL) break
            inFlight.addLast(segment to pool.submit<ByteArray?> { fetch(segment, playlist) })
            nextSeq = segment.sequence + 1
        }
    }

    private fun loadNext(videoStart: Long): Load {
        refill()
        if (inFlight.isEmpty()) {
            if (!playlist.isLive) return Load.END
            // Vivo: el audio todavía no publicó el segmento que hace falta
            Thread.sleep((playlist.targetDurationSec * 500).toLong().coerceIn(500, 3000))
            reload()?.let { playlist = it }
            return Load.WAITING
        }
        val (segment, download) = inFlight.removeFirst()
        val data = try { download.get() } catch (e: ExecutionException) { null }
        refill()
        if (data == null) {
            // Segmento de audio perdido: queda un silencio, el video sigue
            expectedTime = expectedTime?.plus((segment.durationSec * 90_000).toLong())
            return Load.LOADED
        }
        val demuxed = when {
            demuxer != null -> demuxer.demux(data)
            data.size >= 188 && data[0] == 0x47.toByte() -> TsDemuxer.demux(data)
            PackedAudio.looksLikePackedAudio(data) -> PackedAudio.demux(data, expectedTime ?: videoStart)
            else -> TsDemuxer.demux(data).takeIf { it.samples.isNotEmpty() }
                ?: throw UnsupportedMediaException("formato de audio desconocido")
        }
        // Una sola pista de audio: la primera (o la del mismo formato que la que ya se venía usando)
        val chosen = demuxed.tracks.filter { it.kind == EsKind.AUDIO }
            .let { audioTracks -> track?.let { t -> audioTracks.firstOrNull { it.sameFormat(t) } } ?: audioTracks.firstOrNull() }
            ?: return Load.LOADED
        val stable = track ?: chosen.also { track = it }
        val samples = demuxed.samples.filter { it.track === chosen }
        if (samples.isEmpty()) return Load.LOADED
        val correction = shift ?: (videoStart - samples.first().dts).let { diff ->
            if (abs(diff) > MAX_TIMELINE_DIFF) diff.also { Log.w(TAG, "El audio usa otra línea de tiempo (${diff / 90} ms): se corrige") } else 0L
        }.also { shift = it }
        for (s in samples) buffer.addLast(EsSample(stable, s.pts + correction, s.dts + correction, true, s.data))
        expectedTime = samples.last().dts + (samples.last().dts - samples.first().dts) / samples.size.coerceAtLeast(1)
        return Load.LOADED
    }

    private fun disable(reason: String) {
        if (disabled) return
        disabled = true
        Log.e(TAG, reason)
        stats?.sourceError("Audio: $reason")
        buffer.clear()
    }

    companion object {
        private const val TAG = "AudioFeed"
        private const val PARALLEL = 2
        /** Audio hasta 1 s anterior al segmento de video se manda igual (huecos entre segmentos). */
        private const val LATE_TOLERANCE = 90_000L
        /** Más que esto entre el audio y el video no es desfasaje: son líneas de tiempo distintas. */
        private const val MAX_TIMELINE_DIFF = 10L * 90_000L
        private const val MAX_LIVE_WAITS = 4

        /**
         * Segmento de audio desde el que arrancar para acompañar al video que empieza en
         * [videoStartSec] (VOD) o a [videoFromEndSec] del final (vivo). Se arranca un poco antes:
         * lo que sobra se descarta al alinear.
         */
        fun startSequence(audio: HlsMediaPlaylist, videoStartSec: Double, videoFromEndSec: Double): Long {
            val segments = audio.segments
            if (segments.isEmpty()) return audio.mediaSequence
            if (!audio.isLive) return HlsStreamer.segmentAt(audio, videoStartSec)?.sequence ?: segments.first().sequence
            var fromEnd = 0.0
            for (segment in segments.asReversed()) {
                fromEnd += segment.durationSec
                if (fromEnd >= videoFromEndSec + segment.durationSec) return segment.sequence
            }
            return segments.first().sequence
        }
    }
}
