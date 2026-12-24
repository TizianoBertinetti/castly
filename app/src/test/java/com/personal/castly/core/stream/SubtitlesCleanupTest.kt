package com.personal.castly.core.stream

import com.personal.castly.core.sniffer.SubtitleTrack
import org.junit.Assert.assertEquals
import org.junit.Test

/** Rarezas de subtítulos reales que se veían mal en el TV. */
class SubtitlesCleanupTest {

    private fun texts(text: String) = Subtitles.parse(text).map { it.text }

    @Test
    fun rollingAutomaticCaptionsShowEachLineOnce() {
        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:02.000 align:start position:0%
            #
            hola<00:00:01.500><c> a</c>

            00:00:02.000 --> 00:00:02.010 align:start position:0%
            hola a
            #

            00:00:02.010 --> 00:00:04.000 align:start position:0%
            hola a
            todos<00:00:03.000><c> hoy</c>

            00:00:04.000 --> 00:00:04.010 align:start position:0%
            todos hoy
            #

            00:00:04.010 --> 00:00:06.000 align:start position:0%
            todos hoy
            empezamos

            00:00:06.000 --> 00:00:06.010 align:start position:0%
            empezamos
            #
        """.trimIndent().replace("#", " ")
        assertEquals(listOf("hola a", "todos hoy", "empezamos"), texts(vtt))
        assertEquals(1_000L, Subtitles.parse(vtt).first().startMs)
    }

    @Test
    fun repeatedLinesInNormalSubtitlesStay() {
        assertEquals(listOf("¡No!", "¡No!"), texts("1\n00:00:01,000 --> 00:00:02,000\n¡No!\n\n2\n00:00:03,000 --> 00:00:04,000\n¡No!\n"))
    }

    @Test
    fun positionTagsEntitiesAndStrayNumbersAreRemoved() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\n{\\an8}&#191;Qu&#xE9; &amp; qui&#233;n?\n2\n00:00:03,000 --> 00:00:04,000\nTenía 30\n"
        assertEquals(listOf("¿Qué & quién?", "Tenía 30"), texts(srt))
    }

    @Test
    fun hlsPiecesSayWhereTheirClockStarts() {
        fun clock(mpegts: Long, local: String) =
            Subtitles.timestampMapMs("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:$mpegts,LOCAL:$local\n\n00:00:01.000 --> 00:00:02.000\nx\n")
        // Cómo se alinean los pedazos está en SubtitleLoaderTest
        assertEquals(10_000L, clock(900_000, "00:00:00.000"))
        assertEquals(0L, clock(900_000, "00:00:10.000"))
    }

    @Test
    fun spanishIsRecognizedInAnyLanguageAndForcedOnesDoNotCount() {
        fun preference(language: String?, label: String?) = SubtitleTrack("https://cdn/x.vtt", language, label).preference
        assertEquals(2, preference(null, "Spanish"))
        assertEquals(3, preference(null, "Spanish (Latin America)"))
        assertEquals(3, preference("es-419", null))
        assertEquals(2, preference("spa", "Castellano"))
        assertEquals(0, preference("es", "Español (forzados)"))
        assertEquals(0, preference("est", "Eesti"))
        assertEquals(0, preference("en", "English"))
    }
}
