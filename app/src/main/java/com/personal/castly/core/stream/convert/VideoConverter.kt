package com.personal.castly.core.stream.convert

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import com.personal.castly.core.stream.remux.EsKind
import com.personal.castly.core.stream.remux.EsSample
import com.personal.castly.core.stream.remux.EsTrack
import com.personal.castly.core.stream.remux.Nal

/**
 * Cualquier imagen que Android sepa leer -> H.264 de hasta 1080p, con los subtítulos dibujados
 * encima si hay. Los cuadros van de códec a códec por la placa de video, sin pasar por memoria.
 */
internal class VideoConverter(
    private val source: EsTrack,
    private val cues: ((Long) -> String?)?
) : TrackConverter {

    override val output = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)

    private val mime = mimeOf(source)
    private var checked: MediaCodec? = openDecoder(mime)
    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private var renderer: FrameRenderer? = null
    private var parameters = ByteArray(0)
    private var sourceSize = 1920 to 1080
    private val info = MediaCodec.BufferInfo()

    override fun convert(sample: EsSample, emit: (EsSample) -> Unit) {
        val codec = decoder ?: startDecoder(sample) ?: return // hasta el primer cuadro completo no se puede empezar
        val index = awaitInput(codec) { drainDecoder(codec, emit); drainEncoder(emit) }
        val buffer = codec.getInputBuffer(index)!!
        if (sample.data.size > buffer.capacity()) throw ConversionException("un cuadro del video es demasiado grande")
        buffer.clear()
        buffer.put(sample.data)
        codec.queueInputBuffer(index, 0, sample.data.size, ticksToUs(sample.pts), 0)
        drainDecoder(codec, emit)
        drainEncoder(emit)
    }

    private fun startDecoder(first: EsSample): MediaCodec? {
        if (!first.keyframe) return null
        val config = source.config
        val found = if (config == null) VideoParameters.of(source.streamType, first.data) else null
        if (config == null && found == null && (source.streamType == EsTrack.STREAM_H264 || source.streamType == EsTrack.STREAM_HEVC)) return null
        val width = config?.width?.takeIf { it > 0 } ?: found?.width ?: 1920
        val height = config?.height?.takeIf { it > 0 } ?: found?.height ?: 1080
        sourceSize = width to height
        val codec = checked ?: openDecoder(mime)
        checked = null
        decoder = codec
        val target = FrameRenderer(config?.rotation ?: 0).also { renderer = it }
        val format = MediaFormat.createVideoFormat(mime, width, height).withCsd(config?.csd ?: found?.csd.orEmpty())
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height * 3 / 4, first.data.size * 2, 512 * 1024))
        // HDR: que el decodificador lo pase a colores comunes; si no sabe, lo ignora
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        try {
            codec.configure(format, target.decoderSurface, null, 0)
            codec.start()
        } catch (e: Exception) {
            throw ConversionException("no se pudo abrir la imagen ${codecName(mime)} de ${width}x$height", e)
        }
        return codec
    }

    private fun drainDecoder(codec: MediaCodec, emit: (EsSample) -> Unit, waitUs: Long = 0): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                val width = if (f.containsKey("crop-right")) f.getInteger("crop-right") - f.int("crop-left", 0) + 1 else f.int(MediaFormat.KEY_WIDTH, sourceSize.first)
                val height = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom") - f.int("crop-top", 0) + 1 else f.int(MediaFormat.KEY_HEIGHT, sourceSize.second)
                sourceSize = width to height
                continue
            }
            if (index < 0) return false
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val visible = info.size > 0
            val ptsUs = info.presentationTimeUs
            if (visible && encoder == null) startEncoder()
            codec.releaseOutputBuffer(index, visible)
            if (visible) {
                renderer!!.draw(ptsUs * 1_000, cues?.invoke(usToTicks(ptsUs)))
                drainEncoder(emit)
            }
            if (eos) return true
        }
    }

    private fun startEncoder() {
        val rotated = (source.config?.rotation ?: 0) % 180 != 0
        val (w, h) = if (rotated) sourceSize.second to sourceSize.first else sourceSize
        val (width, height) = Conversion.outputSize(w, h)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, Conversion.videoBitrate(width, height))
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Lo más rápido que pueda: la TV tiene que ir recibiendo por adelantado
            setInteger(MediaFormat.KEY_PRIORITY, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            renderer!!.attachEncoder(codec.createInputSurface(), width, height)
            codec.start()
        } catch (e: Exception) {
            codec.shutdown()
            throw ConversionException("este celular no pudo convertir la imagen a ${width}x$height", e)
        }
        encoder = codec
    }

    private fun drainEncoder(emit: (EsSample) -> Unit, waitUs: Long = 0): Boolean {
        val codec = encoder ?: return true
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) return false
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (info.size > 0) {
                val buffer = codec.getOutputBuffer(index)!!
                buffer.position(info.offset)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    parameters = ByteArray(info.size).also { buffer.get(it) }
                } else {
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val aud = Nal.aud(EsTrack.STREAM_H264)
                    val head = if (key) aud + parameters else aud
                    val data = head.copyOf(head.size + info.size)
                    buffer.get(data, head.size, info.size)
                    val pts = usToTicks(info.presentationTimeUs)
                    emit(EsSample(output, pts, pts, key, data))
                }
            }
            codec.releaseOutputBuffer(index, false)
            if (eos) return true
        }
    }

    override fun flush(emit: (EsSample) -> Unit) {
        val codec = decoder ?: return
        try {
            codec.queueInputBuffer(awaitInput(codec) { drainDecoder(codec, emit); drainEncoder(emit) }, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            awaitEnd { drainDecoder(codec, emit, CODEC_WAIT_US) }
            encoder?.let {
                it.signalEndOfInputStream()
                awaitEnd { drainEncoder(emit, CODEC_WAIT_US) }
            }
        } finally {
            close()
        }
    }

    override fun close() {
        checked?.shutdown()
        decoder?.shutdown()
        encoder?.shutdown()
        renderer?.release()
        checked = null
        decoder = null
        encoder = null
        renderer = null
    }
}
