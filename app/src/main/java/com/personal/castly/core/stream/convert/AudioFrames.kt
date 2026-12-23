package com.personal.castly.core.stream.convert

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Corta en cuadros el AC-3 / E-AC-3 de un PES: en un MPEG-TS vienen varios juntos y los
 * decodificadores de Android esperan de a uno.
 */
internal object DolbyFrames {

    class Frame(val offset: Int, val length: Int, val samples: Int, val sampleRate: Int)

    private val RATES = intArrayOf(48_000, 44_100, 32_000)
    private val KBPS = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640)
    private val EAC3_BLOCKS = intArrayOf(1, 2, 3, 6)

    fun split(data: ByteArray): List<Frame> {
        val frames = ArrayList<Frame>()
        var p = 0
        while (p + 6 <= data.size) {
            val frame = if (at(data, p) == 0x0B && at(data, p + 1) == 0x77) parse(data, p) else null
            if (frame == null || p + frame.length > data.size) {
                p++
                continue
            }
            // Los E-AC-3 dependientes (canales extra de un 7.1) van pegados al cuadro principal
            if (frame.samples == 0 && frames.isNotEmpty()) {
                val main = frames.removeAt(frames.lastIndex)
                frames += Frame(main.offset, p + frame.length - main.offset, main.samples, main.sampleRate)
            } else if (frame.samples > 0) {
                frames += frame
            }
            p += frame.length
        }
        return frames
    }

    private fun parse(d: ByteArray, p: Int): Frame? {
        val bsid = at(d, p + 5) shr 3
        if (bsid <= 10) {
            val rate = RATES.getOrNull(at(d, p + 4) shr 6) ?: return null
            val sizeCode = at(d, p + 4) and 0x3F
            val kbps = KBPS.getOrNull(sizeCode shr 1) ?: return null
            val words = when (rate) {
                48_000 -> kbps * 2
                32_000 -> kbps * 3
                else -> kbps * 1000 * 1536 / 44_100 / 16 + (sizeCode and 1)
            }
            return Frame(p, words * 2, 1536, rate)
        }
        if (bsid > 16) return null
        val dependent = at(d, p + 2) shr 6 == 1
        val length = ((((at(d, p + 2) and 0x07) shl 8) or at(d, p + 3)) + 1) * 2
        val rateCode = at(d, p + 4) shr 6
        val second = (at(d, p + 4) shr 4) and 0x3
        val (rate, blocks) = if (rateCode == 3) (RATES.getOrNull(second) ?: return null) / 2 to 6
        else RATES[rateCode] to EAC3_BLOCKS[second]
        return Frame(p, length, if (dependent) 0 else blocks * 256, rate)
    }

    private fun at(d: ByteArray, i: Int) = d[i].toInt() and 0xFF
}

/** Pasa PCM de cualquier cantidad de canales a estéreo. */
internal object Downmix {

    private const val SIDE = 0.7071f

    /** Orden de canales de Android: izquierdo, derecho, centro, graves, traseros, laterales. */
    fun toStereo(pcm: ShortArray, length: Int, channels: Int): ShortArray {
        if (channels == 2) return pcm.copyOf(length - length % 2)
        val frames = length / channels.coerceAtLeast(1)
        val out = ShortArray(frames * 2)
        // Con todo sumado se pasaría del máximo: se baja lo justo para que no sature
        val surround = (channels - 4).coerceAtLeast(0) / 2
        val gain = if (channels <= 2) 1f else 1f / (1f + SIDE + SIDE * surround)
        for (f in 0 until frames) {
            val base = f * channels
            if (channels == 1) {
                out[f * 2] = pcm[base]
                out[f * 2 + 1] = pcm[base]
                continue
            }
            val center = pcm[base + 2] * SIDE
            var left = pcm[base] + center
            var right = pcm[base + 1] + center
            var c = if (channels >= 6) 4 else 3
            while (c < channels) {
                val rightIndex = if (c + 1 < channels) c + 1 else c
                left += pcm[base + c] * SIDE
                right += pcm[base + rightIndex] * SIDE
                c += 2
            }
            out[f * 2] = clip(left * gain)
            out[f * 2 + 1] = clip(right * gain)
        }
        return out
    }

    private fun clip(v: Float) = v.roundToInt().coerceIn(-32_768, 32_767).toShort()
}

/**
 * Reloj del sonido convertido: cada bloque AAC tiene un largo fijo, así que el tiempo se cuenta por
 * muestras y solo se vuelve a enganchar al original si se corrió (un hueco, un segmento perdido).
 */
internal class SampleClock(private val sampleRate: Int) {
    private var anchor = Long.MIN_VALUE
    private var samples = 0L

    /** Tiempo (en ticks de 90 kHz) del bloque que empieza ahora, si el original dice [sourcePts]. */
    fun next(sourcePts: Long, blockSamples: Int): Long {
        val expected = if (anchor == Long.MIN_VALUE) sourcePts else anchor + samples * 90_000L / sampleRate
        if (anchor == Long.MIN_VALUE || abs(expected - sourcePts) > MAX_DRIFT) {
            anchor = sourcePts
            samples = blockSamples.toLong()
            return sourcePts
        }
        samples += blockSamples
        return expected
    }

    private companion object {
        /** 80 ms: menos que esto no se nota en los labios. */
        const val MAX_DRIFT = 7_200L
    }
}

/**
 * Tiempos de decodificación (DTS) para los cuadros que entrega MediaExtractor, que solo dice el de
 * presentación. Sin ellos, una TV muestra los cuadros B desordenados.
 */
internal class DtsBuilder(private val lookahead: Int = 24) {
    private val waiting = ArrayDeque<Long>()
    private val sorted = java.util.PriorityQueue<Long>()
    private var delay = Long.MIN_VALUE
    private var last = Long.MIN_VALUE

    /** Agrega un cuadro (en orden de decodificación); devuelve los DTS que ya se pueden calcular, en orden. */
    fun push(pts: Long): List<Long> {
        waiting += pts
        sorted += pts
        return if (waiting.size > lookahead) listOf(pop()) else emptyList()
    }

    fun finish(): List<Long> = List(waiting.size) { pop() }

    private fun pop(): Long {
        if (delay == Long.MIN_VALUE) {
            val order = sorted.sorted()
            delay = waiting.indices.maxOf { order[it] - waiting[it] }.coerceAtLeast(0L)
        }
        val pts = waiting.removeFirst()
        var dts = minOf(sorted.poll()!! - delay, pts)
        if (last != Long.MIN_VALUE && dts <= last) dts = minOf(last + 1, maxOf(pts, last + 1))
        last = dts
        return dts
    }
}
