package com.personal.castly.core.stream.convert

import com.personal.castly.core.stream.remux.EsTrack
import java.io.ByteArrayOutputStream

/** Parámetros (VPS/SPS/PPS) y tamaño de un cuadro H.264 o HEVC en Annex B, para abrir su decodificador. */
internal class VideoParameters(val csd: List<ByteArray>, val width: Int, val height: Int) {

    companion object {
        private val START = byteArrayOf(0, 0, 0, 1)

        /** null si el cuadro no trae los parámetros (no se puede empezar por él). */
        fun of(streamType: Int, data: ByteArray): VideoParameters? {
            val hevc = streamType == EsTrack.STREAM_HEVC
            val nals = nals(data).groupBy({ (from, _) ->
                val header = data[from].toInt()
                if (hevc) (header shr 1) and 0x3F else header and 0x1F
            }, { (from, to) -> data.copyOfRange(from, to) })
            val sps = nals[if (hevc) 33 else 7]?.firstOrNull() ?: return null
            val pps = nals[if (hevc) 34 else 8] ?: return null
            val size = runCatching { if (hevc) hevcSize(sps) else avcSize(sps) }.getOrNull()
                ?.takeIf { (w, h) -> w in 16..8192 && h in 16..8192 } ?: (1920 to 1080)
            val csd = if (hevc) listOf(join(nals[32].orEmpty() + sps + pps)) else listOf(join(listOf(sps)), join(pps))
            return VideoParameters(csd, size.first, size.second)
        }

        private operator fun List<ByteArray>.plus(other: ByteArray): List<ByteArray> = this + listOf(other)

        private fun join(nals: List<ByteArray>): ByteArray = ByteArrayOutputStream().apply {
            nals.forEach { write(START); write(it) }
        }.toByteArray()

        /** Dónde empieza y termina cada NAL, sin los códigos de inicio. */
        private fun nals(d: ByteArray): List<Pair<Int, Int>> {
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 3 < d.size) {
                if (d[i] == 0.toByte() && d[i + 1] == 0.toByte() && d[i + 2] == 1.toByte()) { starts += i + 3; i += 3 } else i++
            }
            return starts.mapIndexed { n, from ->
                var to = if (n + 1 < starts.size) starts[n + 1] - 3 else d.size
                while (to > from + 1 && d[to - 1] == 0.toByte()) to--
                from to to
            }
        }

        private fun avcSize(sps: ByteArray): Pair<Int, Int> {
            val b = Bits(unescape(sps))
            b.skip(8)
            val profile = b.read(8)
            b.skip(16)
            b.ue()
            var chroma = 1
            if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                chroma = b.ue()
                if (chroma == 3) b.skip(1)
                b.ue(); b.ue(); b.skip(1)
                if (b.read(1) == 1) repeat(if (chroma == 3) 12 else 8) { list ->
                    if (b.read(1) == 1) {
                        var last = 8
                        var next = 8
                        repeat(if (list < 6) 16 else 64) {
                            if (next != 0) next = (last + b.se() + 256) % 256
                            if (next != 0) last = next
                        }
                    }
                }
            }
            b.ue()
            when (b.ue()) {
                0 -> b.ue()
                1 -> { b.skip(1); b.se(); b.se(); repeat(b.ue()) { b.se() } }
            }
            b.ue(); b.skip(1)
            val width = (b.ue() + 1) * 16
            val mapUnits = b.ue() + 1
            val frameOnly = b.read(1)
            if (frameOnly == 0) b.skip(1)
            b.skip(1)
            val height = mapUnits * 16 * (2 - frameOnly)
            if (b.read(1) == 0) return width to height
            val unitX = if (chroma == 1 || chroma == 2) 2 else 1
            val unitY = (if (chroma == 1) 2 else 1) * (2 - frameOnly)
            val left = b.ue(); val right = b.ue(); val top = b.ue(); val bottom = b.ue()
            return width - (left + right) * unitX to height - (top + bottom) * unitY
        }

        private fun hevcSize(sps: ByteArray): Pair<Int, Int> {
            val b = Bits(unescape(sps))
            b.skip(16 + 4)
            val subLayers = b.read(3)
            b.skip(1)
            b.skip(88 + 8)
            val present = List(subLayers) { b.read(1) to b.read(1) }
            if (subLayers > 0) b.skip((8 - subLayers) * 2)
            present.forEach { (profile, level) -> b.skip(profile * 88 + level * 8) }
            b.ue()
            val chroma = b.ue()
            if (chroma == 3) b.skip(1)
            val width = b.ue()
            val height = b.ue()
            if (b.read(1) == 0) return width to height
            val unitX = if (chroma == 1 || chroma == 2) 2 else 1
            val unitY = if (chroma == 1) 2 else 1
            val left = b.ue(); val right = b.ue(); val top = b.ue(); val bottom = b.ue()
            return width - (left + right) * unitX to height - (top + bottom) * unitY
        }

        /** Saca los bytes 03 que se intercalan para que los datos no parezcan un código de inicio. */
        private fun unescape(d: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(d.size)
            var zeros = 0
            for (byte in d) {
                if (zeros >= 2 && byte == 3.toByte()) { zeros = 0; continue }
                zeros = if (byte == 0.toByte()) zeros + 1 else 0
                out.write(byte.toInt())
            }
            return out.toByteArray()
        }
    }

    private class Bits(private val d: ByteArray) {
        private var bit = 0
        fun skip(count: Int) { bit += count }
        fun read(count: Int): Int {
            var value = 0
            repeat(count) {
                value = (value shl 1) or ((d[bit / 8].toInt() shr (7 - bit % 8)) and 1)
                bit++
            }
            return value
        }
        fun ue(): Int {
            var zeros = 0
            while (read(1) == 0) if (++zeros > 31) error("SPS inválido")
            return (1 shl zeros) - 1 + read(zeros)
        }
        fun se(): Int = ue().let { if (it % 2 == 0) -it / 2 else (it + 1) / 2 }
    }
}
