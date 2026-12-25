package com.personal.castly.cast

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.personal.castly.core.stream.ScreenMirrorHub
import com.personal.castly.core.stream.ScreenMirrorMuxer
import com.personal.castly.core.stream.remux.EsTrack
import com.personal.castly.core.stream.remux.Nal
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

data class ScreenMirrorConfig(
    val maxHeight: Int = 720,
    val includeAudio: Boolean = false
)

/**
 * Captura la pantalla (y opcionalmente el audio interno en Android 10+) mediante `MediaProjection`,
 * codifica a H.264 / AAC por hardware ([MediaCodec]) y alimenta [ScreenMirrorHub] en MPEG-TS vivo,
 * adaptando orientación y resolución automáticamente sin cortar la sesión con el TV.
 */
internal class ScreenMirrorController(
    context: Context,
    private val hub: ScreenMirrorHub,
    private val config: ScreenMirrorConfig,
    private val onSystemStop: () -> Unit
) {
    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val videoCodecLock = Any()
    private val stopped = AtomicBoolean(false)

    private var projection: MediaProjection? = null
    private var displayManager: DisplayManager? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioRecord: AudioRecord? = null
    private var audioCodec: MediaCodec? = null
    private var videoThread: Thread? = null
    private var audioPcmThread: Thread? = null
    private var audioOutThread: Thread? = null

    @Volatile private var currentTargetSize: Pair<Int, Int> = 0 to 0
    @Volatile private var pendingResize: Triple<Int, Int, Int>? = null
    @Volatile private var hasCapturedContentBounds = false
    private var scheduledResizeRunnable: Runnable? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            val firstStop = !stopped.get()
            stop()
            if (firstStop) onSystemStop()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (stopped.get() || width <= 0 || height <= 0) return
            hasCapturedContentBounds = true
            val dpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            scheduleResize(width, height, dpi)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || stopped.get() || hasCapturedContentBounds) return
            val (w, h, dpi) = screenMetrics()
            scheduleResize(w, h, dpi)
        }
    }

    fun start(resultCode: Int, data: Intent) {
        val mgr = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mgr.getMediaProjection(resultCode, data)
            ?: throw IOException("No se pudo iniciar la captura de pantalla")
        projection = proj
        if (stopped.get()) {
            // Se detuvo mientras Android entregaba la captura: stop() ya pasó y no la vio
            projection = null
            runCatching { proj.stop() }
            throw IOException("Se detuvo la transmisión de pantalla")
        }
        try {
            // Obligatorio en Android 14+ antes de crear el VirtualDisplay
            proj.registerCallback(projectionCallback, mainHandler)

            val (screenW, screenH, dpi) = screenMetrics()
            val (targetW, targetH) = ScreenMirrorMuxer.computeTargetSize(screenW, screenH, config.maxHeight)
            val vCodec = configureVideoEncoder(targetW, targetH, config.maxHeight)
            val surface = vCodec.createInputSurface()
            synchronized(videoCodecLock) {
                videoCodec = vCodec
                inputSurface = surface
                currentTargetSize = targetW to targetH
            }
            vCodec.start()

            virtualDisplay = proj.createVirtualDisplay(
                "CastlyScreenMirror",
                targetW,
                targetH,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
            displayManager = (appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.also {
                it.registerDisplayListener(displayListener, mainHandler)
            }

            val audioSession = startOptionalAudio(proj)
            val muxer = ScreenMirrorMuxer(withAudio = audioSession != null)

            hub.onRequestKeyframe = {
                synchronized(videoCodecLock) {
                    val activeCodec = videoCodec
                    if (activeCodec != null && !stopped.get()) {
                        runCatching {
                            activeCodec.setParameters(
                                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                            )
                        }
                    }
                }
            }

            videoThread = Thread({ drainVideo(vCodec, muxer) }, "screen-video-enc").apply {
                isDaemon = true
                start()
            }

            if (audioSession != null) {
                val (rec, aCodec) = audioSession
                audioRecord = rec
                audioCodec = aCodec
                rec.startRecording()
                audioPcmThread = Thread({ pumpAudio(rec, aCodec) }, "screen-audio-pcm").apply {
                    isDaemon = true
                    start()
                }
                audioOutThread = Thread({ drainAudio(aCodec, muxer) }, "screen-audio-enc").apply {
                    isDaemon = true
                    start()
                }
            }
            Log.i(TAG, "Captura iniciada ${targetW}x$targetH @${if (audioSession != null) "video+audio" else "solo-video"}")
        } catch (t: Throwable) {
            stop()
            throw t
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        hub.onRequestKeyframe = null
        hub.close("transmisión detenida")

        scheduledResizeRunnable?.let { mainHandler.removeCallbacks(it) }
        scheduledResizeRunnable = null
        pendingResize = null
        hasCapturedContentBounds = false
        val dm = displayManager
        displayManager = null
        if (dm != null) {
            runCatching { dm.unregisterDisplayListener(displayListener) }
        }

        videoThread?.interrupt()
        audioPcmThread?.interrupt()
        audioOutThread?.interrupt()

        runCatching { audioRecord?.stop() } // destraba el read()
        // Los codificadores se sueltan recién cuando nadie los está leyendo: antes podía cerrarse la app
        for (thread in listOf(videoThread, audioPcmThread, audioOutThread)) {
            if (thread != null && thread !== Thread.currentThread()) runCatching { thread.join(THREAD_EXIT_MS) }
        }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        val vdToRelease: VirtualDisplay?
        val surfaceToRelease: Surface?
        val vCodecToRelease: MediaCodec?
        synchronized(videoCodecLock) {
            vdToRelease = virtualDisplay
            virtualDisplay = null
            surfaceToRelease = inputSurface
            inputSurface = null
            vCodecToRelease = videoCodec
            videoCodec = null
        }
        runCatching { vdToRelease?.release() }
        runCatching { surfaceToRelease?.release() }
        runCatching { vCodecToRelease?.stop() }
        runCatching { vCodecToRelease?.release() }

        val proj = projection
        projection = null
        if (proj != null) {
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
    }

    private fun scheduleResize(srcW: Int, srcH: Int, dpi: Int) {
        val target = ScreenMirrorMuxer.computeTargetSize(srcW, srcH, config.maxHeight)
        mainHandler.post {
            if (stopped.get()) return@post
            scheduledResizeRunnable?.let { mainHandler.removeCallbacks(it) }
            scheduledResizeRunnable = null
            if (target == currentTargetSize) return@post
            val task = Runnable {
                scheduledResizeRunnable = null
                if (!stopped.get() && target != currentTargetSize) {
                    pendingResize = Triple(target.first, target.second, dpi)
                }
            }
            scheduledResizeRunnable = task
            mainHandler.postDelayed(task, RESIZE_DEBOUNCE_MS)
        }
    }

    private fun reconfigureVideoEncoder(
        oldCodec: MediaCodec,
        targetW: Int,
        targetH: Int,
        dpi: Int,
        muxer: ScreenMirrorMuxer
    ): MediaCodec {
        var newCodec: MediaCodec? = null
        var newSurface: Surface? = null
        return try {
            newCodec = configureVideoEncoder(targetW, targetH, config.maxHeight)
            newSurface = newCodec.createInputSurface()
            newCodec.start()

            val oldSurface: Surface?
            synchronized(videoCodecLock) {
                val vd = virtualDisplay
                if (stopped.get() || vd == null) {
                    runCatching { newSurface.release() }
                    runCatching { newCodec.stop() }
                    runCatching { newCodec.release() }
                    return oldCodec
                }
                vd.setSurface(null)
                vd.resize(targetW, targetH, dpi)
                vd.setSurface(newSurface)
                muxer.onVideoReset()
                oldSurface = inputSurface
                inputSurface = newSurface
                videoCodec = newCodec
                currentTargetSize = targetW to targetH
            }

            runCatching { oldSurface?.release() }
            runCatching { oldCodec.stop() }
            runCatching { oldCodec.release() }
            Log.i(TAG, "Orientación actualizada a ${targetW}x$targetH")
            newCodec
        } catch (e: Exception) {
            runCatching { newSurface?.release() }
            runCatching { newCodec?.stop() }
            runCatching { newCodec?.release() }
            Log.w(TAG, "No se pudo rotar el encoder a ${targetW}x$targetH: ${e.message}")
            oldCodec
        }
    }

    private fun screenMetrics(): Triple<Int, Int, Int> {
        val dpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(160)
        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val mode = display.mode
            if (mode.physicalWidth > 0 && mode.physicalHeight > 0) {
                val (w, h) = ScreenMirrorMuxer.orientedSize(mode.physicalWidth, mode.physicalHeight, display.rotation)
                return Triple(w.coerceAtLeast(320), h.coerceAtLeast(320), dpi)
            }
        }
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(320), bounds.height().coerceAtLeast(320), dpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels.coerceAtLeast(320), metrics.heightPixels.coerceAtLeast(320), dpi)
        }
    }

    private fun configureVideoEncoder(width: Int, height: Int, maxHeight: Int): MediaCodec {
        val fps = if (maxHeight >= 720) 30 else 24
        val bitrate = if (maxHeight >= 720) 3_500_000 else 2_000_000
        fun buildFormat(withProfile: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_US)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            }
            if (withProfile) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
            }
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(buildFormat(withProfile = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return codec
        } catch (e: Exception) {
            Log.w(TAG, "Perfil Main rechazado (${e.message}), reintentando sin perfil explícito")
            runCatching { codec.reset() }
            codec.configure(buildFormat(withProfile = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return codec
        }
    }

    private fun startOptionalAudio(proj: MediaProjection): Pair<AudioRecord, MediaCodec>? {
        if (!config.includeAudio || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val granted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return null
        return try {
            createInternalAudioSession(proj)
        } catch (e: Exception) {
            Log.w(TAG, "Audio interno no disponible, continúa solo video: ${e.message}")
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun createInternalAudioSession(proj: MediaProjection): Pair<AudioRecord, MediaCodec> {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AUDIO_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AUDIO_FRAME_BYTES)
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf * 2, AUDIO_FRAME_BYTES * 4))
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IOException("AudioRecord no se pudo inicializar")
        }

        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, AUDIO_CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_FRAME_BYTES * 2)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (t: Throwable) {
            runCatching { codec.release() }
            runCatching { record.release() }
            throw t
        }
        return record to codec
    }

    private fun drainVideo(initialCodec: MediaCodec, muxer: ScreenMirrorMuxer) {
        val info = MediaCodec.BufferInfo()
        var scratch = ByteArray(64 * 1024)
        var activeCodec = initialCodec
        try {
            while (!stopped.get() && !Thread.currentThread().isInterrupted) {
                val resize = pendingResize
                if (resize != null) {
                    pendingResize = null
                    val (nextW, nextH, dpi) = resize
                    if ((nextW to nextH) != currentTargetSize) {
                        activeCodec = reconfigureVideoEncoder(activeCodec, nextW, nextH, dpi, muxer)
                    }
                }
                val index = activeCodec.dequeueOutputBuffer(info, CODEC_POLL_US)
                if (index < 0) continue
                try {
                    val size = info.size
                    if (size > 0) {
                        val buffer = activeCodec.getOutputBuffer(index)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + size)
                            if (scratch.size < size) {
                                scratch = ByteArray(maxOf(size, scratch.size * 2))
                            }
                            buffer.get(scratch, 0, size)
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig && Nal.typesAnnexB(EsTrack.STREAM_H264, scratch, size).none { Nal.isKeyframe(EsTrack.STREAM_H264, it) || it == 1 }) {
                                muxer.onVideoConfig(scratch, size)
                            } else if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0) {
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                muxer.onVideoFrame(scratch, size, info.presentationTimeUs, isKey)?.let { frame ->
                                    hub.publish(frame.bytes, frame.isKeyframe)
                                }
                            }
                        }
                    }
                } finally {
                    activeCodec.releaseOutputBuffer(index, false)
                }
            }
        } catch (e: IllegalStateException) {
            if (!stopped.get()) Log.w(TAG, "Encoder de video detenido: ${e.message}")
        } catch (e: Exception) {
            if (!stopped.get()) Log.e(TAG, "Error en encoder de video: ${e.message}")
        }
    }

    private fun pumpAudio(record: AudioRecord, codec: MediaCodec) {
        val pcm = ByteArray(AUDIO_FRAME_BYTES)
        var lastPtsUs = 0L
        try {
            while (!stopped.get() && !Thread.currentThread().isInterrupted) {
                val read = record.read(pcm, 0, pcm.size)
                if (read <= 0) continue
                val inIdx = codec.dequeueInputBuffer(CODEC_POLL_US)
                if (inIdx < 0) continue
                val inBuf = codec.getInputBuffer(inIdx) ?: continue
                inBuf.clear()
                val toWrite = minOf(read, inBuf.remaining())
                inBuf.put(pcm, 0, toWrite)
                val nowUs = System.nanoTime() / 1000L
                val ptsUs = if (nowUs > lastPtsUs) nowUs else lastPtsUs + 1L
                lastPtsUs = ptsUs
                codec.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
            }
        } catch (e: IllegalStateException) {
            if (!stopped.get()) Log.w(TAG, "Captura de audio detenida: ${e.message}")
        } catch (e: Exception) {
            if (!stopped.get()) Log.e(TAG, "Error leyendo audio interno: ${e.message}")
        }
    }

    private fun drainAudio(codec: MediaCodec, muxer: ScreenMirrorMuxer) {
        val info = MediaCodec.BufferInfo()
        var scratch = ByteArray(2048)
        try {
            while (!stopped.get() && !Thread.currentThread().isInterrupted) {
                val index = codec.dequeueOutputBuffer(info, CODEC_POLL_US)
                if (index < 0) continue
                try {
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val size = info.size
                    if (!isConfig && !isEos && size > 0) {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + size)
                            if (scratch.size < size) {
                                scratch = ByteArray(maxOf(size, scratch.size * 2))
                            }
                            buffer.get(scratch, 0, size)
                            muxer.onAudioFrame(scratch, size, info.presentationTimeUs, AUDIO_SAMPLE_RATE, AUDIO_CHANNELS)?.let { ts ->
                                hub.publish(ts, isKeyframe = false)
                            }
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            }
        } catch (e: IllegalStateException) {
            if (!stopped.get()) Log.w(TAG, "Encoder de audio detenido: ${e.message}")
        } catch (e: Exception) {
            if (!stopped.get()) Log.e(TAG, "Error en encoder de audio: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ScreenMirrorCtrl"
        private const val CODEC_POLL_US = 20_000L
        private const val REPEAT_FRAME_US = 1_000_000L
        private const val THREAD_EXIT_MS = 400L
        private const val RESIZE_DEBOUNCE_MS = 250L
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val AUDIO_CHANNELS = 2
        private const val AUDIO_BITRATE = 128_000
        private const val AUDIO_FRAME_BYTES = 4096
    }
}
