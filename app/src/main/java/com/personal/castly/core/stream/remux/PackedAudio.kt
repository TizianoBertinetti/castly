package com.personal.castly.core.stream.remux

/**
 * Audio "empaquetado" de HLS (RFC 8216 §3.4): AAC en ADTS suelto (.aac), con un tag ID3 delante
 * que dice en qué tiempo del MPEG-TS arranca (PRIV com.apple.streaming.transportStreamTimestamp).
 */
object PackedAudio {

    private const val TIMESTAMP_OWNER = "com.apple.streaming.transportStreamTimestamp"
    private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    private val TRACK = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)

    fun looksLikePackedAudio(d: ByteArray): Boolean =
        d.size > 10 && ((d[0] == 'I'.code.toByte() && d[1] == 'D'.code.toByte() && d[2] == '3'.code.toByte()) || isAdts(d, 0))

    /** @param fallbackStart tiempo de arranque si el segmento no trae el tag ID3. */
    fun demux(d: ByteArray, fallbackStart: Long): Demuxed {
        var p = 0
        var start: Long? = null
        while (p + 10 <= d.size && d[p] == 'I'.code.toByte() && d[p + 1] == 'D'.code.toByte() && d[p + 2] == '3'.code.toByte()) {
            val majorVersion = d[p + 3].toInt() and 0xFF
            val flags = d[p + 5].toInt() and 0xFF
            val size = syncsafe(d, p + 6)
            if (size < 0 || size > d.size - p - 10) break
            start = start ?: id3Timestamp(d, p + 10, minOf(p + 10 + size, d.size), majorVersion = majorVersion)
            val footer = if (majorVersion >= 4 && (flags and 0x10 != 0)) 10 else 0
            p = minOf(p + 10 + size + footer, d.size)
        }
        if (p < d.size && !isAdts(d, p)) {
            throw UnsupportedMediaException("el audio aparte no es AAC (no se puede mezclar)")
        }
        var baseTime = start ?: fallbackStart
        var baseRate = 0
        var totalPcmSamples = 0L
        val samples = ArrayList<EsSample>()
        while (p + 7 <= d.size && isAdts(d, p)) {
            val length = ((d[p + 3].toInt() and 0x03) shl 11) or ((d[p + 4].toInt() and 0xFF) shl 3) or ((d[p + 5].toInt() and 0xE0) shr 5)
            if (length < 7 || p + length > d.size) break
            val rate = SAMPLE_RATES.getOrElse((d[p + 2].toInt() shr 2) and 0x0F) { 44100 }
            val frames = (d[p + 6].toInt() and 0x03) + 1
            if (baseRate != 0 && rate != baseRate) {
                baseTime += (totalPcmSamples * 90_000L) / baseRate
                totalPcmSamples = 0L
            }
            baseRate = rate
            val time = baseTime + (totalPcmSamples * 90_000L) / rate
            samples += EsSample(TRACK, time, time, true, d.copyOfRange(p, p + length))
            totalPcmSamples += 1024L * frames
            p += length
        }
        return Demuxed(listOf(TRACK), samples)
    }

    private fun isAdts(d: ByteArray, p: Int) =
        p + 1 < d.size && d[p] == 0xFF.toByte() && (d[p + 1].toInt() and 0xF6) == 0xF0

    private fun syncsafe(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0x7F) shl 21) or ((d[o + 1].toInt() and 0x7F) shl 14) or
            ((d[o + 2].toInt() and 0x7F) shl 7) or (d[o + 3].toInt() and 0x7F)

    private fun id3Timestamp(d: ByteArray, from: Int, to: Int, majorVersion: Int): Long? {
        var p = from
        while (p + 10 <= to) {
            val id = String(d, p, 4, Charsets.ISO_8859_1)
            if (id[0] == '\u0000') return null
            val rawSize: Long = if (majorVersion >= 4) {
                syncsafe(d, p + 4).toLong()
            } else {
                ((d[p + 4].toLong() and 0xFF) shl 24) or ((d[p + 5].toLong() and 0xFF) shl 16) or
                    ((d[p + 6].toLong() and 0xFF) shl 8) or (d[p + 7].toLong() and 0xFF)
            }
            val body = p + 10
            if (rawSize <= 0L || rawSize > (to - body).toLong()) return null
            val size = rawSize.toInt()
            if (id == "PRIV") {
                val nul = (body until body + size).firstOrNull { d[it] == 0.toByte() } ?: return null
                if (String(d, body, nul - body, Charsets.ISO_8859_1) == TIMESTAMP_OWNER && nul + 9 <= body + size) {
                    var ts = 0L
                    for (k in 1..8) ts = (ts shl 8) or (d[nul + k].toLong() and 0xFF)
                    return ts and ((1L shl 33) - 1)
                }
            }
            p = body + size
        }
        return null
    }
}
