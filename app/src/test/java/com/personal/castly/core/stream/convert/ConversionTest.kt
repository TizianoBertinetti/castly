package com.personal.castly.core.stream.convert

import com.personal.castly.core.stream.Subtitles
import com.personal.castly.core.stream.remux.EsKind
import com.personal.castly.core.stream.remux.EsSample
import com.personal.castly.core.stream.remux.EsTrack
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversionTest {

    private fun ac3(sizeCode: Int = 20): ByteArray { // 192 kbps a 48 kHz: 768 bytes
        val length = 768
        return ByteArray(length).also {
            it[0] = 0x0B; it[1] = 0x77; it[4] = sizeCode.toByte(); it[5] = (8 shl 3).toByte()
        }
    }

    private fun eac3(length: Int, dependent: Boolean = false): ByteArray = ByteArray(length).also {
        val words = length / 2 - 1
        it[0] = 0x0B; it[1] = 0x77
        it[2] = ((if (dependent) 0x40 else 0) or (words shr 8)).toByte()
        it[3] = words.toByte(); it[4] = 0x30; it[5] = (16 shl 3).toByte()
    }

    @Test
    fun `separa los cuadros Dolby que vienen juntos`() {
        val frames = DolbyFrames.split(ac3() + ac3())
        assertEquals(listOf(0, 768), frames.map { it.offset })
        assertTrue(frames.all { it.length == 768 && it.samples == 1536 && it.sampleRate == 48_000 })
        // Basura al principio y un cuadro cortado al final
        assertEquals(listOf(3), DolbyFrames.split(byteArrayOf(1, 2, 3) + ac3() + ac3().copyOf(100)).map { it.offset })
    }

    @Test
    fun `los canales extra de un E-AC-3 van con su cuadro principal`() {
        val frames = DolbyFrames.split(eac3(400) + eac3(200, dependent = true) + eac3(400))
        assertEquals(listOf(600, 400), frames.map { it.length })
        assertTrue(frames.all { it.samples == 1536 })
    }

    @Test
    fun `el 5_1 pasa a estereo sin saturar`() {
        val loud = ShortArray(6) { 32_767 }
        val out = Downmix.toStereo(loud, 6, 6)
        assertEquals(2, out.size)
        assertTrue(out.all { it > 32_000 })
        // Solo centro: suena igual de los dos lados
        val center = Downmix.toStereo(shortArrayOf(0, 0, 10_000, 0, 0, 0), 6, 6)
        assertEquals(center[0], center[1])
        assertTrue(center[0] > 0)
        assertArrayEquals(shortArrayOf(5, 5, 6, 6), Downmix.toStereo(shortArrayOf(5, 6), 2, 1))
    }

    @Test
    fun `el reloj cuenta por muestras y se reengancha ante un hueco`() {
        val clock = SampleClock(48_000)
        assertEquals(1000L, clock.next(1000, 1024))
        assertEquals(2920L, clock.next(3000, 1024))
        assertEquals(100_000L, clock.next(100_000, 1024))
        assertEquals(101_920L, clock.next(101_900, 1024))
    }

    @Test
    fun `calcula tiempos de decodificacion con cuadros B`() {
        val pts = listOf(0L, 3, 1, 2, 6, 4, 5, 9, 7, 8).map { it * 3000 }
        val builder = DtsBuilder(lookahead = 4)
        val dts = pts.flatMap(builder::push) + builder.finish()
        assertEquals(pts.size, dts.size)
        assertTrue(dts.zipWithNext().all { (a, b) -> a < b })
        assertTrue(dts.zip(pts).all { (d, p) -> d <= p })
    }

    @Test
    fun `no agranda y no pasa de 1080p`() {
        assertEquals(1920 to 1080, Conversion.outputSize(3840, 2160))
        assertEquals(1920 to 1080, Conversion.outputSize(1920, 1080))
        assertEquals(1280 to 720, Conversion.outputSize(1280, 720))
        val (w, h) = Conversion.outputSize(1080, 1920)
        assertEquals(1080, h)
        assertEquals(608, w)
        assertEquals(1920 to 800, Conversion.outputSize(3840, 1600))
    }

    private class FakeConverter(override val output: EsTrack, val delay: Boolean = false) : TrackConverter {
        var held: EsSample? = null
        var closed = false
        override fun convert(sample: EsSample, emit: (EsSample) -> Unit) {
            val next = EsSample(output, sample.pts, sample.pts, true, sample.data)
            if (delay) { held?.let(emit); held = next } else emit(next)
        }
        override fun flush(emit: (EsSample) -> Unit) { held?.let(emit); held = null }
        override fun close() { closed = true }
    }

    private class FakeFactory(val audioFails: Boolean = false) : ConverterFactory {
        val made = ArrayList<FakeConverter>()
        override fun audio(track: EsTrack): TrackConverter {
            if (audioFails) throw ConversionException("sin DTS")
            return FakeConverter(EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC), delay = true).also { made += it }
        }
        override fun video(track: EsTrack, cues: ((Long) -> String?)?): TrackConverter =
            FakeConverter(EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)).also { made += it }
    }

    private val h264 = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
    private val hevc = EsTrack(EsKind.VIDEO, EsTrack.STREAM_HEVC)
    private val dolby = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AC3)
    private fun sample(track: EsTrack, pts: Long = 0) = EsSample(track, pts, pts, true, ByteArray(1))

    @Test
    fun `solo convierte lo que hace falta`() {
        val factory = FakeFactory()
        val converter = SampleConverter(Conversion(ConvertMode.AUDIO), factory)
        assertSame(h264, converter.outputOf(h264))
        assertSame(hevc, converter.outputOf(hevc))
        assertEquals(EsTrack.STREAM_AAC, converter.outputOf(dolby)!!.streamType)
        val out = ArrayList<EsSample>()
        converter.convert(listOf(sample(h264), sample(dolby), sample(dolby, 9)), out::add)
        assertEquals(listOf(EsTrack.STREAM_H264, EsTrack.STREAM_AAC), out.map { it.track.streamType })
        converter.flush(out::add)
        assertEquals(9L, out.last().pts)
        assertEquals("un solo conversor para toda la pista", 1, factory.made.size)
        converter.close()
        assertTrue(factory.made.single().closed)
    }

    @Test
    fun `con todo convierte la imagen, y con subtitulos tambien el H264`() {
        assertEquals(EsTrack.STREAM_H264, SampleConverter(Conversion(ConvertMode.ALL), FakeFactory()).outputOf(hevc)!!.streamType)
        assertSame(h264, SampleConverter(Conversion(burnSubtitles = true), FakeFactory()).outputOf(h264))
        val burning = FakeFactory()
        SampleConverter(Conversion(burnSubtitles = true), burning, cues = { "hola" }).outputOf(h264)
        assertEquals(1, burning.made.size)
    }

    @Test
    fun `si el celular no puede con el sonido lo manda como vino`() {
        val problems = ArrayList<String>()
        val converter = SampleConverter(Conversion(ConvertMode.ALL), FakeFactory(audioFails = true), onProblem = { problems += it })
        assertSame(dolby, converter.outputOf(dolby))
        assertEquals(listOf("sin DTS"), problems)
        // Pero lo que no entra en un MPEG-TS no se puede mandar así
        assertNull(converter.outputOf(EsTrack(EsKind.AUDIO, EsTrack.STREAM_NEEDS_CONVERSION)))
    }

    @Test
    fun `una imagen imposible de mandar avisa`() {
        val factory = object : ConverterFactory {
            override fun audio(track: EsTrack) = throw ConversionException("no")
            override fun video(track: EsTrack, cues: ((Long) -> String?)?) = throw ConversionException("no hay AV1")
        }
        val av1 = EsTrack(EsKind.VIDEO, EsTrack.STREAM_NEEDS_CONVERSION)
        assertThrows(ConversionException::class.java) { SampleConverter(Conversion(ConvertMode.ALL), factory).outputOf(av1) }
    }

    @Test
    fun `encuentra la linea del momento con su desfase`() {
        var track = Subtitles.Track(
            listOf(Subtitles.Cue(1000, 3000, "uno"), Subtitles.Cue(2000, 4000, "dos"), Subtitles.Cue(9000, 9500, "tres")), "prueba", null
        )
        val finder = CueFinder { track }
        assertNull(finder.at(500))
        assertEquals("uno", finder.at(1500))
        assertEquals("uno\ndos", finder.at(2500))
        assertEquals("dos", finder.at(3000))
        assertNull(finder.at(5000))
        track = track.withShift(1000)
        assertEquals("uno", finder.at(2500))
        assertFalse(finder.at(9200) == "tres")
    }

    @Test
    fun `lee el tamano y los parametros de un cuadro H264`() {
        // SPS y PPS de libx264 para 640x360, y un cuadro IDR
        val sps = "6764001eacd940a02ff9610000030001000003003c8f162d96".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val start = byteArrayOf(0, 0, 0, 1)
        val frame = start + byteArrayOf(9, 0x10) + start + sps + start + byteArrayOf(0x68, 1, 2) + start + byteArrayOf(0x65, 5)
        val found = VideoParameters.of(EsTrack.STREAM_H264, frame)!!
        assertEquals(640 to 360, found.width to found.height)
        assertEquals(2, found.csd.size)
        assertArrayEquals(start + sps, found.csd[0])
        assertNull(VideoParameters.of(EsTrack.STREAM_H264, start + byteArrayOf(0x41, 5)))
    }

    @Test
    fun `el sonido espera a la imagen que sale con demora`() {
        val video = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
        val audio = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
        val out = ArrayList<EsSample>()
        val hold = AudioHold(out)
        // El codificador recién entrega el primer cuadro cuando ya pasó un segundo de sonido
        (0L..90_000L step 9_000L).forEach { hold.add(sample(audio, it)) }
        assertTrue(out.isEmpty())
        hold.add(sample(video, 0))
        hold.add(sample(video, 18_000))
        assertEquals(listOf(0L, 0L, 18_000L, 9_000L, 18_000L), out.map { it.dts })
        hold.drain()
        assertEquals(90_000L, out.last().dts)
        assertEquals(13, out.size)
    }

    @Test
    fun `reconoce E-AC-3 aunque el descriptor venga despues del idioma`() {
        val language = byteArrayOf(0x0A, 4, 's'.code.toByte(), 'p'.code.toByte(), 'a'.code.toByte(), 0)
        fun track(descriptors: ByteArray) = EsTrack(EsKind.AUDIO, 0x06, descriptors)
        assertEquals("audio/eac3", mimeOf(track(language + byteArrayOf(0x7A, 1, 0))))
        assertEquals("audio/ac3", mimeOf(track(language + byteArrayOf(0x6A, 1, 0))))
    }

    @Test
    fun `al dibujar subtitulos se convierte el sonido que no entra en un TS`() {
        val burn = Conversion(burnSubtitles = true)
        val opus = EsTrack(EsKind.AUDIO, EsTrack.STREAM_NEEDS_CONVERSION)
        assertTrue(burn.convertsAudio(opus))
        assertFalse("el Dolby entra en el TS y va como vino", burn.convertsAudio(dolby))
        assertFalse(Conversion().convertsAudio(opus))
    }
}
