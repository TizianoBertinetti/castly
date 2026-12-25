package com.personal.castly.core.stream.convert

import android.media.MediaCodec
import android.media.MediaFormat
import com.personal.castly.core.stream.remux.EsTrack
import com.personal.castly.core.stream.remux.TsDemuxer
import java.nio.ByteBuffer

internal const val CODEC_WAIT_US = 10_000L
/** Sin que el códec acepte ni entregue nada en este tiempo, se da por trabado. */
internal const val CODEC_STUCK_NS = 6_000_000_000L

internal fun ticksToUs(ticks: Long): Long = ticks * 100 / 9
internal fun usToTicks(us: Long): Long = (us * 9 + 50) / 100

internal fun mimeOf(track: EsTrack): String = track.config?.mime ?: when (track.streamType) {
    EsTrack.STREAM_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
    EsTrack.STREAM_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
    0x01, 0x02 -> MediaFormat.MIMETYPE_VIDEO_MPEG2
    0x10 -> MediaFormat.MIMETYPE_VIDEO_MPEG4
    EsTrack.STREAM_AAC -> MediaFormat.MIMETYPE_AUDIO_AAC
    EsTrack.STREAM_MP3, EsTrack.STREAM_MP2 -> MediaFormat.MIMETYPE_AUDIO_MPEG
    EsTrack.STREAM_EAC3 -> MediaFormat.MIMETYPE_AUDIO_EAC3
    // 0x06 con descriptor de DVB: el tag 0x7A es E-AC-3 (puede venir después del idioma)
    0x06 -> if (TsDemuxer.hasDescriptor(track.descriptors, 0x7A)) MediaFormat.MIMETYPE_AUDIO_EAC3 else MediaFormat.MIMETYPE_AUDIO_AC3
    else -> MediaFormat.MIMETYPE_AUDIO_AC3
}

/** Nombre del formato para los mensajes. */
internal fun codecName(mime: String): String = when (mime) {
    MediaFormat.MIMETYPE_AUDIO_AC3 -> "Dolby Digital"
    MediaFormat.MIMETYPE_AUDIO_EAC3 -> "Dolby Digital Plus"
    "audio/vnd.dts", "audio/vnd.dts.hd" -> "DTS"
    "audio/true-hd" -> "Dolby TrueHD"
    MediaFormat.MIMETYPE_VIDEO_HEVC -> "H.265"
    "video/av01" -> "AV1"
    MediaFormat.MIMETYPE_VIDEO_VP9 -> "VP9"
    else -> mime.substringAfter('/').uppercase()
}

internal fun openDecoder(mime: String): MediaCodec = try {
    MediaCodec.createDecoderByType(mime)
} catch (e: Exception) {
    throw ConversionException("este celular no puede leer ${codecName(mime)}", e)
}

internal fun MediaFormat.withCsd(csd: List<ByteArray>): MediaFormat = apply {
    csd.forEachIndexed { i, bytes -> setByteBuffer("csd-$i", ByteBuffer.wrap(bytes)) }
}

internal fun MediaFormat.int(key: String, default: Int): Int = if (containsKey(key)) getInteger(key) else default

internal fun MediaCodec.shutdown() {
    runCatching { stop() }
    runCatching { release() }
}

internal object AndroidConverters : ConverterFactory {
    override fun audio(track: EsTrack): TrackConverter = AudioConverter(track)
    override fun video(track: EsTrack, cues: ((Long) -> String?)?): TrackConverter = VideoConverter(track, cues)
}
