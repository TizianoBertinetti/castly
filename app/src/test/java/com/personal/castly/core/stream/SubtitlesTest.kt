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

    @Test
    fun `etiquetas en mayúsculas, br, bloques NOTE y entidades se limpian`() {
        val vtt = """
            WEBVTT

            NOTE Comentario que no debe aparecer
            con varias líneas

            STYLE
            ::cue { color: yellow; }

            1
            00:00:01.000 --> 00:00:03.500
            <I>Hola</I><BR/><FONT color="white">&quot;Mundo&quot; &amp; &apos;TV&apos;</FONT>
        """.trimIndent()
        val cues = Subtitles.parse(vtt)
        assertEquals(1, cues.size)
        assertEquals("Hola\n\"Mundo\" & 'TV'", cues[0].text)
    }

    @Test
    fun `decodeBytes respeta UTF-8, BOM UTF-16 y Windows-1252`() {
        assertEquals("Canción ñ", Subtitles.decodeBytes("Canción ñ".toByteArray(Charsets.UTF_8)))
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "Árbol".toByteArray(Charsets.UTF_8)
        assertEquals("Árbol", Subtitles.decodeBytes(utf8Bom))
        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "Hola".toByteArray(Charsets.UTF_16LE)
        assertEquals("Hola", Subtitles.decodeBytes(utf16Le))
        val win1252 = "¿Dónde está el camión? ¡Año!".toByteArray(java.nio.charset.Charset.forName("windows-1252"))
        assertEquals("¿Dónde está el camión? ¡Año!", Subtitles.decodeBytes(win1252))
    }

    @Test
    fun `lineas en blanco internas no parten el cue en toSrt`() {
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:04.000\nPrimera línea<br><br>Segunda línea\n"
        val cues = Subtitles.parse(vtt)
        assertEquals(1, cues.size)
        assertEquals("Primera línea\nSegunda línea", cues[0].text)
        val srt = Subtitles.Track(cues, "x", "es").toSrt()
        assertEquals("1\r\n00:00:01,000 --> 00:00:04,000\r\nPrimera línea\r\nSegunda línea\r\n\r\n", srt)
    }

    @Test
    fun `shiftMs atrasa adelanta se combina con offsetMs y formatOffset formatea segundos`() {
        val raw = "1\r\n00:00:05,000 --> 00:00:07,000\r\nPrimero\r\n\r\n2\r\n00:00:12,000 --> 00:00:14,000\r\nSegundo\r\n"
        val base = Subtitles.Track(Subtitles.parse(raw), "x", "es")
        // Atrasar +1.5s y seek HLS en +6s -> Segundo queda en 12+1.5-6 = 7.5s, Primero (fin 8.5-6 = 2.5s) sigue
        val delayed = base.withShift(1_500L)
        assertEquals(
            "1\r\n00:00:00,500 --> 00:00:02,500\r\nPrimero\r\n\r\n" +
                "2\r\n00:00:07,500 --> 00:00:09,500\r\nSegundo\r\n\r\n",
            delayed.toSrt(offsetMs = 6_000L)
        )
        // Adelantar -10s: Primero termina en -3s (descartado), Segundo queda en 2s..4s
        val advanced = base.withShift(-10_000L)
        assertEquals(
            "1\r\n00:00:02,000 --> 00:00:04,000\r\nSegundo\r\n\r\n",
            advanced.toSrt(offsetMs = 0L)
        )
        assertEquals("0.0s", Subtitles.formatOffset(0L))
        assertEquals("+0.5s", Subtitles.formatOffset(500L))
        assertEquals("-1.5s", Subtitles.formatOffset(-1_500L))
    }

    @Test
    fun `toVtt genera WebVTT valido con desfase lineas vacias y saneo de flechas`() {
        val srt = "1\r\n00:00:05,000 --> 00:00:07,500\r\nA --> B\r\n\r\n2\r\n00:00:12,000 --> 00:00:14,250\r\nLínea 1<br><br>Línea 2\r\n"
        val track = Subtitles.Track(Subtitles.parse(srt), "x", "es").withShift(1_000L)
        val vtt = track.toVtt(offsetMs = 9_000L)
        assertEquals(
            "WEBVTT\r\n\r\n00:00:04.000 --> 00:00:06.250\r\nLínea 1\r\nLínea 2\r\n\r\n",
            vtt
        )
        val unshifted = Subtitles.Track(Subtitles.parse(srt), "x", "es").toVtt()
        assertTrue(unshifted.startsWith("WEBVTT\r\n\r\n00:00:05.000 --> 00:00:07.500\r\nA -> B\r\n\r\n"))
    }
}
