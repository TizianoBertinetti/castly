package com.personal.castly.core.stream.convert

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import com.personal.castly.core.stream.remux.EsKind
import com.personal.castly.core.stream.remux.EsSample
import com.personal.castly.core.stream.remux.EsTrack
import com.personal.castly.core.stream.remux.Fmp4Demuxer
import com.personal.castly.core.stream.remux.Nal
import com.personal.castly.core.stream.remux.TsMuxer
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Un archivo de video (del celular o de la web) que se manda como MPEG-TS, convirtiendo lo que haga falta. */
interface ConvertibleFile {
    val durationSec: Double
    /** Los formatos que trae, para el informe ("H.265 + DTS"). */
    val description: String
    /** Si con [conversion] hay algo que convertir; si no, conviene mandar el archivo tal cual. */
    fun needs(conversion: Conversion, hasSubtitles: Boolean): Boolean
    /** Segundo exacto del cuadro completo desde el que se puede arrancar para llegar a [sec]. */
    fun startBefore(sec: Double): Double
    /** Entrega el video en pedazos, con el momento (en ms) en que empieza cada uno. */
    fun stream(
        conversion: Conversion,
        startMs: Long,
        cancelled: AtomicBoolean,
        cueAt: ((Long) -> String?)?,
        onProblem: (String) -> Unit,
        sink: (startMs: Long, bytes: ByteArray) -> Unit
    )
}

/** Con MediaExtractor (MP4, MKV, WebM, TS, AVI según el celular). [open] abre el archivo desde un byte. */
internal class ExtractedFile(private val size: Long, private val open: (Long) -> InputStream) : ConvertibleFile {

    private class Track(val index: Int, val es: EsTrack, val format: MediaFormat, val adts: Fmp4Demuxer.AdtsConfig?, val parameters: ByteArray)

    private val tracks: List<Track>
    override val durationSec: Double
    override val description: String

    init {
        val opened = open()
        val extractor = opened.extractor
        try {
            val formats = (0 until extractor.trackCount).map { it to extractor.getTrackFormat(it) }
            fun first(prefix: String) = formats.firstOrNull { (_, f) -> f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith(prefix) }
            val video = first("video/") ?: throw ConversionException("el archivo no tiene imagen que se pueda leer")
            tracks = listOfNotNull(video, first("audio/")).map { (index, format) -> trackOf(index, format) }
            durationSec = formats.maxOf { (_, f) -> if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L } / 1_000_000.0
            description = tracks.joinToString(" + ") { codecName(it.format.getString(MediaFormat.KEY_MIME).orEmpty()) }
        } finally {
            opened.close()
        }
    }

    /** MediaExtractor no cierra su fuente: sin esto quedan abiertos el archivo o la descarga. */
    private class Opened(val extractor: MediaExtractor, val source: FileSource) {
        fun close() {
            extractor.release()
            source.close()
        }
    }

    private fun open(): Opened {
        val opened = Opened(MediaExtractor(), FileSource(size, open))
        try {
            opened.extractor.setDataSource(opened.source)
        } catch (e: Exception) {
            opened.close()
            throw ConversionException("no se pudo leer el archivo", e)
        }
        return opened
    }

    private fun trackOf(index: Int, format: MediaFormat): Track {
        val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
        val csd = generateSequence(0) { it + 1 }.map { "csd-$it" }.takeWhile { format.containsKey(it) }
            .map { key -> format.getByteBuffer(key)!!.duplicate().let { b -> b.rewind(); ByteArray(b.remaining()).also(b::get) } }.toList()
        val kind = if (mime.startsWith("video/")) EsKind.VIDEO else EsKind.AUDIO
        val adts = if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) csd.firstOrNull()?.let { Fmp4Demuxer.adtsConfig(it) } else null
        val rotation = format.int(MediaFormat.KEY_ROTATION, 0)
        val streamType = when {
            mime == MediaFormat.MIMETYPE_VIDEO_AVC -> EsTrack.STREAM_H264
            mime == MediaFormat.MIMETYPE_VIDEO_HEVC -> EsTrack.STREAM_HEVC
            mime == MediaFormat.MIMETYPE_AUDIO_AAC && adts != null -> EsTrack.STREAM_AAC
            mime == MediaFormat.MIMETYPE_AUDIO_MPEG || mime == "audio/mpeg-L2" -> EsTrack.STREAM_MP3
            mime == MediaFormat.MIMETYPE_AUDIO_AC3 -> EsTrack.STREAM_AC3
            mime == MediaFormat.MIMETYPE_AUDIO_EAC3 || mime == "audio/eac3-joc" -> EsTrack.STREAM_EAC3
            else -> EsTrack.STREAM_NEEDS_CONVERSION
        }
        val config = CodecConfig(
            mime, csd, format.int(MediaFormat.KEY_WIDTH, 0), format.int(MediaFormat.KEY_HEIGHT, 0), rotation,
            format.int(MediaFormat.KEY_SAMPLE_RATE, 0), format.int(MediaFormat.KEY_CHANNEL_COUNT, 0)
        )
        val parameters = if (kind == EsKind.VIDEO) csd.fold(ByteArray(0)) { all, part -> all + part } else ByteArray(0)
        return Track(index, EsTrack(kind, streamType, config = config), format, adts, parameters)
    }

    override fun needs(conversion: Conversion, hasSubtitles: Boolean): Boolean =
        (conversion.burnSubtitles && hasSubtitles) || tracks.any {
            (conversion.mode != ConvertMode.NONE && conversion.convertsAudio(it.es)) || (conversion.mode == ConvertMode.ALL && it.es.kind == EsKind.VIDEO && it.es.streamType != EsTrack.STREAM_H264)
        }

    override fun startBefore(sec: Double): Double {
        if (sec <= 0) return 0.0
        val opened = open()
        val extractor = opened.extractor
        return try {
            extractor.selectTrack(tracks.first().index)
            extractor.seekTo((sec * 1_000_000).toLong(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            // Para arriba y en ms enteros: truncado, la próxima búsqueda caería en el cuadro clave anterior
            (extractor.sampleTime.coerceAtLeast(0) + 999) / 1_000 / 1_000.0
        } finally {
            opened.close()
        }
    }

    override fun stream(
        conversion: Conversion,
        startMs: Long,
        cancelled: AtomicBoolean,
        cueAt: ((Long) -> String?)?,
        onProblem: (String) -> Unit,
        sink: (startMs: Long, bytes: ByteArray) -> Unit
    ) {
        val converter = SampleConverter(
            conversion, AndroidConverters,
            cues = cueAt?.let { at -> { ticks: Long -> at((ticks - Fmp4Demuxer.BASE_OFFSET) / 90) } },
            onProblem = onProblem
        )
        val opened = open()
        val extractor = opened.extractor
        try {
            val outputs = tracks.mapNotNull { t -> converter.outputOf(t.es) }
            if (outputs.none { it.kind == EsKind.VIDEO }) throw ConversionException("la imagen no se puede mandar sin convertirla")
            val muxer = TsMuxer(outputs)
            tracks.forEach { extractor.selectTrack(it.index) }
            extractor.seekTo(startMs * 1_000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val byIndex = tracks.associateBy { it.index }
            val dts = DtsBuilder()
            val undated = ArrayDeque<EsSample>()
            val ready = ArrayList<EsSample>()
            var chunkStart = Long.MIN_VALUE
            var buffer = java.nio.ByteBuffer.allocate(2 * 1024 * 1024)

            fun send(force: Boolean) {
                val from = ready.minOfOrNull { it.dts } ?: return
                if (chunkStart == Long.MIN_VALUE) chunkStart = from
                if (!force && ready.maxOf { it.dts } - from < CHUNK_TICKS) return
                ready.sortWith(compareBy<EsSample> { it.dts }.thenBy { if (it.track.kind == EsKind.VIDEO) 0 else 1 })
                sink(((from - Fmp4Demuxer.BASE_OFFSET) / 90).coerceAtLeast(0), muxer.mux(ready))
                ready.clear()
            }
            val hold = AudioHold(ready)
            val emit: (EsSample) -> Unit = { hold.add(it) }
            fun date(times: List<Long>) = times.forEach { time ->
                val s = undated.removeFirst()
                converter.convert(listOf(EsSample(s.track, s.pts, time, s.keyframe, s.data)), emit)
            }

            while (!cancelled.get()) {
                val index = extractor.sampleTrackIndex
                if (index < 0) break
                val track = byIndex[index]
                if (track != null) {
                    val needed = if (android.os.Build.VERSION.SDK_INT >= 28) extractor.sampleSize else 0L
                    if (needed > buffer.capacity()) {
                        if (needed > MAX_SAMPLE) throw ConversionException("un cuadro del archivo es demasiado grande")
                        buffer = java.nio.ByteBuffer.allocate(needed.toInt())
                    }
                    buffer.clear()
                    val length = extractor.readSampleData(buffer, 0)
                    if (length > 0) {
                        val raw = ByteArray(length).also { buffer.position(0); buffer.get(it) }
                        val pts = Fmp4Demuxer.BASE_OFFSET + usToTicks(extractor.sampleTime)
                        val key = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                        if (track.es.kind == EsKind.VIDEO) {
                            undated += EsSample(track.es, pts, pts, key, annexB(track, raw, key))
                            date(dts.push(pts))
                        } else {
                            val data = track.adts?.let { it.header(length) + raw } ?: raw
                            converter.convert(listOf(EsSample(track.es, pts, pts, true, data)), emit)
                        }
                    }
                }
                extractor.advance()
                send(force = false)
            }
            if (cancelled.get()) return
            date(dts.finish())
            converter.flush(emit)
            hold.drain()
            send(force = true)
        } finally {
            opened.close()
            converter.close()
        }
    }

    /** El extractor ya separa con códigos de inicio; faltan el delimitador y los parámetros. */
    private fun annexB(track: Track, data: ByteArray, key: Boolean): ByteArray {
        val type = track.es.streamType
        if (type != EsTrack.STREAM_H264 && type != EsTrack.STREAM_HEVC) return data
        val present = Nal.typesAnnexB(type, data)
        val aud = if (present.firstOrNull()?.let { Nal.isAud(type, it) } == true) ByteArray(0) else Nal.aud(type)
        val parameters = if (key && present.none { Nal.isParameterSet(type, it) }) track.parameters else ByteArray(0)
        return aud + parameters + data
    }

    private companion object {
        /** Medio segundo por pedazo: la TV recibe algo enseguida. */
        const val CHUNK_TICKS = 45_000L
        const val MAX_SAMPLE = 32L * 1024 * 1024
    }
}

/**
 * Deja leer cualquier parte del archivo. Guarda unas pocas lecturas abiertas: imagen, sonido e
 * índice suelen estar en lugares distintos y reabrir en cada salto sería lentísimo en la web.
 */
internal class FileSource(private val size: Long, private val open: (Long) -> InputStream) : MediaDataSource() {

    private class Cursor(val input: InputStream, var position: Long)

    private val cursors = ArrayDeque<Cursor>()

    override fun getSize(): Long = size

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= size) return -1
        val cursor = cursors.firstOrNull { position - it.position in 0..MAX_SKIP }?.also { cursors.remove(it) }
            ?: Cursor(open(position), position)
        try {
            while (cursor.position < position) {
                val skipped = cursor.input.skip(position - cursor.position)
                if (skipped > 0) cursor.position += skipped
                else if (cursor.input.read() >= 0) cursor.position++
                else {
                    runCatching { cursor.input.close() }
                    return -1
                }
            }
            var read = 0
            while (read < length) {
                val n = cursor.input.read(buffer, offset + read, length - read)
                if (n < 0) break
                read += n
            }
            cursor.position += read
            cursors.addLast(cursor)
            while (cursors.size > MAX_CURSORS) runCatching { cursors.removeFirst().input.close() }
            return if (read == 0) -1 else read
        } catch (e: java.io.IOException) {
            runCatching { cursor.input.close() }
            throw e
        }
    }

    @Synchronized
    override fun close() {
        cursors.forEach { runCatching { it.input.close() } }
        cursors.clear()
    }

    private companion object {
        const val MAX_CURSORS = 4
        const val MAX_SKIP = 256L * 1024
    }
}
