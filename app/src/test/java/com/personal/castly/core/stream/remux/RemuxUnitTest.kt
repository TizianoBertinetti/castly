package com.personal.castly.core.stream.remux

import com.personal.castly.core.stream.HlsMediaPlaylist
import com.personal.castly.core.stream.convert.Conversion
import com.personal.castly.core.stream.convert.ConvertMode
import com.personal.castly.core.stream.convert.ConverterFactory
import com.personal.castly.core.stream.convert.SampleConverter
import com.personal.castly.core.stream.convert.TrackConverter
import com.personal.castly.core.stream.HlsSegment
import com.personal.castly.core.stream.HlsStreamer
import com.personal.castly.core.stream.HlsVariant
import com.personal.castly.core.stream.lab.TsAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Piezas chicas del remuxer; el armado completo se prueba con ffmpeg en HlsStreamerLabTest. */
class RemuxUnitTest {

    @Test
    fun `CRC-32 de MPEG-2`() {
        // Valor de referencia del CRC-32/MPEG-2 para "123456789"
        val data = "123456789".toByteArray()
        assertEquals(0x0376E6E7, TsMuxer.crc32(data, 0, data.size))
    }

    @Test
    fun `ADTS desde el AudioSpecificConfig`() {
        // AAC-LC 44,1 kHz estéreo: 0x12 0x10
        val lc = Fmp4Demuxer.adtsConfig(byteArrayOf(0x12, 0x10))
        assertEquals(2, lc.profile)
        assertEquals(4, lc.frequencyIndex)
        assertEquals(2, lc.channels)
        val header = lc.header(100)
        assertEquals(0xFF, header[0].toInt() and 0xFF)
        assertEquals(0xF1, header[1].toInt() and 0xFF)
        val length = ((header[3].toInt() and 0x03) shl 11) or ((header[4].toInt() and 0xFF) shl 3) or ((header[5].toInt() and 0xE0) shr 5)
        assertEquals(107, length)

        // HE-AAC (objeto 5) con núcleo LC a 24 kHz: se manda como LC a la frecuencia del núcleo
        val he = Fmp4Demuxer.adtsConfig(byteArrayOf(0x2B, 0x11, 0x88.toByte(), 0x00))
        assertEquals(2, he.profile)
        assertEquals(6, he.frequencyIndex)
    }

    @Test
    fun `cada paquete del TS mide 188 y arranca con 0x47`() {
        val video = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
        val audio = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
        val muxer = TsMuxer(listOf(video, audio))
        val samples = listOf(
            EsSample(video, 903_600, 900_000, true, ByteArray(5000) { 1 }),
            EsSample(audio, 900_000, 900_000, true, ByteArray(183) { 2 }), // justo un byte menos que un paquete
            EsSample(audio, 902_000, 902_000, true, ByteArray(1) { 3 }),
        )
        val ts = muxer.mux(samples)
        assertEquals(0, ts.size % 188)
        for (i in ts.indices step 188) assertEquals(0x47.toByte(), ts[i])
        val report = com.personal.castly.core.stream.lab.TsAnalyzer.analyze(ts)
        assertTrue(report.hasVideo && report.hasAudio)
        assertEquals(0, report.syncErrors)

        // Modo streaming (writePatPmt + writeSample) debe producir exactamente los mismos bytes TS
        val streamMuxer = TsMuxer(listOf(video, audio))
        val streamOut = ByteArrayOutputStream()
        streamMuxer.writePatPmt(streamOut)
        samples.forEach { streamMuxer.writeSample(streamOut, it) }
        assertTrue(ts.contentEquals(streamOut.toByteArray()))
    }

    @Test
    fun `scaleTo90k no desborda Long con tfdt grandes`() {
        val timescale = 1_000_000L
        val seconds = 1_700_000_000L
        assertEquals(seconds * 90_000L, Fmp4Demuxer.scaleTo90k(seconds * timescale, timescale))
    }

    @Test
    fun `TsMuxer escribe version_number del PMT correctamente`() {
        val video = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
        for ((version, expected) in listOf(0 to 0, 1 to 1, 31 to 31, 32 to 0)) {
            val ts = TsMuxer(listOf(video), pmtVersion = version).mux(emptyList())
            val pmtPacketOffset = 188
            val versionField = (ts[pmtPacketOffset + 5 + 5].toInt() ushr 1) and 0x1F
            assertEquals("pmtVersion=$version", expected, versionField)
            assertEquals(0, com.personal.castly.core.stream.lab.TsAnalyzer.analyze(ts).syncErrors)
        }
    }

    @Test
    fun `Box children con largesize extremo no entra en loop ni desborda`() {
        val raw = ByteArray(24)
        // offset 8: size = 1 (64-bit largesize), type = "free", largesize = Long.MAX_VALUE - 7
        putInt(raw, 8, 1)
        "free".toByteArray(Charsets.ISO_8859_1).copyInto(raw, 12)
        val huge = Long.MAX_VALUE - 7L
        putInt(raw, 16, (huge ushr 32).toInt())
        putInt(raw, 20, huge.toInt())

        val boxes = Box.children(raw, 8, raw.size)
        assertEquals(1, boxes.size)
        assertEquals("free", boxes[0].type)
        assertEquals(24, boxes[0].end)
    }

    @Test
    fun `Fmp4Demuxer ignora trun malformado con count gigante sin colgarse ni lanzar OOM`() {
        val demuxer = Fmp4Demuxer(minimalAvcMoov())

        // Case 1: trun con flags=0, defaultSize=0 y count=0x7FFFFFFF (2^31)
        val trun1 = fullBox("trun", 0, 0, beInt(0x7FFF_FFFF))
        val tfhd1 = fullBox("tfhd", 0, 0, beInt(1))
        val traf1 = box("traf", tfhd1 + trun1)
        val moof1 = box("moof", traf1)
        val mdat1 = box("mdat", ByteArray(8))
        assertTrue(demuxer.demux(moof1 + mdat1).samples.isEmpty())

        // Case 2: trun con flags=0x200 y count gigante pero tabla vacía
        val trun2 = fullBox("trun", 0, 0x200, beInt(0x7FFF_FFFF))
        val traf2 = box("traf", tfhd1 + trun2)
        val moof2 = box("moof", traf2)
        assertTrue(demuxer.demux(moof2 + mdat1).samples.isEmpty())

        // Case 3: NAL con largo 0x7FFFFFFF dentro de muestra no desborda ni lanza excepción
        val badSample = byteArrayOf(0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x65, 0x88.toByte())
        val tfhd3 = fullBox("tfhd", 0, 0x20000, beInt(1))
        val preMoof = box("moof", box("traf", tfhd3 + fullBox("trun", 0, 0x201, beInt(1) + beInt(0) + beInt(badSample.size))))
        val trun3 = fullBox("trun", 0, 0x201, beInt(1) + beInt(preMoof.size + 8) + beInt(badSample.size))
        val moof3 = box("moof", box("traf", tfhd3 + trun3))
        val mdat3 = box("mdat", badSample)
        assertTrue(demuxer.demux(moof3 + mdat3).samples.isEmpty())
    }

    @Test
    fun `Fmp4Demuxer con trun v1 y cto negativo nunca emite PTS menor a DTS`() {
        val demuxer = Fmp4Demuxer(minimalAvcMoov())
        val sample0 = byteArrayOf(0, 0, 0, 2, 0x65, 0x88.toByte())
        val sample1 = byteArrayOf(0, 0, 0, 2, 0x41, 0x9A.toByte())
        val tfhd = fullBox("tfhd", 0, 0x020000, beInt(1))
        val tfdt = fullBox("tfdt", 0, 0, beInt(1000))
        fun buildTrun(dataOffset: Int) = fullBox(
            "trun",
            version = 1,
            flags = 0x1 or 0x100 or 0x200 or 0x800,
            payload = beInt(2) + beInt(dataOffset) +
                beInt(3000) + beInt(sample0.size) + beInt(-2000) +
                beInt(3000) + beInt(sample1.size) + beInt(1000)
        )
        val probeMoof = box("moof", box("traf", tfhd + tfdt + buildTrun(0)))
        val moof = box("moof", box("traf", tfhd + tfdt + buildTrun(probeMoof.size + 8)))
        val mdat = box("mdat", sample0 + sample1)

        val samples = demuxer.demux(moof + mdat).samples
        assertEquals(2, samples.size)
        for (s in samples) {
            assertTrue("PTS (${s.pts}) no puede ser menor que DTS (${s.dts})", s.pts >= s.dts)
        }
        assertEquals(samples[0].pts, Fmp4Demuxer.BASE_OFFSET + 1000L - 2000L) // DTS + (-2000) preservado en PTS
        assertTrue(samples[0].dts <= samples[0].pts)
    }

    @Test
    fun `Fmp4Demuxer maneja base-data-offset menor al tamaño del segmento en DASH`() {
        val demuxer = Fmp4Demuxer(minimalAvcMoov())
        val validSample = byteArrayOf(0, 0, 0, 2, 0x65, 0x88.toByte())

        // Subcaso A: hasBaseOffset con base=500 <= d.size (1500), data_offset = moof.size + 8 apunta al inicio de mdat
        val tfhdA = fullBox("tfhd", 0, 0x1, beInt(1) + beLong(500L))
        fun buildTrunA(dataOffset: Int) = fullBox("trun", 0, 0x201, beInt(1) + beInt(dataOffset) + beInt(validSample.size))
        val probeA = box("moof", box("traf", tfhdA + buildTrunA(0)))
        val moofA = box("moof", box("traf", tfhdA + buildTrunA(probeA.size + 8)))
        val mdatA = box("mdat", validSample + ByteArray(1500))
        val samplesA = demuxer.demux(moofA + mdatA).samples
        assertEquals(1, samplesA.size)

        // Subcaso B: traf sin data_offset usando base dentro de mdat
        val pad = 16
        val probeB = box("moof", box("traf", fullBox("tfhd", 0, 0x1, beInt(1) + beLong(0L)) + fullBox("trun", 0, 0x200, beInt(1) + beInt(validSample.size))))
        val targetBase = probeB.size + 8L + pad
        val moofB = box("moof", box("traf", fullBox("tfhd", 0, 0x1, beInt(1) + beLong(targetBase)) + fullBox("trun", 0, 0x200, beInt(1) + beInt(validSample.size))))
        val mdatB = box("mdat", ByteArray(pad) + validSample + ByteArray(64))
        val samplesB = demuxer.demux(moofB + mdatB).samples
        assertEquals(1, samplesB.size)
    }

    @Test
    fun `TsMuxer divide PMT grande en múltiples paquetes y TsDemuxer ignora PES truncados`() {
        // PMT > 183 bytes por descriptores extensos (B4-17)
        val bigDescTrack = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264, descriptors = ByteArray(250) { 0x05 })
        val ts = TsMuxer(listOf(bigDescTrack)).mux(emptyList())
        assertEquals(0, ts.size % 188)
        assertTrue("Se esperaban al menos PAT + 2 paquetes PMT", ts.size >= 188 * 3)
        assertEquals(0, TsAnalyzer.analyze(ts).syncErrors)

        // PES truncado con flags=3 pero headerLength=2 (< 10) no lanza excepción (B4-18)
        val patPkt = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x40; this[2] = 0x00; this[3] = 0x10; this[4] = 0x00
            this[5] = 0x00; this[6] = 0xB0.toByte(); this[7] = 13; this[8] = 0; this[9] = 1
            this[10] = 0xC1.toByte(); this[11] = 0; this[12] = 0
            this[13] = 0; this[14] = 1; this[15] = 0xF0.toByte(); this[16] = 0x00
        }
        val pmtPkt = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x50; this[2] = 0x00; this[3] = 0x10; this[4] = 0x00
            this[5] = 0x02; this[6] = 0xB0.toByte(); this[7] = 18; this[8] = 0; this[9] = 1
            this[10] = 0xC1.toByte(); this[11] = 0; this[12] = 0
            this[13] = 0xE1.toByte(); this[14] = 0x00; this[15] = 0xF0.toByte(); this[16] = 0
            this[17] = EsTrack.STREAM_H264.toByte(); this[18] = 0xE1.toByte(); this[19] = 0x00
            this[20] = 0xF0.toByte(); this[21] = 0
        }
        val brokenPesPkt = ByteArray(188) { 0xFF.toByte() }.apply {
            this[0] = 0x47; this[1] = 0x41; this[2] = 0x00; this[3] = 0x10
            this[4] = 0x00; this[5] = 0x00; this[6] = 0x01; this[7] = 0xE0.toByte()
            this[8] = 0x00; this[9] = 0x08; this[10] = 0x80.toByte()
            this[11] = 0xC0.toByte() // flags = 3 (PTS+DTS)
            this[12] = 0x02 // headerLength = 2 (< 10 requeridos)
        }
        val demuxed = TsDemuxer.demux(patPkt + pmtPkt + brokenPesPkt)
        assertTrue(demuxed.samples.isEmpty())
    }

    @Test
    fun `Remuxer supera rollover de 33 bits en TS y AudioFeed recupera reset sin etiqueta`() {
        val vidTrack = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
        val audTrack = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
        val wrap = (1L shl 33) - 1L
        val vMux = TsMuxer(listOf(vidTrack))
        val aMux = TsMuxer(listOf(audTrack))

        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())
        val aac = ByteArray(32) { 0x55 }
        val preWrapTs = wrap - 45_000L
        val seg0 = HlsSegment("https://cdn/v0.ts", 2.0, 0L, null, null, false)
        val seg1 = HlsSegment("https://cdn/v1.ts", 2.0, 1L, null, null, false)
        // El segundo segmento de video cruza 2^33 -> 0; el de audio vuelve a empezar en 90_000 (reset sin EXT-X-DISCONTINUITY)
        val vBytes0 = vMux.mux(listOf(EsSample(vidTrack, preWrapTs, preWrapTs, true, idr)))
        val vBytes1 = vMux.mux(listOf(
            EsSample(vidTrack, wrap - 1_000L, wrap - 1_000L, false, idr),
            EsSample(vidTrack, 45_000L, 45_000L, true, idr)
        ))
        val aSeg0 = HlsSegment("https://cdn/a0.ts", 2.0, 0L, null, null, false)
        val aSeg1 = HlsSegment("https://cdn/a1.ts", 2.0, 1L, null, null, false)
        val aBytes0 = aMux.mux(listOf(EsSample(audTrack, preWrapTs, preWrapTs, true, aac)))
        val aBytes1 = aMux.mux(listOf(EsSample(audTrack, 150_000L, 150_000L, true, aac)))

        val vPl = HlsMediaPlaylist(2.0, 0L, listOf(seg0, seg1), endList = true, initSegmentUrl = null)
        val aPl = HlsMediaPlaylist(2.0, 0L, listOf(aSeg0, aSeg1), endList = true, initSegmentUrl = null)
        val cancelled = AtomicBoolean(false)
        val feed = AudioFeed(
            HlsStreamer.AudioTrack("https://cdn/a.m3u8", aPl, null),
            startSequence = 0L,
            fetch = { s, _ -> if (s.sequence == 0L) aBytes0 else aBytes1 },
            reload = { null },
            cancelled = cancelled,
            stats = null
        )
        val prepared = HlsStreamer.Prepared(
            "https://cdn/v.m3u8", vPl, HlsVariant("https://cdn/v.m3u8", 1_000_000, 720, null, null),
            audio = null, remux = true
        )
        val remuxer = Remuxer(prepared, feed)
        try {
            val out0 = remuxer.remux(seg0, vBytes0, forceDiscontinuity = false, videoPositionSec = 0.0)
            val out1 = remuxer.remux(seg1, vBytes1, forceDiscontinuity = false, videoPositionSec = 2.0)
            val rep0 = TsAnalyzer.analyze(out0)
            val rep1 = TsAnalyzer.analyze(out1)
            assertTrue("seg0 debe tener video y audio", rep0.hasVideo && rep0.hasAudio)
            assertTrue("seg1 tras rollover y reset sin discontinuidad debe conservar audio", rep1.hasVideo && rep1.hasAudio)
            assertEquals(0, rep1.syncErrors)

            // hasAudio sale del PMT: hay que mirar los cuadros y sus tiempos
            val first = TsDemuxer.demux(out0).samples
            val second = TsDemuxer.demux(out1).samples
            fun video(samples: List<EsSample>) = samples.filter { it.track.kind == EsKind.VIDEO }.map { it.dts }
            val step = (video(second).first() - video(first).last()) and wrap
            assertEquals("el video sigue sin salto al pasar por 2^33", 44_000L, step)
            val audio = second.filter { it.track.kind == EsKind.AUDIO }
            assertEquals("seg1 tiene que traer su cuadro de audio", 1, audio.size)
            // El reset del audio se corrige al reloj del video: cae dentro del segundo segmento
            val behind = (audio.single().dts - video(second).first()) and wrap
            assertTrue("audio fuera de su segmento: $behind", behind in 0L..180_000L)
        } finally {
            remuxer.close()
        }
    }

    @Test
    fun `AudioFeed en contenedores mixtos VOD tras discontinuidad no suma offset viejo`() {
        val audTrack = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
        val aMux = TsMuxer(listOf(audTrack))
        val segBytes = aMux.mux(listOf(EsSample(audTrack, 90_000L, 90_000L, true, ByteArray(32) { 0x44 })))
        val s0 = HlsSegment("https://cdn/a0.ts", 300.0, 0L, null, null, false)
        val s1 = HlsSegment("https://cdn/a1.ts", 300.0, 1L, null, null, false)
        val s2 = HlsSegment("https://cdn/a2.ts", 10.0, 2L, null, null, discontinuity = true)
        val aPl = HlsMediaPlaylist(300.0, 0L, listOf(s0, s1, s2), endList = true, initSegmentUrl = null)
        val feed = AudioFeed(
            HlsStreamer.AudioTrack("https://cdn/a.m3u8", aPl, null),
            startSequence = 2L,
            fetch = { _, _ -> segBytes },
            reload = { null },
            cancelled = AtomicBoolean(false),
            stats = null,
            mixedContainers = true,
            videoStartSec = 0.0
        )
        try {
            val videoStart = 600L * 90_000L
            val got = feed.take(videoStart, videoStart + 10L * 90_000L, videoDiscontinuity = true, videoPositionSec = 600.0)
            assertFalse("No debe desplazar el audio +600s hacia el futuro tras discontinuidad", got.isEmpty())
            assertEquals(videoStart, got.first().dts)
        } finally {
            feed.close()
        }
    }

    @Test
    fun `AudioFeed vivo se recupera tras reinicio de secuencia y se deshabilita si falla`() {
        val audTrack = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
        val aMux = TsMuxer(listOf(audTrack))
        val segBytes = aMux.mux(listOf(EsSample(audTrack, 900_000L, 900_000L, true, ByteArray(24) { 0x33 })))
        val oldSegs = listOf(HlsSegment("https://cdn/old.ts", 1.0, 10L, null, null, false))
        val newSegs = listOf(
            HlsSegment("https://cdn/n1.ts", 1.0, 1L, null, null, false),
            HlsSegment("https://cdn/n2.ts", 1.0, 2L, null, null, false)
        )
        val oldPl = HlsMediaPlaylist(1.0, 10L, oldSegs, endList = false, initSegmentUrl = null)
        val resetPl = HlsMediaPlaylist(1.0, 1L, newSegs, endList = false, initSegmentUrl = null)

        val feedReset = AudioFeed(
            HlsStreamer.AudioTrack("https://cdn/live-a.m3u8", oldPl, null),
            startSequence = 11L,
            fetch = { _, _ -> segBytes },
            reload = { resetPl },
            cancelled = AtomicBoolean(false),
            stats = null
        )
        try {
            val got = feedReset.take(900_000L, 990_000L, videoDiscontinuity = false, videoPositionSec = 0.0)
            assertFalse("AudioFeed vivo debe recuperarse cuando el playlist reinicia secuencia", got.isEmpty())
        } finally {
            feedReset.close()
        }

        val reloads = AtomicInteger(0)
        val deadPl = HlsMediaPlaylist(0.2, 5L, emptyList(), endList = false, initSegmentUrl = null)
        val feedDead = AudioFeed(
            HlsStreamer.AudioTrack("https://cdn/dead-a.m3u8", deadPl, null),
            startSequence = 6L,
            fetch = { _, _ -> null },
            reload = { reloads.incrementAndGet(); null },
            cancelled = AtomicBoolean(false),
            stats = null
        )
        try {
            feedDead.take(0L, 90_000L) // dispara 3 waits (<6), luego termina los 6 fallos sin bloquear para siempre
            feedDead.take(90_000L, 180_000L)
            val afterDisable = reloads.get()
            feedDead.take(180_000L, 270_000L)
            assertEquals("Una vez deshabilitado no debe volver a recargar", afterDisable, reloads.get())
        } finally {
            feedDead.close()
        }
    }

    @Test
    fun `AudioFeed vivo con segmentos de 6s no aplica shift falso cuando arranca 1 o 2 segmentos antes`() {
        // Caso real de immergo.tv: video de 6.000s y audio alternando 5.995s / 6.016s
        val durs = listOf(5.995, 6.016, 5.995, 5.995, 6.016, 5.995, 6.016, 5.995, 5.995, 5.995)
        val audioSegs = durs.mapIndexed { idx, dur ->
            HlsSegment("https://cdn/a${528 + idx}.ts", dur, 528L + idx, null, null, false)
        }
        val audioPl = HlsMediaPlaylist(6.0, 528L, audioSegs, endList = false, initSegmentUrl = null)
        // Video arranca en 534 (4 segmentos = 24.0s antes del final) -> audio debe arrancar en 533 (1 seg antes), no 532
        assertEquals(533L, AudioFeed.startSequence(audioPl, videoStartSec = 36.0, videoFromEndSec = 24.0))
        // En modo baja latencia (video en último segmento 537 = 6.0s desde el final) -> audio arranca directo en 537
        assertEquals(537L, AudioFeed.startSequence(audioPl, videoStartSec = 54.0, videoFromEndSec = 6.0, lowLatency = true))

        // Aunque el audio arrancara 2 segmentos (12 s) antes del video en el mismo reloj, no debe inventar shift +12 s:
        // tiene que descartar 532 y 533 y entregar el payload real de 534 con su DTS original.
        val audTrack = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
        val aMux = TsMuxer(listOf(audTrack))
        val baseDts = 3000L * 90_000L
        val bySeq = mapOf(
            532L to aMux.mux(listOf(EsSample(audTrack, baseDts - 12L * 90_000L, baseDts - 12L * 90_000L, true, ByteArray(24) { 0x11 }))),
            533L to aMux.mux(listOf(EsSample(audTrack, baseDts - 6L * 90_000L, baseDts - 6L * 90_000L, true, ByteArray(24) { 0x22 }))),
            534L to aMux.mux(listOf(EsSample(audTrack, baseDts, baseDts, true, ByteArray(24) { 0x33 }))),
            535L to aMux.mux(listOf(EsSample(audTrack, baseDts + 6L * 90_000L, baseDts + 6L * 90_000L, true, ByteArray(24) { 0x44 })))
        )
        val feed = AudioFeed(
            HlsStreamer.AudioTrack("https://cdn/a.m3u8", audioPl, null),
            startSequence = 532L,
            fetch = { s, _ -> bySeq[s.sequence] },
            reload = { audioPl },
            cancelled = AtomicBoolean(false),
            stats = null
        )
        try {
            val got = feed.take(baseDts, baseDts + 6L * 90_000L)
            assertEquals(1, got.size)
            assertEquals("Debe entregar exactamente el DTS del segmento 534 sin desplazarlo", baseDts, got.first().dts)
            assertEquals("Debe entregar el audio real del segmento 534 (0x33), no el de 532 (0x11)", 0x33.toByte(), got.first().data.first())
        } finally {
            feed.close()
        }
    }

    private fun minimalAvcMoov(): ByteArray {
        val tkhdPayload = ByteArray(80).apply { putInt(this, 8, 1) }
        val tkhd = fullBox("tkhd", 0, 0, tkhdPayload)
        val mdhdPayload = ByteArray(20).apply { putInt(this, 8, 90_000) }
        val mdhd = fullBox("mdhd", 0, 0, mdhdPayload)
        val hdlrPayload = ByteArray(20).apply { "vide".toByteArray(Charsets.ISO_8859_1).copyInto(this, 4) }
        val hdlr = fullBox("hdlr", 0, 0, hdlrPayload)
        val avcC = box(
            "avcC",
            byteArrayOf(
                0x01, 0x42, 0x00, 0x1E, 0xFF.toByte(),
                0xE1.toByte(), 0x00, 0x04, 0x67, 0x42, 0x00, 0x1E,
                0x01, 0x00, 0x04, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte()
            )
        )
        val avc1 = box("avc1", ByteArray(78) + avcC)
        val stsd = fullBox("stsd", 0, 0, beInt(1) + avc1)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val mdia = box("mdia", mdhd + hdlr + minf)
        val trak = box("trak", tkhd + mdia)
        val mvex = box("mvex", fullBox("trex", 0, 0, beInt(1) + beInt(1) + beInt(0) + beInt(0) + beInt(0)))
        return box("moov", mvex + trak)
    }

    private fun box(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + body.size)
        out.write(beInt(8 + body.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray =
        box(type, beInt(((version and 0xFF) shl 24) or (flags and 0xFFFFFF)) + payload)

    private fun beInt(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()
    )

    private fun beLong(v: Long): ByteArray = byteArrayOf(
        (v ushr 56).toByte(), (v ushr 48).toByte(), (v ushr 40).toByte(), (v ushr 32).toByte(),
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()
    )

    private fun putInt(d: ByteArray, o: Int, v: Int) {
        d[o] = (v ushr 24).toByte()
        d[o + 1] = (v ushr 16).toByte()
        d[o + 2] = (v ushr 8).toByte()
        d[o + 3] = v.toByte()
    }

    @Test
    fun `PackedAudio salta footer ID3v2_4 evita deriva a 44100Hz y valida largo ID3v2_3`() {
        val owner = "com.apple.streaming.transportStreamTimestamp".toByteArray(Charsets.ISO_8859_1)
        val tsBytes = ByteArray(8) { i -> ((90_000L ushr ((7 - i) * 8)) and 0xFF).toByte() }
        val privBody = owner + byteArrayOf(0) + tsBytes
        val privFrame = "PRIV".toByteArray(Charsets.ISO_8859_1) + syncsafeBytes(privBody.size) + byteArrayOf(0, 0) + privBody
        val id3Header = "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(4, 0, 0x10) + syncsafeBytes(privFrame.size)
        val id3Footer = "3DI".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(4, 0, 0x10) + syncsafeBytes(privFrame.size)

        val adtsFrame = adts44100Frame(payloadLen = 16)
        val framesOut = ByteArrayOutputStream().apply {
            write(id3Header)
            write(privFrame)
            write(id3Footer)
            repeat(100) { write(adtsFrame) }
        }
        val demuxed = PackedAudio.demux(framesOut.toByteArray(), fallbackStart = 123_456L)
        assertEquals(100, demuxed.samples.size)
        assertEquals(90_000L, demuxed.samples.first().pts)
        // Reloj racional exacto a 44.1 kHz (evita perder ~80 ticks cada 100 cuadros)
        assertEquals(90_000L + (99L * 1024L * 90_000L) / 44_100L, demuxed.samples.last().pts)

        // Frame ID3v2.3 con bit 31 en 1 en su tamaño: debe caer al fallback sin desbordar ni fallar
        val badV23Frame = "PRIV".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x10, 0x00, 0x00) +
            ByteArray(16)
        val badV23 = "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(3, 0, 0) + syncsafeBytes(badV23Frame.size) + badV23Frame + adtsFrame
        val v23Demuxed = PackedAudio.demux(badV23, fallbackStart = 54_321L)
        assertEquals(1, v23Demuxed.samples.size)
        assertEquals(54_321L, v23Demuxed.samples.first().pts)
    }

    @Test
    fun `TsMuxer PCR cerca de cero envuelve limpio modulo 2_33 sin clipear a cero`() {
        val wrap = (1L shl 33) - 1L
        val track = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
        val ts = TsMuxer(listOf(track)).mux(
            listOf(
                EsSample(track, pts = 0L, dts = 0L, keyframe = true, data = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())),
                EsSample(track, pts = 90_000L, dts = 90_000L, keyframe = true, data = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte()))
            )
        )
        val pcrs = extractPcrs(ts)
        assertEquals(2, pcrs.size)
        // dts=0 con PCR_LEAD positivo debe envolver justo por debajo de 2^33 (no quedar clavado en 0)
        assertTrue("PCR debe envolver cerca de 2^33, fue ${pcrs[0]}", pcrs[0] > (1L shl 32))
        assertEquals(90_000L, (pcrs[1] - pcrs[0]) and wrap)
    }

    @Test
    fun `Sidx parse ancla luego de cajas previas e ignora referencias de tamaño cero`() {
        val ftyp = box("ftyp", ByteArray(8))
        val sidxPayload = ByteArrayOutputStream().apply {
            write(beInt(1)) // reference_ID
            write(beInt(90_000)) // timescale
            write(beInt(0)) // earliest_presentation_time
            write(beInt(16)) // first_offset
            write(byteArrayOf(0, 0, 0, 2)) // reserved + reference_count = 2
            // ref 0: size = 0 (debe ignorarse para no crear rango invertido)
            write(beInt(0))
            write(beInt(90_000))
            write(beInt(0))
            // ref 1: size = 500, duration = 45_000
            write(beInt(500))
            write(beInt(45_000))
            write(beInt(0))
        }.toByteArray()
        val data = ftyp + fullBox("sidx", 0, 0, sidxPayload)
        val fileOffset = 1_000L
        val refs = Sidx.parse(data, fileOffset)
        assertEquals(1, refs.size)
        val expectedStart = fileOffset + data.size + 16L
        assertEquals(expectedStart..(expectedStart + 499L), refs[0].range)
        assertEquals(0.5, refs[0].durationSec, 1e-6)

        var threwTruncated = false
        try {
            Sidx.parse(fullBox("sidx", 0, 0, ByteArray(4)), 0L)
        } catch (_: UnsupportedMediaException) {
            threwTruncated = true
        }
        assertTrue(threwTruncated)
    }

    @Test
    fun `AudioFeed demuxea preroll TS con init fMP4 y actualiza pista al cambiar codec en discontinuidad`() {
        val aacTrack = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
        val ac3Track = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AC3)
        val adts = adts44100Frame(16)
        val seg0Ts = TsMuxer(listOf(aacTrack)).mux(
            listOf(
                EsSample(aacTrack, pts = 90_000L, dts = 90_000L, keyframe = true, data = adts),
                EsSample(aacTrack, pts = 179_000L, dts = 179_000L, keyframe = true, data = adts)
            )
        )
        val ac3Payload = byteArrayOf(0x0B, 0x77, 0, 0, 0, 0, 0, 0)
        val seg1Ts = TsMuxer(listOf(ac3Track)).mux(
            listOf(
                EsSample(ac3Track, pts = 90_000L, dts = 90_000L, keyframe = true, data = ac3Payload),
                EsSample(ac3Track, pts = 180_000L, dts = 180_000L, keyframe = true, data = ac3Payload)
            )
        )
        val playlist = HlsMediaPlaylist(
            targetDurationSec = 1.0,
            mediaSequence = 0L,
            segments = listOf(
                HlsSegment("https://cdn/a0.ts", 1.0, 0L, null, null, discontinuity = false),
                HlsSegment("https://cdn/a1.ts", 1.0, 1L, null, null, discontinuity = true)
            ),
            endList = true,
            initSegmentUrl = "https://cdn/init.mp4"
        )
        val segments = mapOf(0L to seg0Ts, 1L to seg1Ts)
        val feed = AudioFeed(
            audio = HlsStreamer.AudioTrack("https://cdn/audio.m3u8", playlist, minimalAacMoov()),
            startSequence = 0L,
            fetch = { seg, _ -> segments[seg.sequence] },
            reload = { null },
            cancelled = AtomicBoolean(false),
            stats = null
        )

        val firstSamples = feed.take(start = 90_000L, end = 175_000L)
        assertTrue(firstSamples.isNotEmpty())
        assertEquals(EsTrack.STREAM_AAC, feed.track?.streamType)

        val secondSamples = feed.take(start = 175_000L, end = 400_000L, videoDiscontinuity = true, videoPositionSec = 1.0)
        assertEquals(EsTrack.STREAM_AC3, feed.track?.streamType)
        assertTrue(secondSamples.any { it.track.streamType == EsTrack.STREAM_AC3 })
    }

    @Test
    fun `Remuxer resetea timeline del Fmp4Demuxer tras discontinuidad aunque el segundo tfdt arranque en cero`() {
        val init = minimalAvcMoov()
        val prepared = HlsStreamer.Prepared(
            mediaPlaylistUrl = "https://cdn/v.m3u8",
            playlist = HlsMediaPlaylist(2.0, 0L, emptyList(), endList = true, initSegmentUrl = null),
            variant = HlsVariant("https://cdn/v.m3u8", 2_000_000, 720, "avc1", null),
            remux = true,
            videoInit = init
        )
        val remuxer = Remuxer(prepared, audio = null)
        val idr = byteArrayOf(0, 0, 0, 2, 0x65, 0x88.toByte())
        val pFrame = byteArrayOf(0, 0, 0, 2, 0x41, 0x9A.toByte())

        fun fmp4Seg(tfdt: Long, frames: List<ByteArray>): ByteArray {
            val tfhd = fullBox("tfhd", 0, 0x020000, beInt(1))
            val tfdtBox = fullBox("tfdt", 1, 0, beLong(tfdt))
            fun trun(dataOffset: Int) = fullBox(
                "trun",
                version = 0,
                flags = 0x1 or 0x100 or 0x200,
                payload = ByteArrayOutputStream().apply {
                    write(beInt(frames.size))
                    write(beInt(dataOffset))
                    for (f in frames) {
                        write(beInt(3_000))
                        write(beInt(f.size))
                    }
                }.toByteArray()
            )
            val probe = box("moof", box("traf", tfhd + tfdtBox + trun(0)))
            val moof = box("moof", box("traf", tfhd + tfdtBox + trun(probe.size + 8)))
            val mdatBody = ByteArrayOutputStream().apply { for (f in frames) write(f) }.toByteArray()
            return moof + box("mdat", mdatBody)
        }

        val seg0 = HlsSegment("https://cdn/0.m4s", 2.0, 0L, null, null, discontinuity = false)
        val seg1 = HlsSegment("https://cdn/1.m4s", 2.0, 1L, null, null, discontinuity = true)

        val ts0 = remuxer.remux(seg0, fmp4Seg(tfdt = 600L * 90_000L, listOf(idr)))
        val d0 = TsDemuxer.demux(ts0).samples
        assertEquals(1, d0.size)
        assertEquals(Fmp4Demuxer.BASE_OFFSET + 600L * 90_000L, d0[0].dts)

        // Tras discontinuidad con tfdt=0 en el mismo init fMP4, no debe clipearse ni congelar al DTS viejo
        val ts1 = remuxer.remux(seg1, fmp4Seg(tfdt = 0L, listOf(idr, pFrame)))
        val d1 = TsDemuxer.demux(ts1).samples
        assertEquals(2, d1.size)
        assertEquals(Fmp4Demuxer.BASE_OFFSET, d1[0].dts)
        assertEquals(Fmp4Demuxer.BASE_OFFSET + 3_000L, d1[1].dts)
    }

    private fun syncsafeBytes(v: Int): ByteArray = byteArrayOf(
        ((v ushr 21) and 0x7F).toByte(),
        ((v ushr 14) and 0x7F).toByte(),
        ((v ushr 7) and 0x7F).toByte(),
        (v and 0x7F).toByte()
    )

    private fun adts44100Frame(payloadLen: Int): ByteArray {
        val frameLen = 7 + payloadLen
        val frame = ByteArray(frameLen)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte()
        frame[2] = 0x50.toByte() // AAC-LC, 44100 Hz (index 4), ch high bit 0
        frame[3] = (0x80 or (frameLen ushr 11)).toByte()
        frame[4] = ((frameLen ushr 3) and 0xFF).toByte()
        frame[5] = (((frameLen and 7) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
        return frame
    }

    private fun extractPcrs(ts: ByteArray): List<Long> {
        val out = ArrayList<Long>()
        var i = 0
        while (i + 188 <= ts.size) {
            if (ts[i] == 0x47.toByte()) {
                val afc = (ts[i + 3].toInt() ushr 4) and 0x03
                if (afc and 0x02 != 0 && (ts[i + 4].toInt() and 0xFF) >= 7 && (ts[i + 5].toInt() and 0x10) != 0) {
                    val pcrBase = ((ts[i + 6].toLong() and 0xFF) shl 25) or
                        ((ts[i + 7].toLong() and 0xFF) shl 17) or
                        ((ts[i + 8].toLong() and 0xFF) shl 9) or
                        ((ts[i + 9].toLong() and 0xFF) shl 1) or
                        ((ts[i + 10].toLong() and 0x80) ushr 7)
                    out += pcrBase
                }
            }
            i += 188
        }
        return out
    }

    private fun minimalAacMoov(): ByteArray {
        val tkhdPayload = ByteArray(80).apply { putInt(this, 8, 1) }
        val tkhd = fullBox("tkhd", 0, 0, tkhdPayload)
        val mdhdPayload = ByteArray(20).apply { putInt(this, 8, 44_100) }
        val mdhd = fullBox("mdhd", 0, 0, mdhdPayload)
        val hdlrPayload = ByteArray(20).apply { "soun".toByteArray(Charsets.ISO_8859_1).copyInto(this, 4) }
        val hdlr = fullBox("hdlr", 0, 0, hdlrPayload)
        val esds = fullBox(
            "esds",
            0,
            0,
            byteArrayOf(
                0x03, 0x16, 0x00, 0x01, 0x00,
                0x04, 0x0D, 0x40, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                0x05, 0x02, 0x12, 0x10
            )
        )
        val mp4a = box("mp4a", ByteArray(28) + esds)
        val stsd = fullBox("stsd", 0, 0, beInt(1) + mp4a)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val mdia = box("mdia", mdhd + hdlr + minf)
        val trak = box("trak", tkhd + mdia)
        return box("moov", trak)
    }

    /** Sin esto, la TV recibía solo el sonido y quedaba en negro sin decir por qué. */
    @Test
    fun `una imagen con DRM avisa aunque el sonido venga libre`() {
        fun trakOf(moov: ByteArray) = Box.children(moov, 8, moov.size).first { it.type == "trak" }
            .let { box("trak", moov.copyOfRange(it.body, it.end)) }
        val protectedVideo = trakOf(minimalAvcMoov()).also { d ->
            val at = String(d, Charsets.ISO_8859_1).indexOf("avc1")
            "encv".toByteArray(Charsets.ISO_8859_1).copyInto(d, at)
        }
        val error = org.junit.Assert.assertThrows(UnsupportedMediaException::class.java) {
            Fmp4Demuxer(box("moov", protectedVideo + trakOf(minimalAacMoov())))
        }
        assertTrue(error.message.orEmpty().contains("DRM"))
        // Un audio solo, que es lo normal en una pista aparte, se sigue leyendo
        assertEquals(1, Fmp4Demuxer(minimalAacMoov()).esTracks.size)
    }

    @Test
    fun `al convertir con dos idiomas en el mismo TS queda uno solo`() {
        val video = EsTrack(EsKind.VIDEO, EsTrack.STREAM_H264)
        val spanish = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AC3)
        val english = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AC3)
        val data = TsMuxer(listOf(video, spanish, english)).mux(
            listOf(
                EsSample(video, 90_000L, 90_000L, true, byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())),
                EsSample(spanish, 90_000L, 90_000L, true, ByteArray(32) { 0x11 }),
                EsSample(english, 90_000L, 90_000L, true, ByteArray(32) { 0x22 })
            )
        )
        val received = ArrayList<Byte>()
        val factory = object : ConverterFactory {
            override fun audio(track: EsTrack) = object : TrackConverter {
                override val output = EsTrack(EsKind.AUDIO, EsTrack.STREAM_AAC)
                override fun convert(sample: EsSample, emit: (EsSample) -> Unit) {
                    received += sample.data.first()
                    emit(EsSample(output, sample.pts, sample.dts, true, sample.data))
                }
                override fun flush(emit: (EsSample) -> Unit) = Unit
                override fun close() = Unit
            }
            override fun video(track: EsTrack, cues: ((Long) -> String?)?): TrackConverter = error("la imagen no se convierte")
        }
        val segment = HlsSegment("https://cdn/v.ts", 2.0, 0L, null, null, false)
        val conversion = Conversion(ConvertMode.AUDIO)
        val prepared = HlsStreamer.Prepared(
            "https://cdn/v.m3u8", HlsMediaPlaylist(2.0, 0L, listOf(segment), endList = true, initSegmentUrl = null),
            variant = null, audio = null, remux = true, conversion = conversion
        )
        val remuxer = Remuxer(prepared, null, newConverter = { SampleConverter(conversion, factory, it) })
        val out = ByteArrayOutputStream()
        try {
            remuxer.convert(segment, data, false, 0.0) { out.write(it) }
            remuxer.finish { out.write(it) }
        } finally {
            remuxer.close()
        }
        assertEquals(listOf<Byte>(0x11), received)
        assertEquals(1, TsAnalyzer.analyze(out.toByteArray()).tracks.count { it.kind == "audio" })
    }
}
