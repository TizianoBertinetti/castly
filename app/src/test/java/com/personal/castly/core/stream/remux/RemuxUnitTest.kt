package com.personal.castly.core.stream.remux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
    }
}
