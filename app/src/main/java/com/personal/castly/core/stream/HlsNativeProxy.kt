package com.personal.castly.core.stream

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

/**
 * Proxy HLS nativo (`.m3u8` + segmentos desencriptados) para navegadores sin MSE que soportan HLS
 * de forma nativa (como Safari en iPhone/iPad). Inyecta headers/cookies desde el teléfono sin
 * exponer la URL origen al navegador.
 */
object HlsNativeProxy {

    sealed class Route {
        data object Master : Route()
        data object VideoPlaylist : Route()
        data object AudioPlaylist : Route()
        data class VideoSegment(val sequence: Long, val ext: String) : Route()
        data class AudioSegment(val sequence: Long, val ext: String) : Route()
        data class InitSegment(val key: String) : Route()
    }

    data class InitKey(val url: String, val rangeStart: Long?, val rangeEnd: Long?)

    /** Índices por sesión para mapear rutas cortas (`/seg_<seq>.ts`, `/init_<id>.mp4`) al segmento real. */
    class State {
        val videoSegments = ConcurrentHashMap<Long, HlsSegment>()
        val audioSegments = ConcurrentHashMap<Long, HlsSegment>()
        val initMaps = ConcurrentHashMap<String, HlsInitMap>()
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        private val initIds = ConcurrentHashMap<InitKey, String>()
        private val nextInitId = AtomicInteger()
        private val video = Numbering()
        private val audio = Numbering()

        internal fun numbering(isAudio: Boolean) = if (isAudio) audio else video

        fun registerInit(map: HlsInitMap): String {
            val key = InitKey(map.url, map.byteRange?.first, map.byteRange?.last)
            return initIds.computeIfAbsent(key) {
                val id = nextInitId.incrementAndGet().toString()
                initMaps[id] = map
                id
            }
        }
    }

    /**
     * Un DASH en vivo identifica los segmentos por su hora, no por un contador. En HLS el número tiene
     * que subir de a uno: con saltos de miles, el reproductor cree que se quedó atrás.
     */
    internal class Numbering {
        private val numbers = HashMap<Long, Long>()
        private var next = Long.MIN_VALUE

        @Synchronized
        fun of(segments: List<HlsSegment>): List<Long> {
            // Arranca en el número de origen: con un contador común queda igual, y nunca retrocede
            if (next == Long.MIN_VALUE) next = segments.firstOrNull()?.sequence ?: return emptyList()
            val visible = segments.map { seg -> numbers.getOrPut(seg.sequence) { next++ } }
            val oldest = visible.minOrNull() ?: return visible
            numbers.values.removeAll { it < oldest - KEPT_BEHIND }
            return visible
        }
    }

    /** Segmentos que ya salieron del playlist en vivo y se siguen entregando, por si la TV viene atrasada. */
    private const val KEPT_BEHIND = 60L

    private val VIDEO_SEG_REGEX = Regex("""^seg_(\d+)\.([a-z0-9]{1,5})$""")
    private val AUDIO_SEG_REGEX = Regex("""^aseg_(\d+)\.([a-z0-9]{1,5})$""")
    private val INIT_REGEX = Regex("""^init_([A-Za-z0-9]+)\.mp4$""")

    fun parseRoute(fileName: String): Route? = when (fileName) {
        "playlist.m3u8" -> Route.Master
        "video.m3u8" -> Route.VideoPlaylist
        "audio.m3u8" -> Route.AudioPlaylist
        else -> {
            VIDEO_SEG_REGEX.matchEntire(fileName)?.let { m ->
                m.groupValues[1].toLongOrNull()?.let { seq -> Route.VideoSegment(seq, m.groupValues[2]) }
            } ?: AUDIO_SEG_REGEX.matchEntire(fileName)?.let { m ->
                m.groupValues[1].toLongOrNull()?.let { seq -> Route.AudioSegment(seq, m.groupValues[2]) }
            } ?: INIT_REGEX.matchEntire(fileName)?.let { m ->
                Route.InitSegment(m.groupValues[1])
            }
        }
    }

    fun renderMaster(prepared: HlsStreamer.Prepared): String = buildString {
        val bandwidth = (prepared.variant?.bandwidth ?: DEFAULT_BANDWIDTH).coerceAtLeast(100_000L)
        append("#EXTM3U\n")
        append("#EXT-X-VERSION:6\n")
        append("#EXT-X-INDEPENDENT-SEGMENTS\n")
        if (prepared.audio != null) {
            append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n")
            append("#EXT-X-STREAM-INF:BANDWIDTH=").append(bandwidth).append(",AUDIO=\"audio\"\n")
        } else {
            append("#EXT-X-STREAM-INF:BANDWIDTH=").append(bandwidth).append('\n')
        }
        append("video.m3u8\n")
    }

    fun renderMedia(
        playlist: HlsMediaPlaylist,
        startOffsetSec: Double,
        isAudio: Boolean,
        state: State
    ): String {
        val visible = if (!playlist.isLive && startOffsetSec > 0.0) {
            val firstSeq = HlsStreamer.segmentAt(playlist, startOffsetSec)?.sequence ?: playlist.mediaSequence
            playlist.segments.dropWhile { it.sequence < firstSeq }.ifEmpty { playlist.segments }
        } else {
            playlist.segments
        }
        val segMap = if (isAudio) state.audioSegments else state.videoSegments
        val prefix = if (isAudio) "aseg_" else "seg_"
        val hasFmp4 = playlist.initSegmentUrl != null || visible.any { it.initMap != null }
        val maxDuration = maxOf(
            ceil(playlist.targetDurationSec),
            visible.maxOfOrNull { ceil(it.durationSec) } ?: 1.0
        ).toInt().coerceAtLeast(1)

        val numbers = if (playlist.isLive) state.numbering(isAudio).of(visible) else visible.map { it.sequence }
        // Un vivo de horas suma miles de segmentos que la TV ya no puede pedir
        if (playlist.isLive) numbers.minOrNull()?.let { oldest -> segMap.keys.removeAll { it < oldest - KEPT_BEHIND } }

        return buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:").append(if (hasFmp4) 7 else 3).append('\n')
            append("#EXT-X-TARGETDURATION:").append(maxDuration).append('\n')
            if (!playlist.isLive) append("#EXT-X-PLAYLIST-TYPE:VOD\n")
            append("#EXT-X-MEDIA-SEQUENCE:").append(numbers.firstOrNull() ?: playlist.mediaSequence).append('\n')

            var currentInit: InitKey? = null
            val defaultMap = playlist.initSegmentUrl?.let { HlsInitMap(it, playlist.initByteRange) }
            for ((i, seg) in visible.withIndex()) {
                segMap[numbers[i]] = seg
                if (seg.discontinuity) append("#EXT-X-DISCONTINUITY\n")
                val effectiveMap = seg.initMap ?: defaultMap
                if (effectiveMap != null) {
                    val mapKey = InitKey(effectiveMap.url, effectiveMap.byteRange?.first, effectiveMap.byteRange?.last)
                    if (mapKey != currentInit) {
                        val token = state.registerInit(effectiveMap)
                        append("#EXT-X-MAP:URI=\"init_").append(token).append(".mp4\"\n")
                        currentInit = mapKey
                    }
                }
                val ext = segmentExtension(seg, effectiveMap != null || playlist.isFragmentedMp4, isAudio)
                append("#EXTINF:").append(String.format(Locale.ROOT, "%.3f", seg.durationSec.coerceAtLeast(0.001))).append(",\n")
                append(prefix).append(numbers[i]).append('.').append(ext).append('\n')
            }
            if (!playlist.isLive) append("#EXT-X-ENDLIST\n")
        }
    }

    fun mimeForSegmentExtension(ext: String, isAudio: Boolean = false): String = when (ext.lowercase(Locale.ROOT)) {
        "m4s", "mp4" -> if (isAudio) "audio/mp4" else "video/mp4"
        "aac" -> "audio/aac"
        "mp3" -> "audio/mpeg"
        else -> "video/mp2t"
    }

    private fun segmentExtension(segment: HlsSegment, isFmp4: Boolean, isAudio: Boolean): String {
        if (isFmp4) return "m4s"
        if (isAudio) {
            val rawExt = segment.url.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (rawExt == "aac" || rawExt == "mp3") return rawExt
        }
        return "ts"
    }

    private const val DEFAULT_BANDWIDTH = 2_500_000L
}
