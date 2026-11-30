package com.personal.castly.core.stream

/**
 * Hace que segmentos MPEG-TS concatenados se vean como un único stream continuo para el TV.
 *
 * - Contadores de continuidad: se renumeran por PID. Muchos empaquetadores los reinician en cada
 *   segmento y los TVs descartan paquetes (trabas) al ver el salto.
 * - Tiempos: en un EXT-X-DISCONTINUITY (publicidad insertada, cambio de encoder) los PTS/DTS/PCR
 *   vuelven a empezar. Se les suma un desplazamiento para que sigan después del último tiempo
 *   enviado; si no, el TV se traba o desincroniza audio y video.
 * - Muchos sitios no anuncian la discontinuidad (o saltean segmentos): si un segmento empieza
 *   más de 1 s antes o más de 3 s después de donde terminó el anterior, se trata igual.
 *
 * Modifica los segmentos en el lugar. Una instancia por stream (es con estado).
 */
class TsContinuity {

    private val nextCc = HashMap<Int, Int>()
    /** Desplazamiento actual en ticks de 90 kHz. */
    private var offset = 0L
    /** Último tiempo (ya desplazado) por PID y distancia entre sus dos últimos PES. */
    private val lastTime = HashMap<Int, Long>()
    private val lastDelta = HashMap<Int, Long>()

    fun process(segment: ByteArray, discontinuity: Boolean): ByteArray {
        // Fin de lo enviado: cada PES (sobre todo de audio) dura hasta el siguiente, así que se
        // estima con la distancia entre los dos últimos de cada pista (comparación modular de 33 bits).
        val end = lastTime.entries.fold<Map.Entry<Int, Long>, Long?>(null) { best, (pid, t) ->
            val candidate = (t + (lastDelta[pid] ?: 0L)) and WRAP
            if (best == null || wrapped(candidate - best) > 0) candidate else best
        }
        val first = firstTime(segment)
        if (end != null && first != null) {
            val jump = wrapped(((first + offset) and WRAP) - end)
            if (discontinuity || jump < -MAX_BACKWARD || jump > MAX_FORWARD) offset = (end + FRAME_GAP - first) and WRAP
        }
        var i = 0
        while (i + PACKET <= segment.size) {
            if (segment[i] != SYNC) { i++; continue }
            processPacket(segment, i)
            i += PACKET
        }
        return segment
    }

    private fun processPacket(d: ByteArray, i: Int) {
        val pid = ((d[i + 1].toInt() and 0x1F) shl 8) or (d[i + 2].toInt() and 0xFF)
        if (pid == NULL_PID) return
        val pusi = d[i + 1].toInt() and 0x40 != 0
        val afc = (d[i + 3].toInt() shr 4) and 0x3
        var payload = i + 4

        if (afc and 0x2 != 0) {
            val afLen = d[i + 4].toInt() and 0xFF
            if (afLen > 0 && d[i + 5].toInt() and 0x10 != 0 && afLen >= 7) shiftPcr(d, i + 6)
            payload += 1 + afLen
        }
        val packetEnd = i + PACKET
        val hasPayload = afc and 0x1 != 0 && payload < packetEnd

        // Contador de continuidad: solo avanza en paquetes con payload
        val cc = if (hasPayload) {
            val n = nextCc[pid] ?: (d[i + 3].toInt() and 0x0F)
            nextCc[pid] = (n + 1) and 0x0F
            n
        } else {
            ((nextCc[pid] ?: ((d[i + 3].toInt() and 0x0F) + 1)) - 1) and 0x0F
        }
        d[i + 3] = ((d[i + 3].toInt() and 0xF0) or cc).toByte()

        if (hasPayload && pusi && isPesStart(d, payload, packetEnd)) shiftPes(d, payload, packetEnd, pid)
    }

    private fun shiftPes(d: ByteArray, p: Int, end: Int, pid: Int) {
        if (p + 14 > end) return
        val flags = (d[p + 7].toInt() and 0xFF) shr 6
        var time: Long? = null
        if (flags and 0x2 != 0 && p + 14 <= end) {
            val pts = shift(readTs(d, p + 9))
            writeTs(d, p + 9, pts)
            time = pts
        }
        if (flags == 3 && p + 19 <= end) {
            val dts = shift(readTs(d, p + 14))
            writeTs(d, p + 14, dts)
            time = dts
        }
        if (time != null) {
            val prev = lastTime[pid]
            if (prev == null) {
                lastTime[pid] = time
            } else {
                val diff = wrapped(time - prev)
                if (diff > 0) {
                    if (diff < MAX_PES_GAP) lastDelta[pid] = diff
                    lastTime[pid] = time
                }
            }
        }
    }

    private fun shiftPcr(d: ByteArray, o: Int) {
        if (offset == 0L) return
        val base = ((d[o].toLong() and 0xFF) shl 25) or ((d[o + 1].toLong() and 0xFF) shl 17) or
            ((d[o + 2].toLong() and 0xFF) shl 9) or ((d[o + 3].toLong() and 0xFF) shl 1) or
            ((d[o + 4].toLong() and 0x80) shr 7)
        val shifted = shift(base)
        d[o] = (shifted shr 25).toByte()
        d[o + 1] = (shifted shr 17).toByte()
        d[o + 2] = (shifted shr 9).toByte()
        d[o + 3] = (shifted shr 1).toByte()
        d[o + 4] = ((d[o + 4].toInt() and 0x7F) or ((shifted and 1L).toInt() shl 7)).toByte()
    }

    private fun shift(ts: Long): Long = (ts + offset) and WRAP

    /** Diferencia entre tiempos de 33 bits teniendo en cuenta que dan la vuelta (~26 h). */
    private fun wrapped(delta: Long): Long = when {
        delta > HALF_RANGE -> delta - (WRAP + 1)
        delta < -HALF_RANGE -> delta + (WRAP + 1)
        else -> delta
    }

    /** Primer tiempo (DTS o PTS) del segmento, sin desplazar. */
    private fun firstTime(d: ByteArray): Long? {
        var min: Long? = null
        var i = 0
        var seen = 0
        while (i + PACKET <= d.size && seen < 8) {
            if (d[i] != SYNC) { i++; continue }
            if (d[i + 1].toInt() and 0x40 != 0) {
                val packetEnd = i + PACKET
                val afc = (d[i + 3].toInt() shr 4) and 0x3
                var p = i + 4
                if (afc and 0x2 != 0) p += 1 + (d[i + 4].toInt() and 0xFF)
                if (afc and 0x1 != 0 && isPesStart(d, p, packetEnd)) {
                    val flags = (d[p + 7].toInt() and 0xFF) shr 6
                    val t = when {
                        flags == 3 && p + 19 <= packetEnd -> readTs(d, p + 14)
                        flags == 2 && p + 14 <= packetEnd -> readTs(d, p + 9)
                        else -> null
                    }
                    if (t != null) {
                        min = min?.let { cur -> if (wrapped(t - cur) < 0) t else cur } ?: t
                        seen++
                    }
                }
            }
            i += PACKET
        }
        return min
    }

    private fun isPesStart(d: ByteArray, p: Int, end: Int) =
        p + 9 <= end && d[p] == 0.toByte() && d[p + 1] == 0.toByte() && d[p + 2] == 1.toByte() &&
            (d[p + 3].toInt() and 0xFF).let { id -> id == 0xBD || id in 0xC0..0xEF } // PES con PTS: audio, video, privado

    companion object {
        private const val PACKET = 188
        private const val SYNC = 0x47.toByte()
        private const val NULL_PID = 0x1FFF
        private const val WRAP = (1L shl 33) - 1
        private const val HALF_RANGE = 1L shl 32
        /** Un segmento puede empezar algo antes del final estimado del anterior (audio y video no terminan juntos). */
        private const val MAX_BACKWARD = 90_000L
        /** Más que esto hacia adelante es un hueco (segmento salteado o tiempos que saltan), no ruido. */
        private const val MAX_FORWARD = 270_000L
        /** Margen entre lo último enviado y lo primero tras la discontinuidad (10 ms). */
        private const val FRAME_GAP = 900L
        /** Distancias entre PES mayores a 1 s no son la duración de un PES (son huecos). */
        private const val MAX_PES_GAP = 90_000L

        internal fun readTs(d: ByteArray, o: Int): Long =
            (((d[o].toLong() shr 1) and 0x07) shl 30) or ((d[o + 1].toLong() and 0xFF) shl 22) or
                (((d[o + 2].toLong() and 0xFF) shr 1) shl 15) or ((d[o + 3].toLong() and 0xFF) shl 7) or
                ((d[o + 4].toLong() and 0xFF) shr 1)

        internal fun writeTs(d: ByteArray, o: Int, ts: Long) {
            val prefix = d[o].toInt() and 0xF0
            d[o] = (prefix or (((ts shr 30) and 0x07).toInt() shl 1) or 1).toByte()
            d[o + 1] = (ts shr 22).toByte()
            d[o + 2] = ((((ts shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
            d[o + 3] = (ts shr 7).toByte()
            d[o + 4] = (((ts and 0x7F).toInt() shl 1) or 1).toByte()
        }
    }
}
