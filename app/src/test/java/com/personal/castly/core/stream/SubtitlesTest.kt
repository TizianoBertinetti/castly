package com.personal.castly.core.stream

import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoSnifferClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitlesTest {

    @Test
    fun `WebVTT con estilos, ajustes de posición y horas opcionales`() {
        val vtt = """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

            1
            00:05.237 --> 00:08.043 align:start position:10%
            <v Narrador>En las oficinas de <i>Vimeo</i></v>
            siempre &amp; para siempre

            01:02:03.500 --> 01:02:04.000
            Último
        """.trimIndent()
        val cues = Subtitles.parse(vtt)
        assertEquals(2, cues.size)
        assertEquals(5237L, cues[0].startMs)
        assertEquals(8043L, cues[0].endMs)
        assertEquals("En las oficinas de Vimeo\nsiempre & para siempre", cues[0].text)
        assertEquals(3_723_500L, cues[1].startMs)
    }

    @Test
    fun `SRT y salida corrida para un salto`() {
        val srt = "1\r\n00:00:10,000 --> 00:00:12,500\r\nHola\r\n\r\n2\r\n00:00:01,000 --> 00:00:02,000\r\nYa pasó\r\n"
        val track = Subtitles.Track(Subtitles.parse(srt), "x", "es")
        val shifted = track.toSrt(offsetMs = 5_000)
        assertTrue(shifted, shifted.startsWith("1\r\n00:00:05,000 --> 00:00:07,500\r\nHola"))
        assertFalse("lo que ya pasó no se manda", "Ya pasó" in shifted)
    }

    @Test
    fun `los pedazos de un HLS se unen sin repetir`() {
        val a = Subtitles.parse("WEBVTT\n\n00:00:01.000 --> 00:00:07.000\nlargo\n")
        val b = Subtitles.parse("WEBVTT\n\n00:00:01.000 --> 00:00:07.000\nlargo\n\n00:00:08.000 --> 00:00:09.000\notro\n")
        assertEquals(listOf("largo", "otro"), Subtitles.merge(listOf(a, b)).map { it.text })
    }

    @Test
    fun `qué subtítulos se toman como español`() {
        assertEquals(3, SubtitleTrack("https://x/sub.vtt", "es-419", "Español (Latinoamérica)").preference)
        assertEquals(2, SubtitleTrack("https://cdn/peli/subtitulos_es.vtt").preference)
        assertEquals(2, SubtitleTrack("https://cdn/Spa.srt").preference)
        assertEquals(0, SubtitleTrack("https://cdn/english.vtt", "en", "English").preference)
        assertEquals(0, SubtitleTrack("https://cdn/test.vtt").preference)
    }

    @Test
    fun `el sniffer toma subtítulos sueltos pero no miniaturas ni pedazos`() {
        assertTrue(VideoSnifferClient.isSubtitleUrl("https://cdn/peli/es.vtt?token=1"))
        assertTrue(VideoSnifferClient.isSubtitleUrl("https://cdn/peli/castellano.srt"))
        assertFalse(VideoSnifferClient.isSubtitleUrl("https://cdn/peli/thumbnails.vtt"))
        assertFalse(VideoSnifferClient.isSubtitleUrl("https://cdn/subs/segment12.vtt"))
        assertFalse(VideoSnifferClient.isSubtitleUrl("https://cdn/peli/video.mp4"))
    }
}
