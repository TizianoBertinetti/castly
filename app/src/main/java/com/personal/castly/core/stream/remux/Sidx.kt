package com.personal.castly.core.stream.remux

/**
 * Índice de segmentos de un MP4 de DASH (caja sidx): dónde empieza cada fragmento en el archivo y
 * cuánto dura. Con eso un video de YouTube en alta calidad se trata como un HLS de segmentos con
 * byte ranges (y se puede saltar a cualquier parte).
 */
object Sidx {

    class Reference(val range: LongRange, val durationSec: Double)

    /** @param data los bytes del sidx; [fileOffset] = dónde empiezan en el archivo. */
    fun parse(data: ByteArray, fileOffset: Long): List<Reference> {
        val box = Box.children(data, 0, data.size).firstOrNull { it.type == "sidx" }
            ?: throw UnsupportedMediaException("el índice del video no tiene sidx")
        var p = box.body
        val version = data[p].toInt()
        p += 4 + 4 // version/flags + reference_ID
        val timescale = u32(data, p).toDouble().takeIf { it > 0 } ?: 1.0
        p += 4
        val firstOffset: Long
        if (version == 0) {
            p += 4
            firstOffset = u32(data, p); p += 4
        } else {
            p += 8
            firstOffset = (u32(data, p) shl 32) or u32(data, p + 4); p += 8
        }
        p += 2 // reserved
        val count = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
        p += 2
        var start = fileOffset + (box.end - box.start) + firstOffset
        val refs = ArrayList<Reference>(count)
        repeat(count) {
            if (p + 12 > box.end) return refs
            val size = u32(data, p) and 0x7FFFFFFFL
            val duration = u32(data, p + 4)
            refs += Reference(start until start + size, duration / timescale)
            start += size
            p += 12
        }
        return refs
    }

    private fun u32(d: ByteArray, o: Int): Long =
        ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
            ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)
}
