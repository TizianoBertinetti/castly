package com.personal.castly.data.history

import com.personal.castly.core.sniffer.SplitStreams
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.HlsPlaylist
import com.personal.castly.core.stream.StreamOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastQueueAndChoiceTest {

    @After
    fun clean() = CastQueue.clear()

    @Test
    fun `la cola va en orden y no repite`() {
        val a = VideoUrl("https://cdn/a.m3u8", StreamType.HLS, pageUrl = "https://sitio/cap1")
        val b = VideoUrl("https://cdn/b.m3u8", StreamType.HLS, pageUrl = "https://sitio/cap2")
        assertEquals(1, CastQueue.add(a))
        assertEquals(2, CastQueue.add(b))
        assertEquals(-1, CastQueue.add(a.copy(url = "https://cdn/a-otro-token.m3u8")))
        assertEquals(a, CastQueue.next())
        assertEquals(b, CastQueue.next())
        assertNull(CastQueue.next())
    }

    @Test
    fun `retomar solo si se vio un pedazo y no terminó`() {
        assertNull(CastHistory.resumePoint(10_000, 3_600_000)) // casi nada
        assertEquals(1_200_000L, CastHistory.resumePoint(1_200_000, 3_600_000))
        assertNull(CastHistory.resumePoint(3_590_000, 3_600_000)) // ya terminó
        assertNull(CastHistory.resumePoint(1_200_000, 0)) // vivo o sin duración
    }

    @Test
    fun `el historial viejo (sin progreso) se sigue leyendo`() {
        val old = "1\tTítulo\t\thttps://cdn/v.mp4\tMP4\tTV\t"
        val entry = CastHistory.decode(old).single()
        assertEquals(0L, entry.positionMs)
        val withProgress = entry.copy(positionMs = 600_000, durationMs = 1_800_000)
        assertEquals(withProgress, CastHistory.decode(CastHistory.encode(listOf(withProgress))).single())
        assertEquals(600_000L, withProgress.resumeAtMs)
    }

    @Test
    fun `YouTube respeta la calidad y el audio elegidos`() {
        fun part(height: Int? = null, key: String? = null) = SplitStreams.Part("u$height$key", 0L..1, 2L..3, height, key)
        val split = SplitStreams(
            part(1080), part(key = "en"),
            videoOptions = listOf(part(1080), part(720), part(480)),
            audioOptions = listOf(part(key = "en"), part(key = "es"))
        )
        assertEquals(720, split.choose(720, null).video.height)
        assertEquals(480, split.choose(600, null).video.height)
        assertEquals(480, split.choose(240, null).video.height) // ninguna entra: la más chica
        assertEquals("es", split.choose(null, "es").audio?.key)
        assertEquals(1080, split.choose(null, null).video.height)
    }

    @Test
    fun `HLS ofrece sus calidades y audios y respeta lo elegido`() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="en.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Español Latino",LANGUAGE="es-419",URI="lat.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="a"
            1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="a"
            720.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,CODECS="avc1.42c01e,mp4a.40.2",AUDIO="a"
            360.m3u8
        """.trimIndent()
        val options = HlsPlaylist.options(master, "https://x/m.m3u8")
        assertEquals(listOf(1080, 720, 360), options.heights)
        assertEquals(listOf("en", "es-419"), options.audios.map { it.key })
        assertEquals(360, options.lowerThan(720))
        assertNull(StreamOptions(heights = listOf(720)).lowerThan(720))

        assertEquals(720, HlsPlaylist.pickVariant(HlsPlaylist.parseMaster(master, "https://x/m.m3u8"), 720)?.height)
        // Por defecto el latino; elegido, el inglés
        assertEquals("https://x/lat.m3u8", HlsPlaylist.parseMaster(master, "https://x/m.m3u8").first().audioUrl)
        assertEquals("https://x/en.m3u8", HlsPlaylist.parseMaster(master, "https://x/m.m3u8", audioKey = "en").first().audioUrl)
        assertTrue(options.audios.first { it.key == "es-419" }.label.startsWith("Español"))
    }
}
