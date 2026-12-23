package com.personal.castly.core.stream.remux

import com.personal.castly.core.stream.convert.CodecConfig

/**
 * Pistas y muestras "sueltas" (elementary streams) que se sacan de un segmento fMP4, TS o de
 * audio empaquetado, para volver a armarlas juntas en un MPEG-TS propio ([TsMuxer]).
 *
 * Los tiempos van en ticks de 90 kHz (los del MPEG-TS), sin recortar a 33 bits.
 */
enum class EsKind { VIDEO, AUDIO }

class EsTrack(
    val kind: EsKind,
    /** stream_type del PMT: 0x1B H.264, 0x24 HEVC, 0x0F AAC (ADTS), 0x03/0x04 MP3, 0x81 AC-3, 0x87 E-AC-3. */
    val streamType: Int,
    /** ES_info del PMT tal como venía (idioma, AC-3 en DVB...). */
    val descriptors: ByteArray = ByteArray(0),
    /** Datos para abrir el decodificador, cuando la pista se puede convertir en el celular. */
    val config: CodecConfig? = null
) {
    /** stream_id del PES: video 0xE0, audio MPEG 0xC0, AC-3 y otros privados 0xBD. */
    val streamId: Int get() = when {
        kind == EsKind.VIDEO -> 0xE0
        streamType == STREAM_AAC || streamType == STREAM_MP3 || streamType == STREAM_MP2 || streamType == STREAM_AAC_LATM -> 0xC0
        else -> 0xBD
    }

    fun sameFormat(other: EsTrack) =
        kind == other.kind && streamType == other.streamType && config?.mime == other.config?.mime

    companion object {
        const val STREAM_MP3 = 0x03
        const val STREAM_MP2 = 0x04
        const val STREAM_AAC = 0x0F
        const val STREAM_AAC_LATM = 0x11
        const val STREAM_H264 = 0x1B
        const val STREAM_HEVC = 0x24
        const val STREAM_AC3 = 0x81
        const val STREAM_EAC3 = 0x87
        /** No existe en un MPEG-TS: solo sirve si el celular la convierte antes. */
        const val STREAM_NEEDS_CONVERSION = 0x100
    }
}

/** Un cuadro de video (Annex B, con los parámetros delante si es keyframe) o de audio (ADTS en AAC). */
class EsSample(val track: EsTrack, val pts: Long, val dts: Long, val keyframe: Boolean, val data: ByteArray)

/** Lo que salió de un segmento. */
class Demuxed(val tracks: List<EsTrack>, val samples: List<EsSample>) {
    fun of(kind: EsKind) = Demuxed(tracks.filter { it.kind == kind }, samples.filter { it.track.kind == kind })
}

/** Video o audio que no se puede pasar a MPEG-TS (AV1, VP9, Opus, DRM...). */
class UnsupportedMediaException(message: String) : java.io.IOException(message)

internal object Nal {
    private val AUD_H264 = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())
    private val AUD_HEVC = byteArrayOf(0, 0, 0, 1, 0x46, 0x01, 0x50)

    /** Delimitador de cuadro: algunos decodificadores de TVs lo necesitan para separar cuadros. */
    fun aud(streamType: Int) = if (streamType == EsTrack.STREAM_HEVC) AUD_HEVC else AUD_H264

    fun type(streamType: Int, header: Int) =
        if (streamType == EsTrack.STREAM_HEVC) (header shr 1) and 0x3F else header and 0x1F

    fun isAud(streamType: Int, type: Int) = if (streamType == EsTrack.STREAM_HEVC) type == 35 else type == 9
    fun isParameterSet(streamType: Int, type: Int) = if (streamType == EsTrack.STREAM_HEVC) type in 32..34 else type == 7 || type == 8
    fun isKeyframe(streamType: Int, type: Int) = if (streamType == EsTrack.STREAM_HEVC) type in 16..21 else type == 5

    /** Tipos de NAL de un cuadro en Annex B (busca los códigos de inicio 00 00 01). */
    fun typesAnnexB(streamType: Int, data: ByteArray, length: Int = data.size, limit: Int = 8): List<Int> {
        val end = length.coerceIn(0, data.size)
        val types = ArrayList<Int>()
        var i = 0
        while (i + 3 < end && types.size < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                types += type(streamType, data[i + 3].toInt() and 0xFF)
                i += 3
            } else {
                i++
            }
        }
        return types
    }
}
