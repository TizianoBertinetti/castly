package com.personal.castly.data.history

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastHistoryTest {

    @Test
    fun `se guarda y se lee igual, aunque el título tenga tabs, cr y saltos`() {
        val entries = listOf(
            CastHistoryEntry(
                title = "Película\tcon tab\ry salto \n y \\ barra",
                pageUrl = "https://sitio.com/peli",
                streamUrl = "https://cdn.com/master.m3u8?a=1&b=2",
                type = StreamType.HLS,
                headers = mapOf("Referer" to "https://sitio.com/", "User-Agent" to "Mozilla/5.0 (X; Y)"),
                deviceName = "Philips 55PFL8008",
                castAtMs = 1_790_000_000_000
            ),
            CastHistoryEntry("Otro", null, "https://cdn.com/v.mp4", StreamType.MP4, emptyMap(), "Living", 5)
        )
        assertEquals(entries, CastHistory.decode(CastHistory.encode(entries)))
    }

    @Test
    fun `una línea rota no tira abajo el resto`() {
        val ok = CastHistory.encode(listOf(CastHistoryEntry("Bien", null, "u", StreamType.MP4, emptyMap(), "TV", 1)))
        assertEquals(listOf("Bien"), CastHistory.decode("basura sin campos\n$ok").map { it.title })
    }

    @Test
    fun `las cookies de historiales viejos no se cargan`() {
        val old = CastHistory.encode(listOf(
            CastHistoryEntry("Peli", null, "u", StreamType.HLS, mapOf("Referer" to "r", "Cookie" to "sesion=123"), "TV", 1)
        ))
        assertEquals(mapOf("Referer" to "r"), CastHistory.decode(old).single().headers)
    }

    @Test
    fun `raíz genérica SPA no colisiona pero página específica sí`() {
        val rootEntry = CastHistoryEntry("Uno", "https://spa.example/", "https://cdn/1.m3u8", StreamType.HLS, emptyMap(), "TV", 1)
        assertFalse(rootEntry.sameVideo("https://spa.example/", "https://cdn/2.m3u8"))
        assertTrue(rootEntry.sameVideo("https://otro/", "https://cdn/1.m3u8"))

        val detailEntry = CastHistoryEntry("Peli", "https://yt.example/watch?v=abc", "https://cdn/old.mp4", StreamType.MP4, emptyMap(), "TV", 1)
        assertTrue(detailEntry.sameVideo("https://yt.example/watch?v=abc", "https://cdn/new.mp4"))
    }

    @Test
    fun `record con resetProgress limpia el progreso guardado`() {
        CastHistory.clear()
        try {
            val video = VideoUrl("https://cdn/v.mp4", StreamType.MP4, pageUrl = "https://sitio.example/v/1")
            CastHistory.record(video, "V", "TV")
            CastHistory.updateProgress(video.pageUrl, video.url, 120_000L, 600_000L)
            assertEquals(120_000L, CastHistory.resumeAtFor(video))

            CastHistory.record(video, "V", "TV", resetProgress = true)
            assertEquals(0L, CastHistory.entries.value.single().positionMs)
            assertEquals(null, CastHistory.resumeAtFor(video))
        } finally {
            CastHistory.clear()
        }
    }
}
