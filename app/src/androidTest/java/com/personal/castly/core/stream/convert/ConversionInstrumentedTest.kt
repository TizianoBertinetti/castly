package com.personal.castly.core.stream.convert

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Convierte archivos de verdad con los códecs del aparato y vuelve a leer lo que salió. */
@RunWith(AndroidJUnit4::class)
class ConversionInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun file(name: String): ExtractedFile {
        val bytes = instrumentation.context.assets.open("conversion/$name").use { it.readBytes() }
        return ExtractedFile(bytes.size.toLong()) { offset -> bytes.inputStream().apply { skip(offset) } }
    }

    private class Result(val file: File, val starts: List<Long>, val mimes: List<String>, val problems: List<String>)

    private fun convert(name: String, conversion: Conversion, startMs: Long = 0, cue: ((Long) -> String?)? = null): Result {
        val out = File(instrumentation.targetContext.cacheDir, "$name-$startMs-${cue != null}.ts")
        val starts = ArrayList<Long>()
        val problems = ArrayList<String>()
        out.outputStream().use { stream ->
            file(name).stream(conversion, startMs, AtomicBoolean(false), cue, { problems += it }) { at, bytes ->
                starts += at
                stream.write(bytes)
            }
        }
        val extractor = MediaExtractor()
        extractor.setDataSource(out.path)
        val mimes = (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty() }
        extractor.release()
        return Result(out, starts, mimes, problems)
    }

    private fun videoFrames(file: File): List<Long> {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
        extractor.selectTrack(track)
        val times = ArrayList<Long>()
        while (extractor.sampleTime >= 0) { times += extractor.sampleTime; if (!extractor.advance()) break }
        extractor.release()
        return times
    }

    private fun frameAt(file: File, ms: Long): Bitmap = MediaMetadataRetriever().run {
        setDataSource(file.path)
        val bitmap = getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)!!
        release()
        bitmap
    }

    /** Puntos blancos puros en la franja donde van los subtítulos. */
    private fun whiteBelow(bitmap: Bitmap): Int {
        var count = 0
        for (y in bitmap.height * 80 / 100 until bitmap.height * 96 / 100) for (x in bitmap.width / 4 until bitmap.width * 3 / 4) {
            val c = bitmap.getPixel(x, y)
            if (Color.red(c) > 235 && Color.green(c) > 235 && Color.blue(c) > 235) count++
        }
        return count
    }

    private val all = Conversion(ConvertMode.ALL)
    private val tvFormats = listOf("audio/mp4a-latm", "video/avc")

    private fun assertWholeVideo(result: Result) {
        assertEquals(result.problems.toString(), emptyList<String>(), result.problems)
        assertEquals(tvFormats, result.mimes.sorted())
        val frames = videoFrames(result.file)
        assertTrue("salieron ${frames.size} cuadros de 120", frames.size in 116..121)
        assertTrue("${result.starts}", result.starts.size >= 6 && result.starts.first() < 100)
    }

    @Test fun h265YOpusPasanAH264YAac() = assertWholeVideo(convert("hevc_opus.mp4", all))

    @Test fun vp9YOpusPasanAH264YAac() = assertWholeVideo(convert("vp9_opus.webm", all))

    @Test
    fun soloSonidoNoTocaLaImagen() {
        val file = file("h264_vorbis.mkv")
        assertTrue(file.needs(Conversion(ConvertMode.AUDIO), false))
        assertFalse(file("h264_aac.mp4").needs(all, false))
        assertWholeVideo(convert("h264_vorbis.mkv", Conversion(ConvertMode.AUDIO)))
    }

    @Test
    fun dibujaLosSubtitulosSoloCuandoCorresponde() {
        val result = convert("h264_aac.mp4", Conversion(burnSubtitles = true)) { ms -> if (ms in 2000..3500) "MMMM MMMM\nMMMM MMMM" else null }
        assertWholeVideo(result)
        val with = whiteBelow(frameAt(result.file, 2600))
        val without = whiteBelow(frameAt(result.file, 1000))
        assertTrue("con: $with, sin: $without", with > without + 400)
    }

    @Test
    fun arrancaDesdeLaMitad() {
        val file = file("hevc_opus.mp4")
        val start = file.startBefore(2.5)
        assertEquals(2.0, start, 0.15)
        val result = convert("hevc_opus.mp4", all, startMs = (start * 1000).toLong())
        assertTrue("${result.starts}", result.starts.first() in 1900..2100)
        assertTrue(videoFrames(result.file).size in 55..62)
    }

    @Test
    fun unVideoVerticalSaleDerecho() {
        val result = convert("girado.mp4", Conversion(burnSubtitles = true)) { "hola" }
        val frame = frameAt(result.file, 1000)
        assertTrue("${frame.width}x${frame.height}", frame.height > frame.width)
    }
}
