package com.personal.castly.core.stream.convert

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.personal.castly.core.stream.ScreenMirrorMuxer
import com.personal.castly.core.stream.remux.EsKind
import com.personal.castly.core.stream.remux.EsSample
import com.personal.castly.core.stream.remux.EsTrack
import java.nio.ByteOrder

/** Cualquier sonido que Android sepa leer -> AAC estéreo, que entienden todas las TVs. */
internal class AudioConverter(private val source: EsTrack) : TrackConverter {

    override val output = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)

    private val mime = mimeOf(source)
    private val isDolby = mime == MediaFormat.MIMETYPE_AUDIO_AC3 || mime == MediaFormat.MIMETYPE_AUDIO_EAC3
    // Se abre ya: si el celular no trae el decodificador hay que saberlo antes de anunciar la pista
    private var decoder: MediaCodec? = openDecoder(mime)
    private var decoderStarted = false
    private var encoder: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()

    private var channels = 2
    private var sampleRate = 48_000
    private var clock = SampleClock(sampleRate)
    private var pending = ShortArray(BLOCK * 8)
    private var pendingSize = 0
    private var pendingPts = 0L

    override fun convert(sample: EsSample, emit: (EsSample) -> Unit) {
        if (!isDolby) return feed(sample.data, 0, sample.data.size, sample.pts, emit)
        var pts = sample.pts
        for (frame in DolbyFrames.split(sample.data)) {
            if (!decoderStarted) sampleRate = frame.sampleRate
            feed(sample.data, frame.offset, frame.length, pts, emit)
            pts += frame.samples * 90_000L / frame.sampleRate
        }
    }

    private fun feed(data: ByteArray, offset: Int, length: Int, pts: Long, emit: (EsSample) -> Unit) {
        val codec = startDecoder()
        val index = awaitInput(codec) { drainDecoder(codec, emit) }
        val buffer = codec.getInputBuffer(index)!!
        if (length > buffer.capacity()) throw ConversionException("un cuadro de sonido es demasiado grande")
        buffer.clear()
        buffer.put(data, offset, length)
        codec.queueInputBuffer(index, 0, length, ticksToUs(pts), 0)
        drainDecoder(codec, emit)
    }

    private fun startDecoder(): MediaCodec {
        val codec = decoder ?: openDecoder(mime).also { decoder = it }
        if (decoderStarted) return codec
        val config = source.config
        val format = MediaFormat.createAudioFormat(
            mime,
            config?.sampleRate?.takeIf { it > 0 } ?: sampleRate,
            config?.channels?.takeIf { it > 0 } ?: if (isDolby) 6 else 2
        ).withCsd(config?.csd.orEmpty())
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        if (config == null && source.streamType == EsTrack.STREAM_AAC) format.setInteger(MediaFormat.KEY_IS_ADTS, 1)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            throw ConversionException("no se pudo abrir el sonido ${codecName(mime)}", e)
        }
        decoderStarted = true
        return codec
    }

    /** true cuando salió el último bloque. */
    private fun drainDecoder(codec: MediaCodec, emit: (EsSample) -> Unit, waitUs: Long = 0): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val rate = codec.outputFormat.int(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                channels = codec.outputFormat.int(MediaFormat.KEY_CHANNEL_COUNT, channels)
                if (encoder != null && rate != sampleRate) finishEncoder(emit)
                if (rate != sampleRate || encoder == null) {
                    sampleRate = rate
                    clock = SampleClock(rate)
                }
                continue
            }
            if (index < 0) return false
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val size = info.size
            val pts = usToTicks(info.presentationTimeUs)
            val pcm = if (size > 0) ShortArray(size / 2).also {
                val buffer = codec.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + size)
                buffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(it)
            } else null
            codec.releaseOutputBuffer(index, false)
            if (pcm != null) onPcm(Downmix.toStereo(pcm, pcm.size, channels), pts, emit)
            if (eos) return true
        }
    }

    private fun onPcm(stereo: ShortArray, pts: Long, emit: (EsSample) -> Unit) {
        if (pendingSize + stereo.size > pending.size) pending = pending.copyOf((pendingSize + stereo.size) * 2)
        // El tiempo del primer sonido que espera, contando para atrás desde el que acaba de llegar
        pendingPts = pts - (pendingSize / 2) * 90_000L / sampleRate
        System.arraycopy(stereo, 0, pending, pendingSize, stereo.size)
        pendingSize += stereo.size
        var used = 0
        while (pendingSize - used >= BLOCK * 2) {
            encode(used, BLOCK * 2, pendingPts + (used / 2) * 90_000L / sampleRate, emit)
            used += BLOCK * 2
        }
        System.arraycopy(pending, used, pending, 0, pendingSize - used)
        pendingSize -= used
    }

    private fun encode(from: Int, count: Int, sourcePts: Long, emit: (EsSample) -> Unit) {
        val codec = encoder ?: openEncoder().also { encoder = it }
        val index = awaitInput(codec) { drainEncoder(codec, emit) }
        val buffer = codec.getInputBuffer(index)!!
        buffer.clear()
        buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(pending, from, count)
        codec.queueInputBuffer(index, 0, count * 2, ticksToUs(clock.next(sourcePts, count / 2)), 0)
        drainEncoder(codec, emit)
    }

    private fun openEncoder(): MediaCodec {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, BLOCK * 4)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.shutdown()
            throw ConversionException("no se pudo convertir el sonido a AAC", e)
        }
        return codec
    }

    private fun drainEncoder(codec: MediaCodec, emit: (EsSample) -> Unit, waitUs: Long = 0): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) return false
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val data = ByteArray(7 + info.size)
                ScreenMirrorMuxer.writeAdtsHeader(data, sampleRate, 2, info.size)
                val buffer = codec.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.get(data, 7, info.size)
                val pts = usToTicks(info.presentationTimeUs)
                emit(EsSample(output, pts, pts, true, data))
            }
            codec.releaseOutputBuffer(index, false)
            if (eos) return true
        }
    }

    private fun finishEncoder(emit: (EsSample) -> Unit) {
        val codec = encoder ?: return
        encoder = null
        try {
            codec.queueInputBuffer(awaitInput(codec) { drainEncoder(codec, emit) }, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            awaitEnd { drainEncoder(codec, emit, CODEC_WAIT_US) }
        } finally {
            codec.shutdown()
        }
    }

    override fun flush(emit: (EsSample) -> Unit) {
        val codec = decoder ?: return
        if (!decoderStarted) return
        try {
            codec.queueInputBuffer(awaitInput(codec) { drainDecoder(codec, emit) }, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            awaitEnd { drainDecoder(codec, emit, CODEC_WAIT_US) }
            if (pendingSize > 0) encode(0, pendingSize, pendingPts, emit)
            pendingSize = 0
            finishEncoder(emit)
        } finally {
            close()
            clock = SampleClock(sampleRate)
        }
    }

    override fun close() {
        decoder?.shutdown()
        encoder?.shutdown()
        decoder = null
        encoder = null
        decoderStarted = false
        pendingSize = 0
    }

    private companion object {
        /** Muestras por canal de un bloque AAC. */
        const val BLOCK = 1024
        const val BITRATE = 192_000
    }
}

/** Espera un buffer de entrada libre, vaciando la salida mientras tanto (si no, el códec se traba). */
internal inline fun awaitInput(codec: MediaCodec, drain: () -> Unit): Int {
    val start = System.nanoTime()
    while (true) {
        val index = codec.dequeueInputBuffer(CODEC_WAIT_US)
        if (index >= 0) return index
        drain()
        checkAlive(start)
    }
}

internal inline fun awaitEnd(drain: () -> Boolean) {
    val start = System.nanoTime()
    while (!drain()) checkAlive(start)
}

internal fun checkAlive(startNs: Long) {
    if (Thread.interrupted()) throw InterruptedException()
    if (System.nanoTime() - startNs > CODEC_STUCK_NS) throw ConversionException("el conversor del celular dejó de responder")
}
