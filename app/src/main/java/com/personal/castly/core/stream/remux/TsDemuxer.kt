package com.personal.castly.core.stream.remux

import java.io.ByteArrayOutputStream

/**
 * Separa un segmento MPEG-TS en sus cuadros (un PES = un cuadro de video o unos de audio), para
 * mezclarlo con una pista que viene aparte. Los tiempos quedan como venían (33 bits).
 */
object TsDemuxer {

    private const val PACKET = 188

    fun demux(data: ByteArray): Demuxed {
        var pmtPid = -1
        val tracks = LinkedHashMap<Int, EsTrack>()
        val pending = HashMap<Int, Pes>()
        val samples = ArrayList<EsSample>()

        fun flush(pid: Int) {
            val pes = pending.remove(pid) ?: return
            val track = tracks[pid] ?: return
            pes.toSample(track)?.let { samples += it }
        }

        var i = firstSync(data)
        while (i + PACKET <= data.size) {
            if (data[i] != 0x47.toByte()) { i++; continue }
            val pusi = data[i + 1].toInt() and 0x40 != 0
            val pid = ((data[i + 1].toInt() and 0x1F) shl 8) or (data[i + 2].toInt() and 0xFF)
            val afc = (data[i + 3].toInt() shr 4) and 0x3
            var p = i + 4
            var randomAccess = false
            if (afc and 0x2 != 0) {
                val afLen = data[i + 4].toInt() and 0xFF
                if (afLen > 0) randomAccess = data[i + 5].toInt() and 0x40 != 0
                p += 1 + afLen
            }
            val end = i + PACKET
            if (afc and 0x1 != 0 && p < end) {
                when {
                    pid == 0 && pusi -> pmtPid = parsePat(data, p, end) ?: pmtPid
                    pid == pmtPid && pusi -> parsePmt(data, p, end).forEach { (esPid, track) -> tracks.putIfAbsent(esPid, track) }
                    tracks.containsKey(pid) -> {
                        if (pusi) {
                            flush(pid)
                            pending[pid] = Pes(randomAccess)
                        }
                        pending[pid]?.bytes?.write(data, p, end - p)
                    }
                }
            }
            i += PACKET
        }
        tracks.keys.forEach { flush(it) }
        return Demuxed(tracks.values.toList(), samples)
    }

    private class Pes(val randomAccess: Boolean) {
        val bytes = ByteArrayOutputStream()

        fun toSample(track: EsTrack): EsSample? {
            val d = bytes.toByteArray()
            if (d.size < 9 || d[0] != 0.toByte() || d[1] != 0.toByte() || d[2] != 1.toByte()) return null
            val flags = (d[7].toInt() and 0xFF) shr 6
            val headerLength = d[8].toInt() and 0xFF
            val neededHeader = when (flags) {
                2 -> 5
                3 -> 10
                else -> return null
            }
            if (headerLength < neededHeader || 9 + headerLength > d.size) return null
            val pts = readTs(d, 9)
            val dts = if (flags == 3) readTs(d, 14) else pts
            val payloadStart = 9 + headerLength
            if (payloadStart >= d.size) return null
            val payload = d.copyOfRange(payloadStart, d.size)
            val keyframe = randomAccess || (track.kind == EsKind.VIDEO &&
                Nal.typesAnnexB(track.streamType, payload).any { Nal.isKeyframe(track.streamType, it) }) ||
                track.kind == EsKind.AUDIO
            return EsSample(track, pts, dts, keyframe, payload)
        }
    }

    private fun firstSync(d: ByteArray): Int {
        for (i in 0 until minOf(d.size - 2 * PACKET, 64 * 1024).coerceAtLeast(0)) {
            if (d[i] == 0x47.toByte() && d[i + PACKET] == 0x47.toByte()) return i
        }
        return 0
    }

    private fun parsePat(d: ByteArray, payload: Int, end: Int): Int? {
        if (payload >= end) return null
        val s = payload + 1 + (d[payload].toInt() and 0xFF)
        if (s + 8 > end) return null
        val length = ((d[s + 1].toInt() and 0x0F) shl 8) or (d[s + 2].toInt() and 0xFF)
        if (length < 9) return null
        var p = s + 8
        val last = minOf(s + 3 + length - 4, end)
        while (p + 4 <= last) {
            val program = ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)
            val pid = ((d[p + 2].toInt() and 0x1F) shl 8) or (d[p + 3].toInt() and 0xFF)
            if (program != 0) return pid
            p += 4
        }
        return null
    }

    private fun parsePmt(d: ByteArray, payload: Int, end: Int): List<Pair<Int, EsTrack>> {
        if (payload >= end) return emptyList()
        val s = payload + 1 + (d[payload].toInt() and 0xFF)
        if (s + 12 > end || d[s] != 0x02.toByte()) return emptyList()
        val length = ((d[s + 1].toInt() and 0x0F) shl 8) or (d[s + 2].toInt() and 0xFF)
        if (length < 9) return emptyList()
        val infoLength = ((d[s + 10].toInt() and 0x0F) shl 8) or (d[s + 11].toInt() and 0xFF)
        var p = s + 12 + infoLength
        val last = minOf(s + 3 + length - 4, end)
        val result = ArrayList<Pair<Int, EsTrack>>()
        while (p + 5 <= last) {
            val type = d[p].toInt() and 0xFF
            val pid = ((d[p + 1].toInt() and 0x1F) shl 8) or (d[p + 2].toInt() and 0xFF)
            val esLength = ((d[p + 3].toInt() and 0x0F) shl 8) or (d[p + 4].toInt() and 0xFF)
            val descriptors = d.copyOfRange(p + 5, minOf(p + 5 + esLength, last))
            kindOf(type, descriptors)?.let { result += pid to EsTrack(it, type, descriptors) }
            p += 5 + esLength
        }
        return result
    }

    /** Qué es cada stream_type; null para lo que no es audio ni video (ID3, SCTE-35, teletexto...). */
    private fun kindOf(type: Int, descriptors: ByteArray): EsKind? = when (type) {
        0x01, 0x02, 0x10, EsTrack.STREAM_H264, EsTrack.STREAM_HEVC -> EsKind.VIDEO
        EsTrack.STREAM_MP3, EsTrack.STREAM_MP2, EsTrack.STREAM_AAC, EsTrack.STREAM_AAC_LATM,
        EsTrack.STREAM_AC3, EsTrack.STREAM_EAC3 -> EsKind.AUDIO
        // DVB: AC-3 / E-AC-3 como privados, marcados con su descriptor
        0x06 -> if (hasDescriptor(descriptors, 0x6A) || hasDescriptor(descriptors, 0x7A)) EsKind.AUDIO else null
        else -> null
    }

    internal fun hasDescriptor(d: ByteArray, tag: Int): Boolean {
        var p = 0
        while (p + 2 <= d.size) {
            if (d[p].toInt() and 0xFF == tag) return true
            p += 2 + (d[p + 1].toInt() and 0xFF)
        }
        return false
    }

    internal fun readTs(d: ByteArray, o: Int): Long =
        (((d[o].toLong() shr 1) and 0x07) shl 30) or ((d[o + 1].toLong() and 0xFF) shl 22) or
            (((d[o + 2].toLong() and 0xFF) shr 1) shl 15) or ((d[o + 3].toLong() and 0xFF) shl 7) or
            ((d[o + 4].toLong() and 0xFF) shr 1)
}
