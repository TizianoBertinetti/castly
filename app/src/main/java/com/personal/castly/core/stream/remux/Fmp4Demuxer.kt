package com.personal.castly.core.stream.remux

import java.io.ByteArrayOutputStream

/**
 * Lee MP4 fragmentado (CMAF, el de los HLS con EXT-X-MAP y los videos de YouTube en alta calidad):
 * del init saca las pistas (códec, escala de tiempo, SPS/PPS) y de cada fragmento (moof + mdat)
 * los cuadros, ya pasados a lo que espera un MPEG-TS (H.264/HEVC en Annex B, AAC con ADTS).
 *
 * Con estado: si un fragmento no trae tfdt, sigue desde donde terminó el anterior de esa pista.
 */
class Fmp4Demuxer(init: ByteArray) {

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
        var nextDts: Long = 0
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

    init {
        val moov = Box.find(init, 0, init.size, "moov") ?: throw UnsupportedMediaException("el inicio del video (init) no tiene moov")
        val trex = HashMap<Int, IntArray>()
        Box.find(init, moov.body, moov.end, "mvex")?.let { mvex ->
            Box.children(init, mvex.body, mvex.end).filter { it.type == "trex" }.forEach { b ->
                val p = b.body + 4
                trex[u32(init, p).toInt()] = intArrayOf(u32(init, p + 8).toInt(), u32(init, p + 12).toInt(), u32(init, p + 16).toInt())
            }
        }
        val parsed = LinkedHashMap<Int, Track>()
        var unsupported: String? = null
        for (trak in Box.children(init, moov.body, moov.end).filter { it.type == "trak" }) {
            val track = try {
                parseTrak(init, trak)
            } catch (e: UnsupportedMediaException) {
                unsupported = e.message
                null
            } ?: continue
            trex[track.id]?.let { (duration, size, flags) ->
                track.defaultDuration = duration.toLong() and 0xFFFFFFFFL
                track.defaultSize = size
                track.defaultFlags = flags
            }
            parsed[track.id] = track
        }
        if (parsed.isEmpty()) throw UnsupportedMediaException(unsupported ?: "el video no tiene pistas que se puedan mandar al TV")
        tracks = parsed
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
        val tfhdFlags = u32(d, tfhd.body).toInt() and 0xFFFFFF
        var p = tfhd.body + 4
        val track = tracks[u32(d, p).toInt()] ?: return
        p += 4
        var base = moof.start.toLong()
        if (tfhdFlags and 0x1 != 0) { base = u64(d, p); p += 8 }
        if (tfhdFlags and 0x2 != 0) p += 4
        var defaultDuration = track.defaultDuration
        var defaultSize = track.defaultSize
        var defaultFlags = track.defaultFlags
        if (tfhdFlags and 0x8 != 0) { defaultDuration = u32(d, p); p += 4 }
        if (tfhdFlags and 0x10 != 0) { defaultSize = u32(d, p).toInt(); p += 4 }
        if (tfhdFlags and 0x20 != 0) { defaultFlags = u32(d, p).toInt() }
        // base-data-offset es una posición en el archivo entero, que no tenemos: se usa el moof
        if (tfhdFlags and 0x1 != 0 && (base < 0 || base > d.size)) base = moof.start.toLong()

        Box.find(d, traf.body, traf.end, "tfdt")?.let { tfdt ->
            val version = d[tfdt.body].toInt()
            track.nextDts = if (version == 1) u64(d, tfdt.body + 4) else u32(d, tfdt.body + 4)
        }
        var fallbackOffset = mdat?.body ?: moof.end
        for (trun in Box.children(d, traf.body, traf.end).filter { it.type == "trun" }) {
            val version = d[trun.body].toInt()
            val flags = u32(d, trun.body).toInt() and 0xFFFFFF
            var q = trun.body + 4
            val count = u32(d, q).toInt(); q += 4
            var offset = if (flags and 0x1 != 0) (base + s32(d, q)).also { q += 4 } else fallbackOffset.toLong()
            if (offset < 0 || offset > d.size) offset = fallbackOffset.toLong()
            val firstFlags = if (flags and 0x4 != 0) u32(d, q).toInt().also { q += 4 } else null
            for (n in 0 until count) {
                val duration = if (flags and 0x100 != 0) u32(d, q).also { q += 4 } else defaultDuration
                val size = if (flags and 0x200 != 0) u32(d, q).toInt().also { q += 4 } else defaultSize
                val sampleFlags = if (flags and 0x400 != 0) u32(d, q).toInt().also { q += 4 } else if (n == 0 && firstFlags != null) firstFlags else defaultFlags
                val cto = if (flags and 0x800 != 0) (if (version == 0) u32(d, q) else s32(d, q).toLong()).also { q += 4 } else 0L
                val start = offset.toInt()
                if (size < 0 || start + size > d.size) break
                val dts = track.nextDts
                track.nextDts += duration
                offset += size
                val keyframe = track.es.kind == EsKind.AUDIO || (sampleFlags shr 16) and 0x1 == 0
                val payload = convert(track, d, start, size, keyframe) ?: continue
                out += EsSample(track.es, to90k(track, dts + cto), to90k(track, dts), keyframe, payload)
            }
            fallbackOffset = offset.toInt()
        }
    }

    private fun to90k(track: Track, t: Long): Long = BASE_OFFSET + (t - track.editShift) * 90_000L / track.timescale

    private fun convert(track: Track, d: ByteArray, start: Int, size: Int, keyframe: Boolean): ByteArray? {
        val es = track.es
        if (track.adts != null) return track.adts.header(size) + d.copyOfRange(start, start + size)
        if (es.kind == EsKind.AUDIO) return d.copyOfRange(start, start + size)
        // Video: largo + NAL -> 00 00 00 01 + NAL, con delimitador y, en keyframes, los parámetros
        val out = ByteArrayOutputStream(size + track.parameterSets.size + 16)
        val nals = ArrayList<IntArray>()
        var p = start
        val end = start + size
        while (p + track.nalLengthSize <= end) {
            var length = 0
            for (k in 0 until track.nalLengthSize) length = (length shl 8) or (d[p + k].toInt() and 0xFF)
            p += track.nalLengthSize
            if (length <= 0 || p + length > end) break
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
        val id = u32(d, tkhd.body + if (d[tkhd.body].toInt() == 1) 20 else 12).toInt()
        val mdia = Box.find(d, trak.body, trak.end, "mdia") ?: return null
        val mdhd = Box.find(d, mdia.body, mdia.end, "mdhd") ?: return null
        val timescale = u32(d, mdhd.body + if (d[mdhd.body].toInt() == 1) 20 else 12).takeIf { it > 0 } ?: return null
        val hdlr = Box.find(d, mdia.body, mdia.end, "hdlr") ?: return null
        val handler = String(d, hdlr.body + 8, 4, Charsets.ISO_8859_1)
        if (handler != "vide" && handler != "soun") return null
        val stbl = Box.path(d, mdia, "minf", "stbl") ?: return null
        val stsd = Box.find(d, stbl.body, stbl.end, "stsd") ?: return null
        val entry = Box.children(d, stsd.body + 8, stsd.end).firstOrNull() ?: return null
        val editShift = Box.path(d, trak, "edts", "elst")?.let { elst ->
            val version = d[elst.body].toInt()
            val count = u32(d, elst.body + 4).toInt()
            var p = elst.body + 8
            var shift = 0L
            for (n in 0 until count) {
                val mediaTime = if (version == 1) u64(d, p + 8) else s32(d, p + 4).toLong()
                p += if (version == 1) 20 else 12
                if (mediaTime >= 0) { shift = mediaTime; break }
            }
            shift
        } ?: 0L

        return when (entry.type) {
            "avc1", "avc3" -> {
                val avcC = Box.find(d, entry.body + 78, entry.end, "avcC") ?: throw UnsupportedMediaException("H.264 sin avcC")
                val (lengthSize, sets) = parseAvcC(d, avcC.body, avcC.end)
                Track(id, EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264), timescale, editShift, lengthSize, sets, null)
            }
            "hvc1", "hev1" -> {
                val hvcC = Box.find(d, entry.body + 78, entry.end, "hvcC") ?: throw UnsupportedMediaException("HEVC sin hvcC")
                val (lengthSize, sets) = parseHvcC(d, hvcC.body, hvcC.end)
                Track(id, EsTrack(EsKind.VIDEO, EsTrack.STREAM_HEVC), timescale, editShift, lengthSize, sets, null)
            }
            "mp4a" -> {
                val version = ((d[entry.body + 8].toInt() and 0xFF) shl 8) or (d[entry.body + 9].toInt() and 0xFF)
                val childStart = entry.body + 28 + when (version) { 1 -> 16; 2 -> 36; else -> 0 }
                val esds = Box.find(d, childStart, entry.end, "esds")
                    ?: Box.find(d, childStart, entry.end, "wave")?.let { Box.find(d, it.body, it.end, "esds") }
                    ?: throw UnsupportedMediaException("AAC sin esds")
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
            "encv", "enca" -> throw UnsupportedMediaException("el video está protegido con DRM y no se puede enviar al TV")
            else -> throw UnsupportedMediaException("el códec ${entry.type} no se puede mandar a un TV por DLNA")
        }
    }

    private fun parseAvcC(d: ByteArray, start: Int, end: Int): Pair<Int, ByteArray> {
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
        if (p + 2 + length > end) return end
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
                val b = d[p++].toInt() and 0xFF
                length = (length shl 7) or (b and 0x7F)
                if (b and 0x80 == 0) return length
            }
            return length
        }
        while (p + 2 < end) {
            val tag = d[p++].toInt() and 0xFF
            val length = readLength()
            when (tag) {
                0x03 -> {
                    val flags = d[p + 2].toInt() and 0xFF
                    p += 3
                    if (flags and 0x80 != 0) p += 2
                    if (flags and 0x40 != 0) p += 1 + (d[p].toInt() and 0xFF)
                    if (flags and 0x20 != 0) p += 2
                }
                0x04 -> {
                    objectType = d[p].toInt() and 0xFF
                    p += 13
                }
                0x05 -> {
                    config = d.copyOfRange(p, minOf(p + length, end))
                    p += length
                }
                else -> p += length
            }
        }
        return objectType to config
    }

    companion object {
        private val START_CODE = byteArrayOf(0, 0, 0, 1)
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

        private fun u32(d: ByteArray, o: Int): Long =
            ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
                ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)

        private fun s32(d: ByteArray, o: Int): Int = u32(d, o).toInt()

        private fun u64(d: ByteArray, o: Int): Long = (u32(d, o) shl 32) or u32(d, o + 4)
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
            val boxes = ArrayList<Box>()
            var p = from
            while (p + 8 <= to) {
                var size = ((d[p].toLong() and 0xFF) shl 24) or ((d[p + 1].toLong() and 0xFF) shl 16) or
                    ((d[p + 2].toLong() and 0xFF) shl 8) or (d[p + 3].toLong() and 0xFF)
                val type = String(d, p + 4, 4, Charsets.ISO_8859_1)
                var header = 8
                if (size == 1L) {
                    if (p + 16 > to) break
                    size = 0
                    for (k in 8 until 16) size = (size shl 8) or (d[p + k].toLong() and 0xFF)
                    header = 16
                } else if (size == 0L) {
                    size = (to - p).toLong()
                }
                if (size < header) break
                val end = minOf(p.toLong() + size, to.toLong()).toInt()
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
