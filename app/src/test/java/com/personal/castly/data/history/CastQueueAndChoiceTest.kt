package com.personal.castly.data.history

import com.personal.castly.core.sniffer.SplitStreams
import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.SubtitleTrack
import com.personal.castly.core.sniffer.VideoUrl
import com.personal.castly.core.stream.HlsPlaylist
import com.personal.castly.core.stream.StreamOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CastQueueAndChoiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun clean() {
        CastQueue.clear()
        CastQueue.flushForTest()
        CastQueue.initForTest(null)
    }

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
    fun `la cola permite videos distintos desde la misma raiz SPA`() {
        val v1 = VideoUrl("https://cdn/1.m3u8", StreamType.HLS, pageUrl = "https://spa.example.com/")
        val v2 = VideoUrl("https://cdn/2.m3u8", StreamType.HLS, pageUrl = "https://spa.example.com")
        assertEquals(1, CastQueue.add(v1))
        assertEquals(2, CastQueue.add(v2))
        // Igual URL de video sigue siendo duplicado
        assertEquals(CastQueue.DUPLICATE, CastQueue.add(v2))
    }

    @Test
    fun `la cola distingue duplicado de cola llena al superar el tope`() {
        repeat(CastQueue.MAX_ITEMS) { idx ->
            val v = VideoUrl("https://cdn/v$idx.m3u8", StreamType.HLS, pageUrl = "https://sitio/cap$idx")
            assertEquals(idx + 1, CastQueue.add(v))
        }
        val extra = VideoUrl("https://cdn/extra.m3u8", StreamType.HLS, pageUrl = "https://sitio/extra")
        assertEquals(CastQueue.FULL, CastQueue.add(extra))
        assertEquals(CastQueue.DUPLICATE, CastQueue.add(VideoUrl("https://cdn/v0-bis.m3u8", StreamType.HLS, pageUrl = "https://sitio/cap0")))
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

    @Test
    fun `la cola persiste atomicamente sin cookies reordena con move y extrae con take`() {
        val dir = tmp.newFolder("queue")
        val target = File(dir, "cola.txt")
        CastQueue.initForTest(target)

        val v1 = VideoUrl(
            url = "https://cdn/1.m3u8",
            type = StreamType.HLS,
            title = "Cap 1",
            pageUrl = "https://sitio/1",
            headers = mapOf("Referer" to "https://sitio/1", "Cookie" to "secret=1"),
            subtitles = listOf(SubtitleTrack("https://cdn/1.vtt", "es", "Español"))
        )
        val v2 = VideoUrl("https://cdn/2.mp4", StreamType.MP4, title = "Cap 2", pageUrl = "https://sitio/2")
        val v3 = VideoUrl("https://cdn/3.mpd", StreamType.DASH, title = "Cap 3", pageUrl = "https://sitio/3")
        CastQueue.add(v1)
        CastQueue.add(v2)
        CastQueue.add(v3)
        assertTrue(CastQueue.move(2, 0))
        assertFalse(CastQueue.move(-1, 1))
        assertEquals(listOf("Cap 3", "Cap 1", "Cap 2"), CastQueue.items.value.map { it.title })

        val picked = CastQueue.take(v1.copy(headers = emptyMap()))
        assertEquals("https://cdn/1.m3u8", picked?.url)
        assertEquals(listOf("Cap 3", "Cap 2"), CastQueue.items.value.map { it.title })

        CastQueue.flushForTest()
        assertTrue(target.isFile)
        val savedText = target.readText()
        assertFalse("Nunca se guardan cookies en disco", "secret=1" in savedText)

        // Agregar de nuevo v1 para probar decode completo de subtítulos e headers al recargar
        CastQueue.add(v1)
        CastQueue.flushForTest()
        CastQueue.initForTest(null)
        CastQueue.clear()
        assertTrue(CastQueue.items.value.isEmpty())

        CastQueue.initForTest(target)
        assertEquals(listOf("Cap 3", "Cap 2", "Cap 1"), CastQueue.items.value.map { it.title })
        val restoredV1 = CastQueue.items.value.last()
        assertEquals("https://sitio/1", restoredV1.headers["Referer"])
        assertNull(restoredV1.headers["Cookie"])
        assertEquals("https://cdn/1.vtt", restoredV1.subtitles.single().url)
    }

    @Test
    fun `prepend inserta al principio de la cola sin duplicar ni filtrar cookies`() {
        val dir = tmp.newFolder("queue_prepend")
        val target = File(dir, "cola_prepend.txt")
        CastQueue.initForTest(target)

        val v1 = VideoUrl("https://cdn/1.m3u8", StreamType.HLS, title = "Ep 1", pageUrl = "https://sitio/1")
        val v2 = VideoUrl("https://cdn/2.m3u8", StreamType.HLS, title = "Ep 2", pageUrl = "https://sitio/2")
        val v3 = VideoUrl(
            url = "https://cdn/3.m3u8",
            type = StreamType.HLS,
            title = "Ep 3",
            pageUrl = "https://sitio/3",
            headers = mapOf("Referer" to "https://sitio/3", "Cookie" to "secret=2")
        )
        CastQueue.add(v1)
        CastQueue.add(v2)
        CastQueue.prepend(v3)
        assertEquals(listOf("Ep 3", "Ep 1", "Ep 2"), CastQueue.items.value.map { it.title })
        assertNull(CastQueue.items.value.first().headers["Cookie"])

        // Prepend de uno ya existente lo mueve al principio sin duplicarlo
        CastQueue.prepend(v2)
        assertEquals(listOf("Ep 2", "Ep 3", "Ep 1"), CastQueue.items.value.map { it.title })
    }

    @Test
    fun `contains detecta por url o pageUrl y moveToTop mueve sin desbordar`() {
        val dir = tmp.newFolder("queue_ops")
        val target = File(dir, "cola_ops.txt")
        CastQueue.initForTest(target)

        val v1 = VideoUrl("https://cdn/a.m3u8", StreamType.HLS, title = "A", pageUrl = "https://sitio/a")
        val v2 = VideoUrl("https://cdn/b.mp4", StreamType.MP4, title = "B", pageUrl = "https://sitio/b")
        val v3 = VideoUrl("https://cdn/c.ts", StreamType.UNKNOWN, title = "C", pageUrl = null)
        CastQueue.add(v1)
        CastQueue.add(v2)
        CastQueue.add(v3)

        assertTrue(CastQueue.contains(v1))
        assertTrue(CastQueue.contains(VideoUrl("https://cdn/otra-url.m3u8", StreamType.HLS, pageUrl = "https://sitio/b")))
        assertFalse(CastQueue.contains(VideoUrl("https://cdn/otro.mp4", StreamType.MP4, pageUrl = "https://sitio/d")))

        assertFalse(CastQueue.moveToTop(0))
        assertFalse(CastQueue.moveToTop(-1))
        assertFalse(CastQueue.moveToTop(3))
        assertTrue(CastQueue.moveToTop(2))
        assertEquals(listOf("C", "A", "B"), CastQueue.items.value.map { it.title })
    }

    @Test
    fun `addAll agrega multiples videos locales en orden omitiendo duplicados y respetando tope`() {
        val dir = tmp.newFolder("queue_batch")
        val target = File(dir, "cola_batch.txt")
        CastQueue.initForTest(target)

        val v1 = VideoUrl("content://media/external/video/1", StreamType.MP4, title = "Clip 1")
        val v2 = VideoUrl("content://media/external/video/2", StreamType.MP4, title = "Clip 2")
        val v3 = VideoUrl("content://media/external/video/3", StreamType.MP4, title = "Clip 3")

        val res = CastQueue.addAll(listOf(v1, v2, v1, v3))
        assertEquals(3, res.added)
        assertEquals(1, res.duplicates)
        assertEquals(0, res.skippedFull)
        assertEquals(3, res.queueSize)
        assertEquals(listOf("Clip 1", "Clip 2", "Clip 3"), CastQueue.items.value.map { it.title })

        // Re-enviar todos duplicados no agrega nada
        val dupRes = CastQueue.addAll(listOf(v1, v2))
        assertEquals(0, dupRes.added)
        assertEquals(2, dupRes.duplicates)
        assertEquals(3, dupRes.queueSize)

        // Llenar hasta MAX_ITEMS y verificar skippedFull
        val rest = (4..(CastQueue.MAX_ITEMS + 2)).map { idx ->
            VideoUrl("content://media/external/video/$idx", StreamType.MP4, title = "Clip $idx")
        }
        val fullRes = CastQueue.addAll(rest)
        assertEquals(CastQueue.MAX_ITEMS - 3, fullRes.added)
        assertEquals(2, fullRes.skippedFull)
        assertEquals(CastQueue.MAX_ITEMS, fullRes.queueSize)
    }

    @Test
    fun `formatMultiLocalQueueMessage describe agregados duplicados cola llena y errores`() {
        assertEquals(
            "3 videos agregados a la cola (3 en espera)",
            com.personal.castly.ui.home.formatMultiLocalQueueMessage(
                CastQueue.BatchAddResult(added = 3, duplicates = 0, skippedFull = 0, queueSize = 3)
            )
        )
        assertEquals(
            "2 videos agregados a la cola (5 en espera) · 1 archivo no se pudo abrir",
            com.personal.castly.ui.home.formatMultiLocalQueueMessage(
                CastQueue.BatchAddResult(added = 2, duplicates = 0, skippedFull = 0, queueSize = 5),
                unreadableCount = 1
            )
        )
        assertEquals(
            "Esos videos ya estaban en la cola",
            com.personal.castly.ui.home.formatMultiLocalQueueMessage(
                CastQueue.BatchAddResult(added = 0, duplicates = 2, skippedFull = 0, queueSize = 2)
            )
        )
        assertEquals(
            "La cola está llena (máximo ${CastQueue.MAX_ITEMS} videos)",
            com.personal.castly.ui.home.formatMultiLocalQueueMessage(
                CastQueue.BatchAddResult(added = 0, duplicates = 0, skippedFull = 2, queueSize = CastQueue.MAX_ITEMS)
            )
        )
    }
}
