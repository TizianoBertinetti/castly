package com.personal.castly.core.stream.remux

import com.personal.castly.core.stream.convert.CodecConfig
import java.io.ByteArrayOutputStream

/**
 * Lee MP4 fragmentado (CMAF, el de los HLS con EXT-X-MAP y los videos de YouTube en alta calidad):
 * del init saca las pistas (códec, escala de tiempo, SPS/PPS) y de cada fragmento (moof + mdat)
 * los cuadros, ya pasados a lo que espera un MPEG-TS (H.264/HEVC en Annex B, AAC con ADTS).
 *
 * Con estado: si un fragmento no trae tfdt, sigue desde donde terminó el anterior de esa pista.
 */
class Fmp4Demuxer(
    init: ByteArray,
    /** El celular va a convertir lo que no entra en un MPEG-TS (AV1, VP9, Opus): esas pistas también se leen. */
    private val convertible: Boolean = false,
    /** Lo mismo solo para el sonido (Opus), cuando la imagen va como viene. */
    private val convertibleAudio: Boolean = convertible
) {

    private class Track(
        val id: Int,
        val es: EsTrack,
        val timescale: Long,
        /** Media time de la primera entrada del edit list (el retraso de los B-frames o del priming del AAC). */
        val editShift: Long,
        val nalLengthSize: Int,
        /** SPS/PPS (y VPS en HEVC) en Annex B, para ponerlos delante de cada keyframe. */
        val parameterSets: ByteArray,
        val adts: AdtsConfig?,
        var defaultDuration: Long = 0,
        var defaultSize: Int = 0,
        var defaultFlags: Int = 0,
        var nextDts: Long = 0,
        var ctoShift: Long = 0L,
        var hasEmitted: Boolean = false,
        var lastEmittedDts90k: Long = Long.MIN_VALUE
    )

    class AdtsConfig(val profile: Int, val frequencyIndex: Int, val channels: Int) {
        fun header(frameLength: Int): ByteArray {
            val length = frameLength + 7
            return byteArrayOf(
                0xFF.toByte(), 0xF1.toByte(),
                (((profile - 1) shl 6) or (frequencyIndex shl 2) or (channels shr 2)).toByte(),
                (((channels and 3) shl 6) or (length shr 11)).toByte(),
                (length shr 3).toByte(),
                (((length and 7) shl 5) or 0x1F).toByte(),
                0xFC.toByte()
            )
        }
    }

    private val tracks: Map<Int, Track>

    val esTracks: List<EsTrack> get() = tracks.values.map { it.es }

    /** Limpia cotas de DTS/CTO acumuladas para re-anclar tras una discontinuidad que reinicia `tfdt`. */
    fun resetTimeline(resetDts: Boolean = false) {
        for (track in tracks.values) {
            track.ctoShift = 0L
            track.hasEmitted = false
            track.lastEmittedDts90k = Long.MIN_VALUE
            if (resetDts) track.nextDts = 0L
        }
    }

    init {
        val moov = Box.find(init, 0, init.size, "moov") ?: throw UnsupportedMediaException("el inicio del video (init) no tiene moov")
        val trex = HashMap<Int, IntArray>()
        Box.find(init, moov.body, moov.end, "mvex")?.let { mvex ->
            Box.children(init, mvex.body, mvex.end).filter { it.type == "trex" }.forEach { b ->
                if (b.body + 24 > b.end) return@forEach
                val p = b.body + 4
                trex[u32(init, p).toInt()] = intArrayOf(u32(init, p + 8).toInt(), u32(init, p + 12).toInt(), u32(init, p + 16).toInt())
            }
        }
        val parsed = LinkedHashMap<Int, Track>()
        var unsupported: String? = null
        var lostVideo = false
        for (trak in Box.children(init, moov.body, moov.end).filter { it.type == "trak" }) {
            val track = try {
                parseTrak(init, trak)
            } catch (e: UnsupportedMediaException) {
                if (!lostVideo) unsupported = e.message
                if (isVideo(init, trak)) lostVideo = true
                null
            } ?: continue
            trex[track.id]?.let { (duration, size, flags) ->
                track.defaultDuration = duration.toLong() and 0xFFFFFFFFL
                track.defaultSize = size
                track.defaultFlags = flags
            }
            parsed[track.id] = track
        }
        // Mandar solo el sonido dejaría la TV en negro sin decir por qué
        val onlySound = lostVideo && parsed.values.none { it.es.kind == EsKind.VIDEO }
        if (parsed.isEmpty() || onlySound) throw UnsupportedMediaException(unsupported ?: "el video no tiene pistas que se puedan mandar al TV")
        tracks = parsed
    }

    private fun isVideo(init: ByteArray, trak: Box): Boolean {
        val mdia = Box.find(init, trak.body, trak.end, "mdia") ?: return false
        val hdlr = Box.find(init, mdia.body, mdia.end, "hdlr") ?: return false
        return hdlr.body + 12 <= hdlr.end && String(init, hdlr.body + 8, 4, Charsets.US_ASCII) == "vide"
    }

    /** Los cuadros de un segmento (uno o más pares moof + mdat). */
    fun demux(data: ByteArray): Demuxed {
        val samples = ArrayList<EsSample>()
        for (moof in Box.children(data, 0, data.size).filter { it.type == "moof" }) {
            val mdat = Box.children(data, moof.end, data.size).firstOrNull { it.type == "mdat" }
            for (traf in Box.children(data, moof.body, moof.end).filter { it.type == "traf" }) {
                readTraf(data, moof, mdat, traf, samples)
            }
        }
        // Cada pista viene en orden; se mezclan por DTS para el TS
        samples.sortWith(compareBy<EsSample> { it.dts }.thenBy { if (it.track.kind == EsKind.VIDEO) 0 else 1 })
        return Demuxed(esTracks, samples)
    }

    private fun readTraf(d: ByteArray, moof: Box, mdat: Box?, traf: Box, out: MutableList<EsSample>) {
        val tfhd = Box.find(d, traf.body, traf.end, "tfhd") ?: return
        if (tfhd.body + 8 > tfhd.end) return
        val tfhdFlags = u32(d, tfhd.body).toInt() and 0xFFFFFF
        val hasBaseOffset = tfhdFlags and 0x1 != 0
        val defaultBaseIsMoof = tfhdFlags and 0x020000 != 0
        var p = tfhd.body + 4
        val track = tracks[u32(d, p).toInt()] ?: return
        p += 4
        var base = moof.start.toLong()
        if (hasBaseOffset) {
            if (p + 8 > tfhd.end) return
            base = u64(d, p); p += 8
        }
        if (tfhdFlags and 0x2 != 0) {
            if (p + 4 > tfhd.end) return
            p += 4
        }
        var defaultDuration = track.defaultDuration
        var defaultSize = track.defaultSize
        var defaultFlags = track.defaultFlags
        if (tfhdFlags and 0x8 != 0) {
            if (p + 4 > tfhd.end) return
            defaultDuration = u32(d, p); p += 4
        }
        if (tfhdFlags and 0x10 != 0) {
            if (p + 4 > tfhd.end) return
            defaultSize = u32(d, p).toInt(); p += 4
        }
        if (tfhdFlags and 0x20 != 0) {
            if (p + 4 > tfhd.end) return
            defaultFlags = u32(d, p).toInt()
        }

        Box.find(d, traf.body, traf.end, "tfdt")?.let { tfdt ->
            if (tfdt.body + 4 > tfdt.end) return@let
            val version = d[tfdt.body].toInt() and 0xFF
            val need = if (version == 1) 12 else 8
            if (tfdt.body + need > tfdt.end) return@let
            track.nextDts = if (version == 1) u64(d, tfdt.body + 4) else u32(d, tfdt.body + 4)
        }
        var fallbackOffset = mdat?.body ?: moof.end
        for (trun in Box.children(d, traf.body, traf.end).filter { it.type == "trun" }) {
            if (trun.body + 8 > trun.end) continue
            val version = d[trun.body].toInt() and 0xFF
            val flags = u32(d, trun.body).toInt() and 0xFFFFFF
            var q = trun.body + 4
            val rawCount = u32(d, q); q += 4
            if (rawCount <= 0L) continue
            val dataOffset = if (flags and 0x1 != 0) {
                if (q + 4 > trun.end) continue
                s32(d, q).also { q += 4 }
            } else null
            val firstFlags = if (flags and 0x4 != 0) {
                if (q + 4 > trun.end) continue
                u32(d, q).toInt().also { q += 4 }
            } else null
            if (flags and 0x200 == 0 && defaultSize <= 0) continue
            val entryBytes = (if (flags and 0x100 != 0) 4 else 0) +
                (if (flags and 0x200 != 0) 4 else 0) +
                (if (flags and 0x400 != 0) 4 else 0) +
                (if (flags and 0x800 != 0) 4 else 0)
            val maxByTable = if (entryBytes > 0) (trun.end - q).coerceAtLeast(0) / entryBytes else MAX_TRUN_SAMPLES
            val count = minOf(rawCount, maxByTable.toLong(), MAX_TRUN_SAMPLES.toLong()).toInt()
            if (count <= 0) continue

            var scan = q
            var trunBytes = 0L
            var minCto = 0L
            for (n in 0 until count) {
                if (flags and 0x100 != 0) scan += 4
                val sz = if (flags and 0x200 != 0) u32(d, scan).toInt().also { scan += 4 } else defaultSize
                if (sz > 0) trunBytes += sz
                if (flags and 0x400 != 0) scan += 4
                if (flags and 0x800 != 0) {
                    if (version != 0) minCto = minOf(minCto, s32(d, scan).toLong())
                    scan += 4
                }
            }
            if (minCto < 0L && -minCto > track.ctoShift) track.ctoShift = -minCto

            var offset = if (mdat != null) {
                val mdatStart = mdat.body.toLong()
                val mdatEnd = mdat.end.toLong()
                if (dataOffset != null) {
                    val moofCandidate = moof.start.toLong() + dataOffset
                    val rawCandidate = base + dataOffset
                    if (!hasBaseOffset || defaultBaseIsMoof) {
                        if (moofCandidate in 0L..d.size.toLong()) moofCandidate else fallbackOffset.toLong()
                    } else {
                        when {
                            moofCandidate in mdatStart..mdatEnd && moofCandidate + trunBytes <= mdatEnd -> moofCandidate
                            rawCandidate in mdatStart..mdatEnd && rawCandidate + trunBytes <= mdatEnd -> rawCandidate
                            moofCandidate in mdatStart..mdatEnd -> moofCandidate
                            rawCandidate in mdatStart..mdatEnd -> rawCandidate
                            else -> fallbackOffset.toLong()
                        }
                    }
                } else {
                    if (hasBaseOffset && !defaultBaseIsMoof && base in mdatStart..mdatEnd && base + trunBytes <= mdatEnd) base
                    else fallbackOffset.toLong()
                }
            } else {
                val safeBase = if (hasBaseOffset && (base < 0 || base > d.size)) moof.start.toLong() else base
                val candidate = if (dataOffset != null) safeBase + dataOffset else fallbackOffset.toLong()
                if (candidate in 0L..d.size.toLong()) candidate else fallbackOffset.toLong()
            }

            for (n in 0 until count) {
                val duration = if (flags and 0x100 != 0) u32(d, q).also { q += 4 } else defaultDuration
                val size = if (flags and 0x200 != 0) u32(d, q).toInt().also { q += 4 } else defaultSize
                val sampleFlags = if (flags and 0x400 != 0) u32(d, q).toInt().also { q += 4 } else if (n == 0 && firstFlags != null) firstFlags else defaultFlags
                val cto = if (flags and 0x800 != 0) (if (version == 0) u32(d, q) else s32(d, q).toLong()).also { q += 4 } else 0L
                if (size < 0 || offset < 0L || offset > d.size.toLong() || size.toLong() > d.size.toLong() - offset) break
                val dts = track.nextDts
                track.nextDts += duration
                val start = offset.toInt()
                offset += size
                if (size == 0) continue
                val keyframe = track.es.kind == EsKind.AUDIO || (sampleFlags shr 16) and 0x1 == 0
                val payload = convert(track, d, start, size, keyframe) ?: continue
                var dts90k = to90k(track, dts - track.ctoShift)
                if (track.hasEmitted && dts90k < track.lastEmittedDts90k) dts90k = track.lastEmittedDts90k
                val pts90k = maxOf(to90k(track, dts + cto), dts90k)
                track.hasEmitted = true
                track.lastEmittedDts90k = dts90k
                out += EsSample(track.es, pts90k, dts90k, keyframe, payload)
            }
            fallbackOffset = offset.coerceIn(0L, d.size.toLong()).toInt()
        }
    }

    private fun to90k(track: Track, t: Long): Long = BASE_OFFSET + scaleTo90k(t - track.editShift, track.timescale)

    private fun convert(track: Track, d: ByteArray, start: Int, size: Int, keyframe: Boolean): ByteArray? {
        if (start < 0 || size <= 0 || start > d.size - size) return null
        val es = track.es
        if (track.adts != null) return track.adts.header(size) + d.copyOfRange(start, start + size)
        if (es.kind == EsKind.AUDIO || es.streamType == EsTrack.STREAM_NEEDS_CONVERSION) return d.copyOfRange(start, start + size)
        if (track.nalLengthSize !in 1..4) return null
        // Video: largo + NAL -> 00 00 00 01 + NAL, con delimitador y, en keyframes, los parámetros
        val out = ByteArrayOutputStream(size + track.parameterSets.size + 16)
        val nals = ArrayList<IntArray>()
        var p = start
        val end = start + size
        while (p <= end - track.nalLengthSize) {
            var length = 0
            for (k in 0 until track.nalLengthSize) length = (length shl 8) or (d[p + k].toInt() and 0xFF)
            p += track.nalLengthSize
            if (length <= 0 || length > end - p) break
            nals += intArrayOf(p, length)
            p += length
        }
        if (nals.isEmpty()) return null
        val types = nals.map { Nal.type(es.streamType, d[it[0]].toInt() and 0xFF) }
        if (!Nal.isAud(es.streamType, types.first())) out.write(Nal.aud(es.streamType))
        val hasParameters = types.any { Nal.isParameterSet(es.streamType, it) }
        var wroteParameters = false
        for ((index, nal) in nals.withIndex()) {
            // Los parámetros van después del delimitador y antes del primer cuadro
            if (keyframe && !hasParameters && !wroteParameters && !Nal.isAud(es.streamType, types[index])) {
                out.write(track.parameterSets)
                wroteParameters = true
            }
            out.write(START_CODE)
            out.write(d, nal[0], nal[1])
        }
        return out.toByteArray()
    }

    private fun parseTrak(d: ByteArray, trak: Box): Track? {
        val tkhd = Box.find(d, trak.body, trak.end, "tkhd") ?: return null
        if (tkhd.body >= tkhd.end) return null
        val idOff = tkhd.body + if ((d[tkhd.body].toInt() and 0xFF) == 1) 20 else 12
        if (idOff + 4 > tkhd.end) return null
        val id = u32(d, idOff).toInt()
        val mdia = Box.find(d, trak.body, trak.end, "mdia") ?: return null
        val mdhd = Box.find(d, mdia.body, mdia.end, "mdhd") ?: return null
        if (mdhd.body >= mdhd.end) return null
        val tsOff = mdhd.body + if ((d[mdhd.body].toInt() and 0xFF) == 1) 20 else 12
        if (tsOff + 4 > mdhd.end) return null
        val timescale = u32(d, tsOff).takeIf { it > 0 } ?: return null
        val hdlr = Box.find(d, mdia.body, mdia.end, "hdlr") ?: return null
        if (hdlr.body + 12 > hdlr.end) return null
        val handler = String(d, hdlr.body + 8, 4, Charsets.ISO_8859_1)
        if (handler != "vide" && handler != "soun") return null
        val stbl = Box.path(d, mdia, "minf", "stbl") ?: return null
        val stsd = Box.find(d, stbl.body, stbl.end, "stsd") ?: return null
        if (stsd.body + 8 > stsd.end) return null
        val entry = Box.children(d, stsd.body + 8, stsd.end).firstOrNull() ?: return null
        val editShift = Box.path(d, trak, "edts", "elst")?.let { elst ->
            if (elst.body + 8 > elst.end) return@let 0L
            val version = d[elst.body].toInt() and 0xFF
            val entrySize = if (version == 1) 20 else 12
            var p = elst.body + 8
            val rawCount = u32(d, elst.body + 4)
            val maxCount = (elst.end - p).coerceAtLeast(0) / entrySize
            val count = minOf(rawCount, maxCount.toLong()).toInt()
            var shift = 0L
            for (n in 0 until count) {
                val mediaTime = if (version == 1) u64(d, p + 8) else s32(d, p + 4).toLong()
                p += entrySize
                if (mediaTime >= 0) { shift = mediaTime; break }
            }
            shift
        } ?: 0L

        return when (entry.type) {
            "avc1", "avc3" -> {
                if (entry.body + 78 > entry.end) throw UnsupportedMediaException("H.264 malformado")
                val avcC = Box.find(d, entry.body + 78, entry.end, "avcC") ?: throw UnsupportedMediaException("H.264 sin avcC")
                val (lengthSize, sets) = parseAvcC(d, avcC.body, avcC.end)
                Track(id, EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264), timescale, editShift, lengthSize, sets, null)
            }
            "hvc1", "hev1" -> {
                if (entry.body + 78 > entry.end) throw UnsupportedMediaException("HEVC malformado")
                val hvcC = Box.find(d, entry.body + 78, entry.end, "hvcC") ?: throw UnsupportedMediaException("HEVC sin hvcC")
                val (lengthSize, sets) = parseHvcC(d, hvcC.body, hvcC.end)
                Track(id, EsTrack(EsKind.VIDEO, EsTrack.STREAM_HEVC), timescale, editShift, lengthSize, sets, null)
            }
            "mp4a" -> {
                if (entry.body + 28 > entry.end) throw UnsupportedMediaException("AAC malformado")
                val version = ((d[entry.body + 8].toInt() and 0xFF) shl 8) or (d[entry.body + 9].toInt() and 0xFF)
                val childStart = entry.body + 28 + when (version) { 1 -> 16; 2 -> 36; else -> 0 }
                if (childStart > entry.end) throw UnsupportedMediaException("AAC malformado")
                val esds = Box.find(d, childStart, entry.end, "esds")
                    ?: Box.find(d, childStart, entry.end, "wave")?.let { Box.find(d, it.body, it.end, "esds") }
                    ?: throw UnsupportedMediaException("AAC sin esds")
                if (esds.body + 4 > esds.end) throw UnsupportedMediaException("AAC sin esds")
                val (objectType, config) = parseEsds(d, esds.body + 4, esds.end)
                when (objectType) {
                    0x40, 0x66, 0x67, 0x68 -> {
                        val adts = adtsConfig(config ?: throw UnsupportedMediaException("AAC sin configuración"))
                        Track(id, EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC), timescale, editShift, 0, ByteArray(0), adts)
                    }
                    0x69, 0x6B -> Track(id, EsTrack(EsKind.AUDIO, EsTrack.STREAM_MP3), timescale, editShift, 0, ByteArray(0), null)
                    else -> throw UnsupportedMediaException("audio no soportado (objectType $objectType)")
                }
            }
            "ac-3" -> Track(id, EsTrack(EsKind.AUDIO, EsTrack.STREAM_AC3), timescale, editShift, 0, ByteArray(0), null)
            "ec-3" -> Track(id, EsTrack(EsKind.AUDIO, EsTrack.STREAM_EAC3), timescale, editShift, 0, ByteArray(0), null)
            "av01", "vp09" -> {
                if (!convertible || entry.body + 78 > entry.end) throw notForTs(entry.type)
                val av1C = Box.find(d, entry.body + 78, entry.end, "av1C")
                val config = CodecConfig(
                    mime = if (entry.type == "av01") "video/av01" else "video/x-vnd.on2.vp9",
                    csd = listOfNotNull(av1C?.let { d.copyOfRange(it.body, it.end) }),
                    width = u16(d, entry.body + 24), height = u16(d, entry.body + 26)
                )
                Track(id, EsTrack(EsKind.VIDEO, EsTrack.STREAM_NEEDS_CONVERSION, config = config), timescale, editShift, 0, ByteArray(0), null)
            }
            "Opus" -> {
                val dOps = if (convertibleAudio && entry.body + 28 <= entry.end) Box.find(d, entry.body + 28, entry.end, "dOps") else null
                if (dOps == null || dOps.body + 11 > dOps.end) throw notForTs(entry.type)
                val channels = d[dOps.body + 1].toInt() and 0xFF
                val config = CodecConfig("audio/opus", opusConfig(d, dOps), sampleRate = 48_000, channels = channels)
                Track(id, EsTrack(EsKind.AUDIO, EsTrack.STREAM_NEEDS_CONVERSION, config = config), timescale, editShift, 0, ByteArray(0), null)
            }
            "encv", "enca" -> throw UnsupportedMediaException("el video está protegido con DRM y no se puede enviar al TV")
            else -> throw notForTs(entry.type)
        }
    }

    private fun notForTs(codec: String) = UnsupportedMediaException("el códec $codec no se puede mandar a un TV por DLNA")

    /** La caja dOps guarda lo mismo que la cabecera OpusHead, pero con los números al revés. */
    private fun opusConfig(d: ByteArray, dOps: Box): List<ByteArray> {
        val preSkip = u16(d, dOps.body + 2)
        val rest = d.copyOfRange(dOps.body + 10, dOps.end)
        val head = "OpusHead".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(1, d[dOps.body + 1], preSkip.toByte(), (preSkip shr 8).toByte()) +
            ByteArray(4) { d[dOps.body + 7 - it] } + byteArrayOf(d[dOps.body + 9], d[dOps.body + 8]) + rest
        fun nanos(value: Long) = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.nativeOrder()).putLong(value).array()
        return listOf(head, nanos(preSkip * 1_000_000_000L / 48_000), nanos(80_000_000L))
    }

    private fun parseAvcC(d: ByteArray, start: Int, end: Int): Pair<Int, ByteArray> {
        if (start + 6 > end) throw UnsupportedMediaException("avcC truncado")
        val lengthSize = (d[start + 4].toInt() and 0x3) + 1
        val out = ByteArrayOutputStream()
        var p = start + 5
        val sps = d[p++].toInt() and 0x1F
        repeat(sps) { p = copyParameter(d, p, end, out) }
        if (p < end) {
            val pps = d[p++].toInt() and 0xFF
            repeat(pps) { p = copyParameter(d, p, end, out) }
        }
        return lengthSize to out.toByteArray()
    }

    private fun parseHvcC(d: ByteArray, start: Int, end: Int): Pair<Int, ByteArray> {
        if (start + 23 > end) throw UnsupportedMediaException("hvcC truncado")
        val lengthSize = (d[start + 21].toInt() and 0x3) + 1
        val out = ByteArrayOutputStream()
        val arrays = d[start + 22].toInt() and 0xFF
        var p = start + 23
        repeat(arrays) {
            if (p + 3 > end) return lengthSize to out.toByteArray()
            val count = ((d[p + 1].toInt() and 0xFF) shl 8) or (d[p + 2].toInt() and 0xFF)
            p += 3
            repeat(count) { p = copyParameter(d, p, end, out) }
        }
        return lengthSize to out.toByteArray()
    }

    private fun copyParameter(d: ByteArray, p: Int, end: Int, out: ByteArrayOutputStream): Int {
        if (p + 2 > end) return end
        val length = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
        if (length > end - (p + 2)) return end
        out.write(START_CODE)
        out.write(d, p + 2, length)
        return p + 2 + length
    }

    /** objectTypeIndication y AudioSpecificConfig del ES_Descriptor. */
    private fun parseEsds(d: ByteArray, start: Int, end: Int): Pair<Int, ByteArray?> {
        var p = start
        var objectType = 0
        var config: ByteArray? = null
        fun readLength(): Int {
            var length = 0
            repeat(4) {
                if (p >= end) return -1
                val b = d[p++].toInt() and 0xFF
                length = (length shl 7) or (b and 0x7F)
                if (b and 0x80 == 0) return length
            }
            return length
        }
        while (p + 2 <= end) {
            val tag = d[p++].toInt() and 0xFF
            val length = readLength()
            if (length < 0) break
            when (tag) {
                0x03 -> {
                    if (p + 3 > end) break
                    val flags = d[p + 2].toInt() and 0xFF
                    p += 3
                    if (flags and 0x80 != 0) p += 2
                    if (flags and 0x40 != 0) {
                        if (p >= end) break
                        p += 1 + (d[p].toInt() and 0xFF)
                    }
                    if (flags and 0x20 != 0) p += 2
                    if (p > end) break
                }
                0x04 -> {
                    if (p + 13 > end) break
                    objectType = d[p].toInt() and 0xFF
                    p += 13
                }
                0x05 -> {
                    val copyEnd = minOf(p.toLong() + length, end.toLong()).toInt()
                    if (copyEnd <= p) break
                    config = d.copyOfRange(p, copyEnd)
                    p = copyEnd
                }
                else -> {
                    val next = minOf(p.toLong() + length, end.toLong()).toInt()
                    if (next < p || (length > 0 && next == p)) break
                    p = next
                }
            }
        }
        return objectType to config
    }

    companion object {
        private val START_CODE = byteArrayOf(0, 0, 0, 1)
        private const val MAX_TRUN_SAMPLES = 65_536
        /**
         * Todo se corre 10 s para que ningún tiempo quede negativo (el edit list puede restar).
         * Es el mismo corrimiento para todas las pistas: no cambia la sincronía.
         */
        const val BASE_OFFSET = 900_000L

        /** ADTS a partir del AudioSpecificConfig; HE-AAC se manda como AAC-LC (el TV agrega el SBR solo). */
        internal fun adtsConfig(config: ByteArray): AdtsConfig {
            val bits = BitReader(config)
            var objectType = bits.read(5)
            if (objectType == 31) objectType = 32 + bits.read(6)
            var frequencyIndex = bits.read(4)
            if (frequencyIndex == 15) { bits.read(24); frequencyIndex = 4 }
            val channels = bits.read(4).takeIf { it in 1..7 } ?: 2
            if (objectType == 5 || objectType == 29) objectType = 2
            if (objectType !in 1..4) objectType = 2
            return AdtsConfig(objectType, frequencyIndex, channels)
        }

        private fun u16(d: ByteArray, o: Int): Int = ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)

        private fun u32(d: ByteArray, o: Int): Long =
            ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
                ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)

        private fun s32(d: ByteArray, o: Int): Int = u32(d, o).toInt()

        private fun u64(d: ByteArray, o: Int): Long = (u32(d, o) shl 32) or u32(d, o + 4)

        /** Convierte ticks a 90 kHz sin overflow de Long en tfdt grandes (época Unix o timescale alto). */
        internal fun scaleTo90k(delta: Long, timescale: Long): Long {
            if (timescale <= 0L) return 0L
            val q = delta / timescale
            val r = delta % timescale
            return q * 90_000L + (r * 90_000L) / timescale
        }
    }

    private class BitReader(private val d: ByteArray) {
        private var bit = 0
        fun read(count: Int): Int {
            var value = 0
            repeat(count) {
                val byte = bit / 8
                val b = if (byte < d.size) (d[byte].toInt() shr (7 - bit % 8)) and 1 else 0
                value = (value shl 1) or b
                bit++
            }
            return value
        }
    }
}

/** Una caja MP4: dónde empieza, dónde arranca su contenido y dónde termina. */
internal class Box(val type: String, val start: Int, val body: Int, val end: Int) {
    companion object {
        fun children(d: ByteArray, from: Int, to: Int): List<Box> {
            val limit = minOf(to, d.size)
            if (from < 0 || from >= limit) return emptyList()
            val boxes = ArrayList<Box>()
            var p = from
            while (p + 8 <= limit) {
                var size = ((d[p].toLong() and 0xFF) shl 24) or ((d[p + 1].toLong() and 0xFF) shl 16) or
                    ((d[p + 2].toLong() and 0xFF) shl 8) or (d[p + 3].toLong() and 0xFF)
                val type = String(d, p + 4, 4, Charsets.ISO_8859_1)
                var header = 8
                if (size == 1L) {
                    if (p + 16 > limit) break
                    size = 0
                    for (k in 8 until 16) size = (size shl 8) or (d[p + k].toLong() and 0xFF)
                    header = 16
                } else if (size == 0L) {
                    size = (limit - p).toLong()
                }
                if (size < header) break
                val remaining = (limit - p).toLong()
                val end = p + minOf(size, remaining).toInt()
                if (end <= p) break
                boxes += Box(type, p, p + header, end)
                p = end
            }
            return boxes
        }

        fun find(d: ByteArray, from: Int, to: Int, type: String): Box? = children(d, from, to).firstOrNull { it.type == type }

        fun path(d: ByteArray, parent: Box, vararg types: String): Box? {
            var current = parent
            for (type in types) current = find(d, current.body, current.end, type) ?: return null
            return current
        }
    }
}
