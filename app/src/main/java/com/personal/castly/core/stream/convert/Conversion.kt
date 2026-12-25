package com.personal.castly.core.stream.convert

import com.personal.castly.core.stream.remux.EsKind
import com.personal.castly.core.stream.remux.EsTrack

/** Qué se convierte en el celular antes de mandar a una TV. Se elige por TV; de fábrica, nada. */
enum class ConvertMode {
    /** Se manda como viene. */
    NONE,
    /** El sonido que muchas TVs no entienden (Dolby, DTS, Opus...) pasa a AAC. Gasta poco. */
    AUDIO,
    /** Además, la imagen que no es H.264 pasa a H.264. Usa más batería y calienta. */
    ALL;

    companion object {
        fun fromStored(name: String?): ConvertMode = entries.firstOrNull { it.name == name } ?: NONE
    }
}

/** El pedido completo de conversión de un envío. */
data class Conversion(
    val mode: ConvertMode = ConvertMode.NONE,
    /** Dibujar los subtítulos sobre la imagen, para las TVs que no los muestran. */
    val burnSubtitles: Boolean = false
) {
    val isActive: Boolean get() = mode != ConvertMode.NONE || burnSubtitles

    fun convertsAudio(track: EsTrack): Boolean =
        track.kind == EsKind.AUDIO && track.streamType !in TV_AUDIO &&
            // Al dibujar subtítulos se arma un MPEG-TS: lo que ahí no entra se convierte igual, o la tele queda muda
            (mode != ConvertMode.NONE || (burnSubtitles && track.streamType == EsTrack.STREAM_NEEDS_CONVERSION))

    fun convertsVideo(track: EsTrack, hasSubtitles: Boolean): Boolean =
        track.kind == EsKind.VIDEO &&
            ((mode == ConvertMode.ALL && track.streamType != EsTrack.STREAM_H264) || (burnSubtitles && hasSubtitles) ||
                // Un MPEG-TS no dice que el video está girado: si hay que armar uno, se endereza
                (isActive && track.config?.rotation ?: 0 != 0))

    companion object {
        val NONE = Conversion()
        /** Lo que reproduce cualquier TV: esto no se toca. */
        private val TV_AUDIO = setOf(EsTrack.STREAM_AAC, EsTrack.STREAM_MP3, EsTrack.STREAM_MP2, EsTrack.STREAM_AAC_LATM)
        const val MAX_WIDTH = 1920
        const val MAX_HEIGHT = 1080

        /** Tamaño de salida: el del video, sin pasar de 1080p, en múltiplos de 16 que aceptan todos los codificadores. */
        fun outputSize(width: Int, height: Int): Pair<Int, Int> {
            val w = width.coerceAtLeast(16)
            val h = height.coerceAtLeast(16)
            val scale = minOf(1.0, MAX_WIDTH.toDouble() / w, MAX_HEIGHT.toDouble() / h)
            fun align(value: Double, max: Int) = ((value + 8).toInt() / 16 * 16).coerceIn(16, max)
            // 1080 no es múltiplo de 16 y es el tamaño más común: los codificadores lo aceptan igual
            fun side(value: Int, max: Int) = (value * scale).let { if (it >= max - 8) max.toDouble() else it }
                .let { if (it.toInt() == max) max else align(it, max) }
            return side(w, MAX_WIDTH) to side(h, MAX_HEIGHT)
        }

        /** Bits por segundo para que no se note la pérdida en una TV: 8 Mbps en 1080p, 4 en 720p. */
        fun videoBitrate(width: Int, height: Int): Int =
            (width.toLong() * height * 4).coerceIn(1_500_000L, 8_000_000L).toInt()
    }
}

/** Lo que falta saber de una pista para abrir su decodificador (además del tipo). */
class CodecConfig(
    val mime: String,
    /** csd-0, csd-1... tal como los espera MediaCodec. */
    val csd: List<ByteArray> = emptyList(),
    val width: Int = 0,
    val height: Int = 0,
    val rotation: Int = 0,
    val sampleRate: Int = 0,
    val channels: Int = 0
)

/** El celular no puede convertir esto (no trae el decodificador, o falló). */
class ConversionException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)
