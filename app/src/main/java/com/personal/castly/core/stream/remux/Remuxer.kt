package com.personal.castly.core.stream.remux

import android.util.Log
import com.personal.castly.core.stream.HlsInitMap
import com.personal.castly.core.stream.HlsMediaPlaylist
import com.personal.castly.core.stream.HlsSegment
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.StreamStats
import com.personal.castly.core.stream.convert.AudioHold
import com.personal.castly.core.stream.convert.ConvertMode
import com.personal.castly.core.stream.convert.SampleConverter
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
internal class Remuxer(
    prepared: HlsStreamer.Prepared,
    private val audio: AudioFeed?,
    private val loadInit: ((HlsInitMap) -> ByteArray)? = null,
    /** Con conversión activa, los cuadros pasan por acá antes de armar el MPEG-TS. */
    newConverter: ((cueAt: (Long) -> String?) -> SampleConverter)? = null,
    /** Subtítulo a dibujar en ese milisegundo del video. */
    private val cueAt: (Long) -> String? = { null }
) {

    private val isLive = prepared.playlist.isLive
    private val convertible = prepared.conversion.mode == ConvertMode.ALL
    private val convertibleAudio = prepared.conversion.mode != ConvertMode.NONE
    private val defaultVideoDemuxer = prepared.videoInit?.let { Fmp4Demuxer(it, convertible, convertibleAudio) }
    private val converter = newConverter?.invoke { ticks -> cueAt(ticks / 90 + timelineMs) }
    /** Lo que hay que sumarle al reloj del segmento para tener el momento del video completo. */
    private var timelineMs = 0L
    private var fromMp4 = false
    private val initDemuxers = HashMap<HlsInitMap, Fmp4Demuxer>().apply {
        val initUrl = prepared.playlist.initSegmentUrl
        if (initUrl != null && defaultVideoDemuxer != null) {
            put(HlsInitMap(initUrl, prepared.playlist.initByteRange), defaultVideoDemuxer)
        }
    }
    private val stableTracks = ArrayList<EsTrack>()
    private var muxer: TsMuxer? = null
    private var pmtVersion = 0
    private val videoUnwrapper = TsUnwrapper()

    /** El segmento listo para el TV; vacío si no traía cuadros. */
    fun remux(
        segment: HlsSegment,
        data: ByteArray,
        forceDiscontinuity: Boolean = false,
        videoPositionSec: Double? = null
    ): ByteArray {
        val samples = samplesOf(segment, data, forceDiscontinuity, videoPositionSec) ?: return ByteArray(0)
        return muxer!!.mux(samples)
    }

    /**
     * Como [remux], pero convirtiendo: entrega pedazos cortos apenas están, porque un segmento entero
     * tarda. Lo último de cada segmento puede salir con el siguiente o con [finish].
     */
    fun convert(
        segment: HlsSegment,
        data: ByteArray,
        forceDiscontinuity: Boolean,
        videoPositionSec: Double?,
        sink: (ByteArray) -> Unit
    ) {
        val converter = converter!!
        // El reloj puede cambiar: lo que quedó adentro sale con el anterior
        if (segment.discontinuity) finish(sink)
        val samples = samplesOf(segment, data, forceDiscontinuity, videoPositionSec) ?: return
        val firstShown = samples.filter { it.track.kind == EsKind.VIDEO }.minOfOrNull { it.pts } ?: samples.first().pts
        // En vivo no hay principio: los subtítulos usan el reloj del propio video
        timelineMs = if (isLive) (if (fromMp4) -Fmp4Demuxer.BASE_OFFSET / 90 else 0L)
        else ((videoPositionSec ?: 0.0) * 1000).toLong() - firstShown / 90
        for (sample in samples) {
            converter.convert(listOf(sample)) { hold.add(it) }
            if (converted.isNotEmpty() && converted.maxOf { it.dts } - converted.minOf { it.dts } >= PIECE_TICKS) sendConverted(sink)
        }
        sendConverted(sink)
    }

    /** Entrega lo que quedó adentro de los conversores. */
    fun finish(sink: (ByteArray) -> Unit) {
        converter?.flush { hold.add(it) }
        hold.drain()
        sendConverted(sink)
    }

    private val converted = ArrayList<EsSample>()
    private val hold = AudioHold(converted)

    private fun sendConverted(sink: (ByteArray) -> Unit) {
        val muxer = muxer
        if (converted.isEmpty() || muxer == null) return
        converted.sortWith(compareBy<EsSample> { it.dts }.thenBy { if (it.track.kind == EsKind.VIDEO) 0 else 1 })
        val piece = muxer.mux(converted)
        converted.clear()
        sink(piece)
    }

    /** Los cuadros del segmento, con su audio, en orden; null si no traía imagen. */
    private fun samplesOf(
        segment: HlsSegment,
        data: ByteArray,
        forceDiscontinuity: Boolean,
        videoPositionSec: Double?
    ): List<EsSample>? {
        val discontinuity = segment.discontinuity || forceDiscontinuity
        if (discontinuity) {
            videoUnwrapper.reset()
            defaultVideoDemuxer?.resetTimeline(resetDts = segment.discontinuity)
            initDemuxers.values.forEach { it.resetTimeline(resetDts = segment.discontinuity) }
        }
        val demuxed = demuxVideo(segment, data)
        // Con audio aparte, el que viniera adentro del video (raro) se ignora
        val video = when {
            audio != null -> demuxed.of(EsKind.VIDEO)
            converter != null -> demuxed.withOneAudio()
            else -> demuxed
        }
        if (video.samples.isEmpty()) return null
        val start = video.samples.minOf { it.dts }
        val end = start + (segment.durationSec * 90_000).toLong()
        val audioSamples = audio?.take(start, end, discontinuity, videoPositionSec).orEmpty()

        // El audio entra al PMT apenas se conoce (ya con el primer segmento) y no sale más: si los PIDs
        // cambiaran en un hueco de audio, el TV perdería la pista
        val tracks = video.tracks + listOfNotNull(audio?.track)
        val mapping = stabilize(tracks)
        return (video.samples + audioSamples)
            .mapNotNull { s -> mapping[s.track]?.let { if (it === s.track) s else EsSample(it, s.pts, s.dts, s.keyframe, s.data) } }
            .sortedWith(compareBy<EsSample> { it.dts }.thenBy { if (it.track.kind == EsKind.VIDEO) 0 else 1 })
    }

    /** Hay un solo conversor de sonido: con dos idiomas juntos los mezclaría. */
    private fun Demuxed.withOneAudio(): Demuxed {
        val first = tracks.firstOrNull { it.kind == EsKind.AUDIO }
        val extra = tracks.filterTo(HashSet()) { it.kind == EsKind.AUDIO && it !== first }
        return if (extra.isEmpty()) this else Demuxed(tracks - extra, samples.filter { it.track !in extra })
    }

    private fun demuxVideo(segment: HlsSegment, data: ByteArray): Demuxed {
        val map = segment.initMap
        if (map != null) {
            val demuxer = initDemuxers[map]
                ?: loadInit?.invoke(map)?.let { Fmp4Demuxer(it, convertible, convertibleAudio) }?.also { initDemuxers[map] = it }
                ?: defaultVideoDemuxer
            if (demuxer != null) return demuxer.demux(data).also { fromMp4 = true }
        }
        val looksTs = data.size >= 188 && data[0] == 0x47.toByte() && (data.size < 376 || data[188] == 0x47.toByte())
        if (!looksTs && defaultVideoDemuxer != null) return defaultVideoDemuxer.demux(data).also { fromMp4 = true }
        fromMp4 = false
        val ts = TsDemuxer.demux(data)
        return Demuxed(ts.tracks, videoUnwrapper.unwrap(ts.samples))
    }

    fun close() {
        audio?.close()
        converter?.close()
    }

    /**
     * El TsDemuxer crea pistas nuevas en cada segmento: se usan siempre las mismas instancias (y los
     * mismos PIDs) mientras no cambie el formato. Si cambia, se arma un PMT nuevo incrementando versión.
     */
    private fun stabilize(tracks: List<EsTrack>): Map<EsTrack, EsTrack> {
        val same = tracks.size == stableTracks.size && tracks.indices.all { tracks[it].sameFormat(stableTracks[it]) }
        if (!same || muxer == null) {
            val version = if (muxer == null) 0 else (++pmtVersion and 0x1F)
            stableTracks.clear()
            stableTracks += tracks
            val outputs = if (converter == null) stableTracks.toList() else stableTracks.mapNotNull { converter.outputOf(it) }
            muxer = TsMuxer(outputs, pmtVersion = version)
        }
        return tracks.indices.associate { tracks[it] to stableTracks[it] }
    }

    private companion object {
        /** Medio segundo de video por pedazo. */
        const val PIECE_TICKS = 45_000L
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
    private val stats: StreamStats?,
    private val loadInit: ((HlsInitMap) -> ByteArray)? = null,
    private val mixedContainers: Boolean = false,
    private val videoStartSec: Double = 0.0,
    private val lowLatency: Boolean = false,
    private val convertible: Boolean = false
) {
    /** La pista de audio, cuando ya se leyó el primer segmento. */
    var track: EsTrack? = null
        private set

    private var playlist = audio.playlist
    private var nextSeq = startSequence
    private val defaultDemuxer = audio.init?.let { Fmp4Demuxer(it, convertible) }
    private val initDemuxers = HashMap<HlsInitMap, Fmp4Demuxer>().apply {
        val initUrl = audio.playlist.initSegmentUrl
        if (initUrl != null && defaultDemuxer != null) {
            put(HlsInitMap(initUrl, audio.playlist.initByteRange), defaultDemuxer)
        }
    }
    private val buffer = ArrayDeque<EsSample>()
    private val pool = Executors.newFixedThreadPool(PARALLEL) { Thread(it, "hls-audio").apply { isDaemon = true } }
    private val inFlight = ArrayDeque<Pair<HlsSegment, Future<ByteArray?>>>()
    /** Corrección si el audio usa otra línea de tiempo que el video (pasa en algunos empaquetadores). */
    private var shift: Long? = null
    /** Dónde debería empezar el próximo segmento de audio empaquetado sin tag ID3. */
    private var expectedTime: Long? = null
    private var firstTake = true
    @Volatile private var disabled = false
    private val audioUnwrapper = TsUnwrapper()
    private var consecutiveReloadFailures = 0
    private var consecutiveIdleReloads = 0
    private var consecutiveFetchFailures = 0

    /** Los cuadros de audio con DTS antes de [end] (descarta los que ya quedaron atrás de [start]). */
    fun take(
        start: Long,
        end: Long,
        videoDiscontinuity: Boolean = false,
        videoPositionSec: Double? = null
    ): List<EsSample> {
        if (disabled) return emptyList()
        if (videoDiscontinuity && buffer.isEmpty()) {
            shift = null
            expectedTime = null
            firstTake = true
            audioUnwrapper.reset()
        } else if (buffer.isNotEmpty()) {
            val firstDts = buffer.first().dts
            val lastDts = buffer.last().dts
            val unannouncedJump = firstDts > end + MAX_TIMELINE_DIFF * 3 || lastDts < start - MAX_TIMELINE_DIFF * 3
            val discontinuedMismatch = videoDiscontinuity && (lastDts < start - MAX_TIMELINE_DIFF || firstDts > end + MAX_TIMELINE_DIFF)
            if (unannouncedJump || discontinuedMismatch) {
                buffer.clear()
                shift = null
                expectedTime = null
                firstTake = true
                audioUnwrapper.reset()
            }
        }
        try {
            var liveWaits = 0
            while (!cancelled.get() && (buffer.lastOrNull()?.dts ?: Long.MIN_VALUE) < end) {
                when (loadNext(start, videoPositionSec)) {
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

    private fun loadNext(videoStart: Long, videoPositionSec: Double?): Load {
        refill()
        if (inFlight.isEmpty()) {
            if (!playlist.isLive) return Load.END
            // Vivo: el audio todavía no publicó el segmento que hace falta
            val waitStepMs = if (lowLatency) {
                LOW_LATENCY_AUDIO_WAIT_MS
            } else {
                (playlist.targetDurationSec * 500).toLong().coerceIn(500, MAX_LIVE_WAIT_STEP_MS)
            }
            Thread.sleep(waitStepMs)
            val updated = reload()
            if (updated == null) {
                if (++consecutiveReloadFailures >= MAX_LIVE_RELOAD_FAILURES) {
                    disable("el playlist del audio en vivo dejó de responder")
                    return Load.END
                }
                return Load.WAITING
            }
            consecutiveReloadFailures = 0
            val newest = updated.segments.lastOrNull()?.sequence
            if (newest != null && newest < nextSeq - 1 - updated.segments.size) {
                Log.w(TAG, "El audio en vivo reinició la numeración ($newest < ${nextSeq - 1}), sigo desde el final")
                nextSeq = liveAudioStart(updated)
                buffer.clear()
                shift = null
                expectedTime = null
                firstTake = true
                audioUnwrapper.reset()
                playlist = updated
                refill()
                return if (inFlight.isEmpty()) Load.WAITING else Load.LOADED
            }
            playlist = updated
            val maxIdle = if (lowLatency) LOW_LATENCY_MAX_AUDIO_IDLE_RELOADS else MAX_LIVE_IDLE_RELOADS
            if (playlist.segments.none { it.sequence >= nextSeq } && ++consecutiveIdleReloads >= maxIdle) {
                disable("el playlist del audio en vivo dejó de actualizarse")
                return Load.END
            }
            return Load.WAITING
        }
        val (segment, download) = inFlight.removeFirst()
        val data = try { download.get() } catch (e: ExecutionException) { null }
        refill()
        if (data == null) {
            // Segmento de audio perdido: si se cortó el servidor por completo, deshabilita para no trabar el video
            if (++consecutiveFetchFailures >= MAX_CONSECUTIVE_FETCH_FAILURES) {
                disable("el servidor del audio dejó de responder")
                return Load.END
            }
            expectedTime = expectedTime?.plus((segment.durationSec * 90_000).toLong())
            return Load.LOADED
        }
        consecutiveFetchFailures = 0
        consecutiveIdleReloads = 0
        if (segment.discontinuity) {
            shift = null
            expectedTime = null
            audioUnwrapper.reset()
            defaultDemuxer?.resetTimeline(resetDts = true)
            initDemuxers.values.forEach { it.resetTimeline(resetDts = true) }
        }
        val segDemuxer = segment.initMap?.let { map ->
            initDemuxers[map]
                ?: loadInit?.invoke(map)?.let { Fmp4Demuxer(it, convertible) }?.also { initDemuxers[map] = it }
                ?: defaultDemuxer
        } ?: defaultDemuxer
        val looksTs = data.size >= 188 && data[0] == 0x47.toByte() && (data.size < 376 || data[188] == 0x47.toByte())
        val demuxed = when {
            segDemuxer != null && !looksTs -> segDemuxer.demux(data)
            looksTs -> TsDemuxer.demux(data).let { Demuxed(it.tracks, audioUnwrapper.unwrap(it.samples)) }
            PackedAudio.looksLikePackedAudio(data) -> PackedAudio.demux(data, expectedTime ?: videoStart)
            else -> TsDemuxer.demux(data).takeIf { it.samples.isNotEmpty() }
                ?.let { Demuxed(it.tracks, audioUnwrapper.unwrap(it.samples)) }
                ?: throw UnsupportedMediaException("formato de audio desconocido")
        }
        // Una sola pista de audio: la primera (o la del mismo formato que la que ya se venía usando);
        // si tras una discontinuidad cambia el códec de audio, se actualiza para no silenciar el resto.
        val audioTracks = demuxed.tracks.filter { it.kind == EsKind.AUDIO }
        val previousTrack = track
        val chosen = previousTrack?.let { t -> audioTracks.firstOrNull { it.sameFormat(t) } }
            ?: audioTracks.firstOrNull()
            ?: return Load.LOADED
        val stable = if (previousTrack == null || (segment.discontinuity && !chosen.sameFormat(previousTrack))) {
            chosen.also { track = it }
        } else {
            previousTrack
        }
        val samples = demuxed.samples.filter { it.track === chosen }
        if (samples.isEmpty()) return Load.LOADED
        val existingShift = shift
        val timelineThreshold = maxOf(MAX_TIMELINE_DIFF, (segment.durationSec * 4 * 90_000).toLong())
        if (existingShift != null && abs(videoStart - (samples.first().dts + existingShift)) > timelineThreshold * 3) {
            Log.w(TAG, "Salto inesperado en línea temporal del audio: se recalibra")
            shift = null
            firstTake = true
        }
        val currentShift = shift
        val refVideoSec = videoPositionSec ?: videoStartSec
        val correction = if (currentShift != null) {
            currentShift
        } else if (mixedContainers && !playlist.isLive) {
            val audioSegSec = playlist.segments.takeWhile { it.sequence < segment.sequence }.sumOf { it.durationSec }
            val expectedAudioDts = videoStart + ((audioSegSec - refVideoSec) * 90_000).toLong()
            (expectedAudioDts - samples.first().dts).also {
                Log.d(TAG, "Alineación de contenedores mixtos (${it / 90} ms)")
                shift = it
            }
        } else {
            val diff = videoStart - samples.first().dts
            val threshold = if (segment.discontinuity) minOf(MAX_TIMELINE_DIFF, (segment.durationSec * 2 * 90_000).toLong()) else timelineThreshold
            (if (abs(diff) > threshold) diff.also { Log.w(TAG, "El audio usa otra línea de tiempo (${diff / 90} ms): se corrige") } else 0L)
                .also { shift = it }
        }
        for (s in samples) buffer.addLast(EsSample(stable, s.pts + correction, s.dts + correction, true, s.data))
        expectedTime = samples.last().dts + (samples.last().dts - samples.first().dts) / samples.size.coerceAtLeast(1)
        return Load.LOADED
    }

    private fun liveAudioStart(pl: HlsMediaPlaylist): Long =
        pl.segments.getOrNull(HlsStreamer.liveEdgeIndex(pl, lowLatency))?.sequence
            ?: pl.segments.firstOrNull()?.sequence
            ?: pl.mediaSequence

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
        private const val MAX_LIVE_WAITS = 2
        private const val MAX_LIVE_WAIT_STEP_MS = 1_500L
        private const val LOW_LATENCY_AUDIO_WAIT_MS = 350L
        private const val LOW_LATENCY_MAX_AUDIO_IDLE_RELOADS = 80
        private const val MAX_LIVE_RELOAD_FAILURES = 6
        private const val MAX_LIVE_IDLE_RELOADS = 10
        private const val MAX_CONSECUTIVE_FETCH_FAILURES = 8

        /**
         * Segmento de audio desde el que arrancar para acompañar al video que empieza en
         * [videoStartSec] (VOD) o a [videoFromEndSec] del final (vivo). En modo normal se arranca
         * un poco antes; en [lowLatency] se apunta directo al segmento equivalente al borde en vivo.
         */
        fun startSequence(
            audio: HlsMediaPlaylist,
            videoStartSec: Double,
            videoFromEndSec: Double,
            lowLatency: Boolean = false
        ): Long {
            val segments = audio.segments
            if (segments.isEmpty()) return audio.mediaSequence
            if (!audio.isLive) return HlsStreamer.segmentAt(audio, videoStartSec)?.sequence ?: segments.first().sequence
            var fromEnd = 0.0
            for (segment in segments.asReversed()) {
                fromEnd += segment.durationSec
                val target = if (lowLatency) {
                    (videoFromEndSec - 0.15).coerceAtLeast(0.0)
                } else {
                    // Margen acotado (hasta medio segmento o 2 s): evita retroceder 2 segmentos enteros
                    // cuando las duraciones de AAC varían unos milisegundos respecto al video (5.995 vs 6.016 s).
                    videoFromEndSec + minOf(segment.durationSec * 0.5, 2.0)
                }
                if (fromEnd >= target) return segment.sequence
            }
            return segments.first().sequence
        }
    }
}

/**
 * Convierte timestamps MPEG-TS de 33 bits a ticks lineales crecientes de 64 bits sin romper
 * el orden de cuadros en segmentos o transiciones que cruzan 2^33 - 1 -> 0.
 */
private class TsUnwrapper {
    private var lastEnd: Long? = null

    fun unwrap(samples: List<EsSample>): List<EsSample> {
        if (samples.isEmpty()) return samples
        var segBase = samples.first().dts and WRAP
        for (s in samples) {
            val d = s.dts and WRAP
            if (wrapped33(d - segBase) < 0L) segBase = d
        }
        val rel = ArrayList<EsSample>(samples.size)
        var segMaxDts = Long.MIN_VALUE
        for (s in samples) {
            val d = s.dts and WRAP
            val relDts = segBase + wrapped33(d - segBase)
            val dtsDeltaPts = wrapped33((s.pts and WRAP) - d).coerceAtLeast(0L)
            if (relDts > segMaxDts) segMaxDts = relDts
            rel += EsSample(s.track, relDts + dtsDeltaPts, relDts, s.keyframe, s.data)
        }
        val prev = lastEnd
        val epoch = if (prev == null) {
            0L
        } else {
            val baseEpoch = (prev ushr 33) shl 33
            val prevMod = prev and WRAP
            val diffMod = wrapped33(segBase - prevMod)
            if (diffMod in -MAX_UNWRAP_BACK..MAX_UNWRAP_FWD) {
                when {
                    segBase + HALF_RANGE < prevMod -> baseEpoch + WRAP_MODULO
                    segBase - HALF_RANGE > prevMod -> (baseEpoch - WRAP_MODULO).coerceAtLeast(0L)
                    else -> baseEpoch
                }
            } else {
                0L
            }
        }
        lastEnd = epoch + segMaxDts
        return if (epoch == 0L && rel.indices.all { i -> rel[i].dts == samples[i].dts && rel[i].pts == samples[i].pts }) {
            rel
        } else {
            rel.map { EsSample(it.track, epoch + it.pts, epoch + it.dts, it.keyframe, it.data) }
        }
    }

    fun reset() {
        lastEnd = null
    }

    companion object {
        private const val WRAP_MODULO = 1L shl 33
        private const val WRAP = WRAP_MODULO - 1
        private const val HALF_RANGE = 1L shl 32
        private const val MAX_UNWRAP_BACK = 10L * 90_000L
        private const val MAX_UNWRAP_FWD = 60L * 90_000L

        private fun wrapped33(delta: Long): Long = when {
            delta > HALF_RANGE -> delta - WRAP_MODULO
            delta < -HALF_RANGE -> delta + WRAP_MODULO
            else -> delta
        }
    }
}
