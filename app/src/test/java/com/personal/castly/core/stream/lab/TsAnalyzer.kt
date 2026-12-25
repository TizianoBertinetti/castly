package com.personal.castly.core.stream.lab

/**
 * Analizador mínimo de MPEG-TS para revisar lo que Castly le manda al TV. Detecta lo que en un
 * TV real se ve como trabas o pantalla negra: paquetes desalineados, contadores de continuidad
 * rotos y saltos en los tiempos (DTS/PTS) de cada pista.
 */
object TsAnalyzer {

    data class Track(val pid: Int, val streamType: Int) {
        val kind: String
            get() = when (streamType) {
                0x01, 0x02, 0x1B, 0x24 -> "video"
                0x03, 0x04, 0x0F, 0x11, 0x81 -> "audio"
                else -> "otro"
            }
    }

    /** Salto de tiempo en una pista: [fromSec] -> [toSec]. */
    data class Jump(val pid: Int, val fromSec: Double, val toSec: Double)

    data class Report(
        val bytes: Int,
        val packets: Int,
        val syncErrors: Int,
        val ccErrors: Map<Int, Int>,
        val tracks: List<Track>,
        val firstTimeSec: Map<Int, Double>,
        val lastTimeSec: Map<Int, Double>,
        val jumps: List<Jump>
    ) {
        val hasVideo get() = tracks.any { it.kind == "video" }
        val hasAudio get() = tracks.any { it.kind == "audio" }
        val totalCcErrors get() = ccErrors.values.sum()

        /** Duración según la pista de video (o la primera que haya). */
        val durationSec: Double
            get() {
                val pid = tracks.firstOrNull { it.kind == "video" }?.pid ?: tracks.firstOrNull()?.pid ?: return 0.0
                val first = firstTimeSec[pid] ?: return 0.0
                return (lastTimeSec[pid] ?: first) - first
            }

        fun startSec(kind: String): Double? = tracks.firstOrNull { it.kind == kind }?.let { firstTimeSec[it.pid] }

        override fun toString() = buildString {
            append("$packets paquetes, sync=$syncErrors, cc=$ccErrors, pistas=${tracks.map { "${it.kind}(0x%x)".format(it.streamType) }}, ")
            append("duración=%.2fs, inicio=%s, saltos=%s".format(durationSec, firstTimeSec.mapValues { "%.2f".format(it.value) }, jumps))
        }
    }

    private const val PACKET = 188
    private const val CLOCK = 90_000.0
    /** Un salto mayor a esto (o hacia atrás más que el reordenamiento de B-frames) es una discontinuidad. */
    private const val MAX_FORWARD_SEC = 3.0
    private const val MAX_BACKWARD_SEC = 0.5

    fun analyze(data: ByteArray): Report {
        var packets = 0
        var syncErrors = 0
        val lastCc = HashMap<Int, Int>()
        val ccErrors = HashMap<Int, Int>()
        val lastAt = HashMap<Int, Int>()
        val duplicated = HashSet<Int>()
        var pmtPid = -1
        val tracks = LinkedHashMap<Int, Track>()
        val first = HashMap<Int, Double>()
        val last = HashMap<Int, Double>()
        val jumps = mutableListOf<Jump>()

        var i = 0
        while (i + PACKET <= data.size) {
            if (data[i] != 0x47.toByte()) {
                syncErrors++
                // Reengancharse en el próximo byte de sync
                i++
                while (i + PACKET <= data.size && data[i] != 0x47.toByte()) i++
                continue
            }
            packets++
            val b1 = data[i + 1].toInt() and 0xFF
            val b2 = data[i + 2].toInt() and 0xFF
            val b3 = data[i + 3].toInt() and 0xFF
            val pusi = b1 and 0x40 != 0
            val pid = ((b1 and 0x1F) shl 8) or b2
            val afc = (b3 shr 4) and 0x3
            val cc = b3 and 0x0F
            var payload = i + 4
            var discontinuity = false
            if (afc and 0x2 != 0) {
                val afLen = data[i + 4].toInt() and 0xFF
                if (afLen > 0) discontinuity = data[i + 5].toInt() and 0x80 != 0
                payload += 1 + afLen
            }
            val hasPayload = afc and 0x1 != 0 && payload < i + PACKET

            if (pid != 0x1FFF && hasPayload) {
                val prev = lastCc[pid]
                // Repetir el contador vale una sola vez y con el paquete idéntico (duplicado legítimo)
                val repeated = prev == cc && pid !in duplicated &&
                    (0 until PACKET).all { data[lastAt.getValue(pid) + it] == data[i + it] }
                if (repeated) duplicated += pid else duplicated -= pid
                if (prev != null && !discontinuity && !repeated && cc != (prev + 1) % 16) {
                    ccErrors[pid] = (ccErrors[pid] ?: 0) + 1
                }
                lastCc[pid] = cc
                lastAt[pid] = i
            }

            if (hasPayload && pusi) {
                when {
                    pid == 0 -> pmtPid = parsePat(data, payload, i + PACKET)
                    pid == pmtPid -> parsePmt(data, payload, i + PACKET).forEach { tracks.putIfAbsent(it.pid, it) }
                    pid in tracks -> pesTime(data, payload, i + PACKET)?.let { t ->
                        val p = last[pid]
                        if (p != null && (t - p > MAX_FORWARD_SEC || p - t > MAX_BACKWARD_SEC)) jumps += Jump(pid, p, t)
                        if (pid !in first) first[pid] = t
                        last[pid] = t
                    }
                }
            }
            i += PACKET
        }
        return Report(data.size, packets, syncErrors, ccErrors, tracks.values.toList(), first, last, jumps)
    }

    private fun parsePat(d: ByteArray, start: Int, end: Int): Int {
        val p = start + 1 + (d[start].toInt() and 0xFF) // pointer_field
        if (p + 12 > end) return -1
        // tabla: id(1) len(2) tsid(2) ver(1) sec(1) last(1) y luego programas de 4 bytes
        var j = p + 8
        val sectionEnd = p + 3 + (((d[p + 1].toInt() and 0x0F) shl 8) or (d[p + 2].toInt() and 0xFF)) - 4
        while (j + 4 <= minOf(sectionEnd, end)) {
            val program = ((d[j].toInt() and 0xFF) shl 8) or (d[j + 1].toInt() and 0xFF)
            val pid = ((d[j + 2].toInt() and 0x1F) shl 8) or (d[j + 3].toInt() and 0xFF)
            if (program != 0) return pid
            j += 4
        }
        return -1
    }

    private fun parsePmt(d: ByteArray, start: Int, end: Int): List<Track> {
        val p = start + 1 + (d[start].toInt() and 0xFF)
        if (p + 12 > end) return emptyList()
        val sectionEnd = minOf(p + 3 + (((d[p + 1].toInt() and 0x0F) shl 8) or (d[p + 2].toInt() and 0xFF)) - 4, end)
        val infoLen = ((d[p + 10].toInt() and 0x0F) shl 8) or (d[p + 11].toInt() and 0xFF)
        var j = p + 12 + infoLen
        val result = mutableListOf<Track>()
        while (j + 5 <= sectionEnd) {
            val type = d[j].toInt() and 0xFF
            val pid = ((d[j + 1].toInt() and 0x1F) shl 8) or (d[j + 2].toInt() and 0xFF)
            val esInfo = ((d[j + 3].toInt() and 0x0F) shl 8) or (d[j + 4].toInt() and 0xFF)
            result += Track(pid, type)
            j += 5 + esInfo
        }
        return result
    }

    /** DTS si está, si no PTS, en segundos. */
    private fun pesTime(d: ByteArray, start: Int, end: Int): Double? {
        if (start + 14 > end) return null
        if (d[start] != 0.toByte() || d[start + 1] != 0.toByte() || d[start + 2] != 1.toByte()) return null
        val flags = (d[start + 7].toInt() and 0xFF) shr 6
        return when (flags) {
            3 -> readTs(d, start + 14) // DTS
            2 -> readTs(d, start + 9)  // PTS
            else -> null
        }?.let { it / CLOCK }
    }

    private fun readTs(d: ByteArray, o: Int): Long {
        fun b(k: Int) = (d[o + k].toLong() and 0xFF)
        return ((b(0) shr 1) and 0x07 shl 30) or (b(1) shl 22) or ((b(2) shr 1) shl 15) or (b(3) shl 7) or (b(4) shr 1)
    }
}
