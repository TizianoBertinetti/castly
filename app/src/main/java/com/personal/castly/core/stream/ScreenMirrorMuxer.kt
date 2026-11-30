package com.personal.castly.core.stream

import com.personal.castly.core.stream.remux.EsKind
import com.personal.castly.core.stream.remux.EsSample
import com.personal.castly.core.stream.remux.EsTrack
import com.personal.castly.core.stream.remux.Nal
import com.personal.castly.core.stream.remux.TsMuxer
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Empaquetador puro JVM para transmitir la pantalla en vivo por MPEG-TS:
 *  - Reutiliza [TsMuxer] (`writePatPmt` + `writeSample`) para H.264 Annex-B y AAC ADTS.
 *  - Cachea SPS/PPS (`onVideoConfig`) y los antepone + AUD delante de cada IDR.
 *  - Descarta cuadros P anteriores al primer keyframe para que cualquier TV arranque limpio.
 */
class ScreenMirrorMuxer(val withAudio: Boolean) {

    data class MuxedFrame(val bytes: ByteArray, val isKeyframe: Boolean)

    private val videoTrack = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
    private val audioTrack = if (withAudio) EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC) else null
    private val muxer = TsMuxer(listOfNotNull(videoTrack, audioTrack))
    private val out = ByteArrayOutputStream(8192)
    private val lock = Any()

    private var cachedConfig: ByteArray? = null
    private var videoPayloadBuf = ByteArray(64 * 1024)
    private var preparedVideoLen = 0
    private var adtsBuf = ByteArray(1024)
    private var basePtsUs: Long = -1L
    private var sawKeyframe: Boolean = false
    private var awaitingVideoKeyframe: Boolean = true
    private var lastVideoTicks: Long = -1L

    fun onVideoConfig(configAnnexB: ByteArray, length: Int = configAnnexB.size) {
        val safeLen = length.coerceIn(0, configAnnexB.size)
        if (safeLen == 0) return
        val normalized = ensureAnnexB(configAnnexB, safeLen)
        synchronized(lock) {
            cachedConfig = normalized
        }
    }

    /** Reinicia la cabecera H.264 esperada tras cambiar resolución/orientación sin cortar el audio ni el TS. */
    fun onVideoReset() {
        synchronized(lock) {
            cachedConfig = null
            awaitingVideoKeyframe = true
        }
    }

    fun onVideoFrame(data: ByteArray, ptsUs: Long, isKeyframeFlag: Boolean): MuxedFrame? =
        onVideoFrame(data, data.size, ptsUs, isKeyframeFlag)

    fun onVideoFrame(data: ByteArray, length: Int, ptsUs: Long, isKeyframeFlag: Boolean): MuxedFrame? {
        val safeLen = length.coerceIn(0, data.size)
        if (safeLen == 0) return null
        val types = Nal.typesAnnexB(EsTrack.STREAM_H264, data, safeLen)
        if (types.isNotEmpty() && types.all { Nal.isParameterSet(EsTrack.STREAM_H264, it) || Nal.isAud(EsTrack.STREAM_H264, it) }) {
            onVideoConfig(data, safeLen)
            return null
        }
        val isKey = isKeyframeFlag || types.any { Nal.isKeyframe(EsTrack.STREAM_H264, it) }
        synchronized(lock) {
            if (!isKey && awaitingVideoKeyframe) return null
            var ticks = toTicks90kLocked(ptsUs)
            if (lastVideoTicks >= 0L && ticks <= lastVideoTicks) {
                ticks = lastVideoTicks + MIN_VIDEO_STEP_TICKS
            }
            val payloadBuf = prepareVideoPayloadLocked(data, safeLen, types, isKey, cachedConfig)
            out.reset()
            if (isKey) muxer.writePatPmt(out)
            muxer.writeSample(out, videoTrack, ticks, ticks, isKey, payloadBuf, preparedVideoLen)
            lastVideoTicks = ticks
            if (isKey) {
                sawKeyframe = true
                awaitingVideoKeyframe = false
            }
            return MuxedFrame(out.toByteArray(), isKey)
        }
    }

    fun onAudioFrame(rawAac: ByteArray, ptsUs: Long, sampleRate: Int, channelCount: Int): ByteArray? =
        onAudioFrame(rawAac, rawAac.size, ptsUs, sampleRate, channelCount)

    fun onAudioFrame(rawAac: ByteArray, length: Int, ptsUs: Long, sampleRate: Int, channelCount: Int): ByteArray? {
        val track = audioTrack ?: return null
        val safeLen = length.coerceIn(0, rawAac.size)
        if (safeLen == 0) return null
        synchronized(lock) {
            if (!sawKeyframe) return null
            val ticks = toTicks90kLocked(ptsUs)
            val total = 7 + safeLen
            val dst = ensureCapacity(adtsBuf, total).also { adtsBuf = it }
            writeAdtsHeader(dst, sampleRate, channelCount, safeLen)
            System.arraycopy(rawAac, 0, dst, 7, safeLen)
            out.reset()
            muxer.writeSample(out, track, ticks, ticks, true, dst, total)
            return out.toByteArray()
        }
    }

    private fun prepareVideoPayloadLocked(
        data: ByteArray,
        length: Int,
        types: List<Int>,
        isKey: Boolean,
        config: ByteArray?
    ): ByteArray {
        val aud = Nal.aud(EsTrack.STREAM_H264)
        val hasAud = types.firstOrNull()?.let { Nal.isAud(EsTrack.STREAM_H264, it) } == true
        val extraConfig = if (isKey && 7 !in types) config else null
        if (hasAud && extraConfig == null) {
            preparedVideoLen = length
            return data
        }
        if (!hasAud && extraConfig == null) {
            val total = aud.size + length
            val dst = ensureCapacity(videoPayloadBuf, total).also { videoPayloadBuf = it }
            System.arraycopy(aud, 0, dst, 0, aud.size)
            System.arraycopy(data, 0, dst, aud.size, length)
            preparedVideoLen = total
            return dst
        }
        val cfg = extraConfig!!
        if (!hasAud) {
            val total = aud.size + cfg.size + length
            val dst = ensureCapacity(videoPayloadBuf, total).also { videoPayloadBuf = it }
            System.arraycopy(aud, 0, dst, 0, aud.size)
            System.arraycopy(cfg, 0, dst, aud.size, cfg.size)
            System.arraycopy(data, 0, dst, aud.size + cfg.size, length)
            preparedVideoLen = total
            return dst
        }
        val total = cfg.size + length
        val dst = ensureCapacity(videoPayloadBuf, total).also { videoPayloadBuf = it }
        val secondStart = findNextStartCode(data, length, fromIndex = 3)
        if (secondStart > 0) {
            System.arraycopy(data, 0, dst, 0, secondStart)
            System.arraycopy(cfg, 0, dst, secondStart, cfg.size)
            System.arraycopy(data, secondStart, dst, secondStart + cfg.size, length - secondStart)
        } else {
            System.arraycopy(cfg, 0, dst, 0, cfg.size)
            System.arraycopy(data, 0, dst, cfg.size, length)
        }
        preparedVideoLen = total
        return dst
    }

    private fun toTicks90kLocked(ptsUs: Long): Long {
        if (basePtsUs < 0L) basePtsUs = ptsUs
        return (START_PTS_TICKS + ((ptsUs - basePtsUs) * 90L) / 1000L).coerceAtLeast(MIN_PTS_TICKS)
    }

    companion object {
        private const val START_PTS_TICKS = 90_000L
        private const val MIN_PTS_TICKS = 63_000L
        private const val MIN_VIDEO_STEP_TICKS = 3_000L
        private val SAMPLE_RATES = intArrayOf(
            96_000, 88_200, 64_000, 48_000, 44_100, 32_000,
            24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350
        )

        /** Paquete MPEG-TS nulo (PID 0x1FFF) para mantener viva la conexión si la pantalla no cambia. */
        val NULL_TS_PACKET: ByteArray = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47
            this[1] = 0x1F
            this[2] = 0xFF.toByte()
            this[3] = 0x10
        }

        /** Header ADTS de 7 bytes (AAC-LC) antepuesto a un cuadro crudo del encoder. */
        fun buildAdtsHeader(sampleRate: Int, channelCount: Int, payloadSize: Int): ByteArray =
            ByteArray(7).also { writeAdtsHeader(it, sampleRate, channelCount, payloadSize) }

        internal fun writeAdtsHeader(dst: ByteArray, sampleRate: Int, channelCount: Int, payloadSize: Int) {
            val frameLength = 7 + payloadSize.coerceAtLeast(0)
            val freqIdx = SAMPLE_RATES.indexOf(sampleRate).let { if (it >= 0) it else 4 }
            val ch = channelCount.coerceIn(1, 7)
            val profileMinusOne = 1 // AAC-LC = 2 - 1
            dst[0] = 0xFF.toByte()
            dst[1] = 0xF1.toByte()
            dst[2] = ((profileMinusOne shl 6) or (freqIdx shl 2) or (ch shr 2)).toByte()
            dst[3] = (((ch and 3) shl 6) or ((frameLength shr 11) and 0x03)).toByte()
            dst[4] = ((frameLength shr 3) and 0xFF).toByte()
            dst[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
            dst[6] = 0xFC.toByte()
        }

        /**
         * Ajusta ancho y alto físicos naturales según la rotación del display
         * (`Surface.ROTATION_90 == 1` y `Surface.ROTATION_270 == 3` intercambian ejes).
         */
        fun orientedSize(naturalWidth: Int, naturalHeight: Int, rotation: Int): Pair<Int, Int> {
            val w = naturalWidth.coerceAtLeast(16)
            val h = naturalHeight.coerceAtLeast(16)
            return if (rotation == 1 || rotation == 3) h to w else w to h
        }

        /** Dimensiones pares múltiplos de 16 para [MediaCodec], acotadas sin deformar la pantalla. */
        fun computeTargetSize(srcWidth: Int, srcHeight: Int, maxShortEdge: Int): Pair<Int, Int> {
            val safeW = srcWidth.coerceAtLeast(16)
            val safeH = srcHeight.coerceAtLeast(16)
            val targetShort = maxShortEdge.coerceAtLeast(160)
            val targetLong = (targetShort * 16) / 9
            val landscape = safeW >= safeH
            val limitW = if (landscape) targetLong else targetShort
            val limitH = if (landscape) targetShort else targetLong
            val scale = minOf(limitW.toDouble() / safeW.toDouble(), limitH.toDouble() / safeH.toDouble(), 1.0)
            val maxAlignedW = ((limitW / 16) * 16).coerceAtLeast(160)
            val maxAlignedH = ((limitH / 16) * 16).coerceAtLeast(160)
            val w = (((safeW * scale).roundToInt() + 8) / 16 * 16).coerceIn(160, maxAlignedW)
            val h = (((safeH * scale).roundToInt() + 8) / 16 * 16).coerceIn(160, maxAlignedH)
            return w to h
        }

        private fun ensureCapacity(buf: ByteArray, required: Int): ByteArray =
            if (buf.size >= required) buf else ByteArray(maxOf(required, buf.size * 2))

        private fun ensureAnnexB(bytes: ByteArray, length: Int): ByteArray {
            if (length >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                (bytes[2] == 1.toByte() || (bytes[2] == 0.toByte() && bytes[3] == 1.toByte()))
            ) {
                return bytes.copyOf(length)
            }
            return ByteArray(4 + length).apply {
                this[3] = 1
                System.arraycopy(bytes, 0, this, 4, length)
            }
        }

        private fun findNextStartCode(data: ByteArray, length: Int, fromIndex: Int): Int {
            var i = fromIndex.coerceAtLeast(1)
            val end = length.coerceAtMost(data.size)
            while (i + 3 < end) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    return if (i > 0 && data[i - 1] == 0.toByte()) i - 1 else i
                }
                i++
            }
            return -1
        }
    }
}
