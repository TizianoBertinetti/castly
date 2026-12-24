package com.personal.castly.data.history

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** "Seguir viendo" y la cola recuerdan cuál es el próximo capítulo, y leen los archivos de versiones viejas. */
class NextEpisodePersistenceTest {

    private val video = VideoUrl(
        "https://cdn/1.m3u8", StreamType.HLS, title = "1x01", pageUrl = "https://site/1x01", nextPage = "https://site/1x02"
    )

    @Test
    fun queueKeepsTheNextEpisodeAndReadsOldFiles() {
        val text = CastQueue.encode(listOf(video))
        assertEquals("https://site/1x02", CastQueue.decode(text).single().nextPage)
        val old = CastQueue.decode(text.substringBeforeLast('\t')).single()
        assertNull(old.nextPage)
        assertEquals("1x01", old.title)
    }

    @Test
    fun historyKeepsTheNextEpisodeAndReadsOldFiles() {
        val entry = CastHistoryEntry("1x01", "https://site/1x01", "https://cdn/1.m3u8", StreamType.HLS, emptyMap(), "TV", 5L, 1L, 2L, "https://site/1x02")
        val text = CastHistory.encode(listOf(entry))
        assertEquals("https://site/1x02", CastHistory.decode(text).single().toVideoUrl().nextPage)
        val old = CastHistory.decode(text.substringBeforeLast('\t')).single()
        assertNull(old.nextPage)
        assertEquals(2L, old.durationMs)
    }

    @Test
    fun aPendingEpisodeSurvivesTheQueue() {
        val pending = video.nextEpisode()!!
        assertEquals(true, CastQueue.decode(CastQueue.encode(listOf(pending))).single().isPendingPage)
        assertEquals(false, video.isPendingPage)
    }

    @Test
    fun theSameVideoIsRecognizedHoweverItsAddressIsWritten() {
        fun same(a: String?, sa: String, b: String?, sb: String) = CastHistory.sameVideo(a, sa, b, sb)
        val yt = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        assertEquals(true, same(yt, "https://x/1", "https://m.youtube.com/watch?v=dQw4w9WgXcQ&pp=abc&list=RDx&t=3s", "https://x/2"))
        assertEquals(true, same(yt, "https://x/1", "https://youtu.be/dQw4w9WgXcQ?si=z", "https://x/2"))
        assertEquals(false, same(yt, "https://x/1", "https://www.youtube.com/watch?v=fNk_zzaMoSs", "https://x/2"))
        // Canales en vivo: cada uno tiene su dirección y el stream cambia con cada partido
        assertEquals(true, same("https://canales/?o=1", "https://x/a.m3u8", "https://canales/?o=1", "https://x/b.m3u8"))
        assertEquals(false, same("https://canales/?o=1", "https://x/a.m3u8", "https://canales/?o=2", "https://x/b.m3u8"))
        // Portada del sitio: mismo stream con otro token
        assertEquals(true, same("https://tv/", "https://x/a.m3u8?t=1", "https://tv/", "https://x/a.m3u8?t=2"))
        assertEquals(false, same("https://tv/", "https://x/a.m3u8?t=1", "https://tv/", "https://x/b.m3u8?t=1"))
        assertEquals(false, same("https://tv/", "https://x/play.php?id=1", "https://tv/", "https://x/play.php?id=2"))
    }
}
