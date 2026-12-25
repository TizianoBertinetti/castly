package com.personal.castly.core.stream

import com.personal.castly.core.stream.lab.FixtureServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Formatos de subtítulos y descarga por pedazos. */
class SubtitleLoaderTest {

    @Test
    fun `ASS con estilos, comas en el texto y campos en otro orden`() {
        val ass = """
            [Script Info]
            Title: prueba
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Comment: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,no va
            Dialogue: 0,0:01:02.50,0:01:04.00,Default,,0,0,0,,{\i1\pos(1,2)}Hola, che{\i0}\N¿qué tal?
            Dialogue: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,{\p1}m 0 0 l 10 10
        """.trimIndent()
        assertEquals(listOf(Subtitles.Cue(62_500, 64_000, "Hola, che\n¿qué tal?")), Subtitles.parse(ass))
    }

    @Test
    fun `TTML con cuadros, duraciones, contenedores y saltos`() {
        val ttml = """<?xml version="1.0" encoding="UTF-8"?>
            <tt:tt xmlns:tt="http://www.w3.org/ns/ttml" xmlns:ttp="http://www.w3.org/ns/ttml#parameter" ttp:frameRate="25" ttp:tickRate="10000000">
            <tt:head><tt:metadata/></tt:head><tt:body><tt:div begin="10s">
              <tt:p begin="00:00:01:05" end="00:00:02.500">Primera
                 <tt:span>línea</tt:span><tt:br/>segunda</tt:p>
              <tt:p begin="30000000t" dur="1500ms">Con &amp; duración</tt:p>
              <tt:p><tt:span begin="5s" end="6s">Uno</tt:span><tt:span begin="7s" end="8s">Dos</tt:span></tt:p>
            </tt:div></tt:body></tt:tt>"""
        assertEquals(
            listOf(
                Subtitles.Cue(11_200, 12_500, "Primera línea\nsegunda"),
                Subtitles.Cue(13_000, 14_500, "Con & duración"),
                Subtitles.Cue(15_000, 16_000, "Uno"),
                Subtitles.Cue(17_000, 18_000, "Dos")
            ),
            Subtitles.parse(ttml)
        )
        assertTrue(Subtitles.parse("<!DOCTYPE x [<!ENTITY a \"b\">]><tt xmlns=\"http://www.w3.org/ns/ttml\"><body/></tt>").isEmpty())
    }

    @Test
    fun `una linea cortada entre pedazos vuelve a ser una`() {
        val cut = listOf(listOf(Subtitles.Cue(1_000, 4_000, "Hola")), listOf(Subtitles.Cue(4_000, 6_000, "Hola"), Subtitles.Cue(9_000, 9_500, "Hola")))
        assertEquals(listOf(Subtitles.Cue(1_000, 6_000, "Hola"), Subtitles.Cue(9_000, 9_500, "Hola")), Subtitles.merge(cut))
    }

    private fun load(files: Map<String, ByteArray>, path: String): List<Subtitles.Cue>? =
        FixtureServer(File(".")).use { cdn ->
            cdn.override = { p -> files[p]?.let { FixtureServer.Response(200, it) } }
            SubtitleLoader(UpstreamClient()).load(cdn.baseUrl + path, emptyMap())
        }

    private fun playlist(n: Int, sec: Int) =
        ("#EXTM3U\n#EXT-X-TARGETDURATION:$sec\n" + (0 until n).joinToString("") { "#EXTINF:$sec,\ns$it.vtt\n" } + "#EXT-X-ENDLIST\n").toByteArray()

    @Test
    fun `una pelicula de dos horas en pedazos de 6 segundos tiene subtitulos`() {
        val n = 1_200
        val files = HashMap<String, ByteArray>()
        files["subs.m3u8"] = playlist(n, 6)
        for (i in 0 until n) {
            val s = i * 6
            files["s$i.vtt"] = "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000\n\n%02d:%02d:%02d.000 --> %02d:%02d:%02d.500\nLínea $i\n"
                .format(s / 3600, s / 60 % 60, s % 60, s / 3600, s / 60 % 60, s % 60 + 1).toByteArray()
        }
        val cues = load(files, "subs.m3u8")
        assertNotNull(cues)
        assertEquals(n, cues!!.size)
        assertEquals(7_194_000L, cues.last().startMs)
    }

    @Test
    fun `pedazos que cuentan cada uno desde cero se ubican con X-TIMESTAMP-MAP`() {
        val files = mapOf("subs.m3u8" to playlist(3, 6)) + (0 until 3).associate {
            "s$it.vtt" to "WEBVTT\nX-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:${900_000 + it * 540_000}\n\n00:01.000 --> 00:02.000\nPedazo $it\n".toByteArray()
        }
        assertEquals(listOf(1_000L, 7_000L, 13_000L), load(files, "subs.m3u8")!!.map { it.startMs })
    }

    @Test
    fun `un vivo no tiene subtitulos y un archivo sin lineas tampoco`() {
        val live = String(playlist(3, 6)).replace("#EXT-X-ENDLIST\n", "").toByteArray()
        assertNull(load(mapOf("subs.m3u8" to live), "subs.m3u8"))
        assertNull(load(mapOf("a.vtt" to "WEBVTT\n".toByteArray()), "a.vtt"))
    }

    @Test
    fun `reconoce el idioma por las palabras`() {
        fun cues(text: String) = List(6) { Subtitles.Cue(it * 1000L, it * 1000L + 900, text) }
        assertEquals("es", TrackLanguage.guess(cues("No sé qué es lo que está pasando, pero los demás ya se fueron")))
        assertEquals("en", TrackLanguage.guess(cues("I don't know what you are talking about, and that is it")))
        assertEquals("pt", TrackLanguage.guess(cues("Eu não sei o que você está dizendo, mas isso é uma loucura")))
        assertEquals("fr", TrackLanguage.guess(cues("Je ne sais pas ce que vous dites, il est dans une maison")))
        assertNull(TrackLanguage.guess(cues("♪ ♪")))
    }

    @Test
    fun `los pedazos vacios del principio no adelantan los subtitulos`() {
        fun piece(startSec: Long, clockMs: Long?, vararg cues: Subtitles.Cue) =
            SubtitleLoader.Piece(cues.toList(), clockMs).apply { elapsedMs = startSec * 1000 }
        val hola = Subtitles.Cue(1_000, 2_000, "hola")
        val loader = SubtitleLoader(UpstreamClient())
        // Cada pedazo cuenta desde cero: el primero con texto empieza a los 12 s del video
        val perPiece = loader.align(listOf(piece(0, null), piece(6, null), piece(12, 22_000, hola), piece(18, 28_000, hola)))
        assertEquals(listOf(13_000L, 19_000L), perPiece.flatten().map { it.startMs })
        // Un solo reloj para todos: las líneas ya traen el momento del video
        val shared = loader.align(listOf(piece(0, null), piece(6, 10_000, hola), piece(12, 10_000, hola)))
        assertEquals(listOf(1_000L, 1_000L), shared.flatten().map { it.startMs })
        // En MP4, si no bajó el primer pedazo, el segundo sigue empezando a los 6 s
        val mp4 = SubtitleLoader.Piece(listOf(Subtitles.Cue(7_000, 8_000, "hola")), null, 6_000L).apply { elapsedMs = 6_000L }
        assertEquals(listOf(7_000L), loader.align(listOf(mp4)).flatten().map { it.startMs })
    }
}
