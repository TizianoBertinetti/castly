package com.personal.castly.data.history

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.StreamChoice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class SeriesChoicesTest {

    private val file: File = File.createTempFile("elecciones", ".txt")

    @After
    fun clean() {
        SeriesChoices.clear()
        SeriesChoices.flushForTest()
        file.delete()
    }

    private fun key(title: String, page: String = "https://www.sitio.com/x") = SeriesChoices.keyFor(title, page)

    private fun video(title: String, page: String = "https://sitio.com/a") =
        VideoUrl("https://cdn/$title.m3u8", StreamType.HLS, title = title, pageUrl = page)

    @Test
    fun `los capitulos de una serie comparten clave aunque cambie la forma de numerarlos`() {
        val expected = "sitio.com|dark"
        listOf(
            "Dark 1x03 - Pasado y presente | Sitio", "Ver Dark S02E10 online", "Dark T1 E5", "Dark - Temporada 2 Capítulo 4",
            "Dark: Capítulo 7", "Capítulo 5 de Dark", "DARK Episodio 12", "Dark 2da temporada capitulo 1"
        ).forEach { assertEquals(it, expected, key(it)) }
    }

    @Test
    fun `sin marca de capitulo se ignora el numero`() {
        assertEquals(key("One Piece 1071 Sub Español"), key("One Piece 1072 Sub Español"))
        assertNotEquals(key("Naruto 1"), key("Bleach 1"))
    }

    @Test
    fun `otro sitio es otra serie y sin titulo no hay clave`() {
        assertNotEquals(key("Dark 1x01"), key("Dark 1x01", "https://otro.com/x"))
        assertNull(key(""))
        assertNull(key("Capítulo 4"))
        assertNull(SeriesChoices.keyFor(null, null))
    }

    @Test
    fun `el capitulo siguiente recibe lo elegido y la calidad solo en la misma tele`() {
        SeriesChoices.remember(
            video("Dark 1x01"), "tele-a",
            StreamChoice(720, "de", true, "https://cdn/1x01.en.vtt", "English", 1_500L)
        )
        val expected = StreamChoice(720, "de", true, null, "English", 1_500L)
        assertEquals(expected, SeriesChoices.choiceFor(video("Dark 1x02"), "tele-a", 480))
        assertEquals(expected.copy(maxHeight = 480), SeriesChoices.choiceFor(video("Dark 1x02"), "tele-b", 480))
        assertNull(SeriesChoices.choiceFor(video("Lost 1x02"), "tele-a", null))
        assertNull(SeriesChoices.choiceFor(null, "tele-a", null))
    }

    @Test
    fun `un archivo del telefono y su desfase son de ese capitulo`() {
        SeriesChoices.remember(video("Dark 1x01"), "t", StreamChoice(null, "de", true, "content://x/1", "1x01.srt", 700L))
        assertEquals(StreamChoice(audioKey = "de"), SeriesChoices.choiceFor(video("Dark 1x02"), "t", null))
    }

    @Test
    fun `se guarda en disco y tolera lineas rotas`() {
        SeriesChoices.init(file)
        SeriesChoices.flushForTest()
        SeriesChoices.remember(video("Dark 1x01"), "t", StreamChoice(1080, null, false))
        SeriesChoices.flushForTest()
        val entries = SeriesChoices.decode(file.readText() + "\nrota\n")
        assertEquals(listOf("sitio.com|dark"), entries.map { it.key })
        assertEquals(StreamChoice(1080, null, false), entries.single().choice)
    }
}
