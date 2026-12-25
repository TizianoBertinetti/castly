package com.personal.castly.ui.browser

import com.personal.castly.core.sniffer.StreamType
import com.personal.castly.core.sniffer.VideoUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectedVideoCatalogTest {

    @Test
    fun `si la pagina ofrece el mismo video en OGG y MP4 se elige el MP4`() {
        val catalog = DetectedVideoCatalog()
        val mp4 = VideoUrl("https://cdn.example/mov.mp4", StreamType.MP4)
        val ogg = VideoUrl("https://cdn.example/mov.ogg?v=1", StreamType.MP4)
        catalog.onDetected(mp4, nowMs = 1_000L)
        catalog.onDetected(ogg, nowMs = 1_100L)
        assertEquals(mp4.url, catalog.active?.url)
        assertEquals(listOf("MP4", "OGG"), catalog.videos.map { streamBadgeLabel(it) })
    }

    @Test
    fun `conserva multiples videos de hosts o carpetas distintas y fusiona repetidos`() {
        val catalog = DetectedVideoCatalog()
        val ad = VideoUrl("https://ads.example.net/promo/clip.mp4", StreamType.MP4)
        val movie = VideoUrl("https://cdn.example.com/movie/master.m3u8", StreamType.HLS)
        val embed = VideoUrl("https://mirror.example.org/watch/stream.mpd", StreamType.DASH)

        assertTrue(catalog.onDetected(ad, nowMs = 1_000L))
        assertTrue(catalog.onDetected(movie, nowMs = 1_500L))
        assertTrue(catalog.onDetected(embed, nowMs = 2_000L))
        assertEquals(3, catalog.videos.size)
        // Por prioridad: HLS/DASH empata en prioridad 3 y gana el más reciente (DASH 2_000 > HLS 1_500 > MP4)
        assertEquals(embed.url, catalog.active?.url)

        // Misma URL con headers/sourceFrame más ricos se fusiona sin duplicar
        assertTrue(
            catalog.onDetected(
                VideoUrl(
                    url = movie.url,
                    type = StreamType.HLS,
                    headers = mapOf("Referer" to "https://player.example.com/"),
                    sourceFrame = "https://player.example.com/embed/1"
                ),
                nowMs = 2_500L
            )
        )
        assertEquals(3, catalog.videos.size)
        val merged = catalog.videos.first { it.url == movie.url }
        assertEquals("https://player.example.com/", merged.headers["Referer"])
        assertEquals("https://player.example.com/embed/1", merged.sourceFrame)
    }

    @Test
    fun `agrupa subplaylists HLS en mismo host y carpeta salvo llegada del master`() {
        val catalog = DetectedVideoCatalog()
        assertTrue(catalog.onDetected(VideoUrl("https://cdn.example.com/s1/720.m3u8", StreamType.HLS), 1_000L))
        // Otra variante en misma carpeta dentro de 8s se descarta
        assertFalse(catalog.onDetected(VideoUrl("https://cdn.example.com/s1/audio.m3u8", StreamType.HLS), 2_000L))
        assertEquals(1, catalog.videos.size)

        // Si llega master/playlist dentro de 8s en la misma carpeta, promueve reemplazando a la variante suelta
        assertTrue(catalog.onDetected(VideoUrl("https://cdn.example.com/s1/master.m3u8", StreamType.HLS), 3_000L))
        assertEquals(1, catalog.videos.size)
        assertEquals("https://cdn.example.com/s1/master.m3u8", catalog.active?.url)

        // Pasados > 8s o desde otra carpeta, sí se agrega como otro video distinto
        assertTrue(catalog.onDetected(VideoUrl("https://cdn.example.com/s2/index.m3u8", StreamType.HLS), 4_000L))
        assertEquals(2, catalog.videos.size)
    }

    @Test
    fun `seleccion manual se preserva remove limpia seleccion y respeta tope maximo`() {
        val catalog = DetectedVideoCatalog()
        val mp4 = VideoUrl("https://cdn.example.com/v.mp4", StreamType.MP4)
        val hls = VideoUrl("https://cdn.example.com/live/v.m3u8", StreamType.HLS)
        catalog.onDetected(mp4, 1_000L)
        catalog.onDetected(hls, 2_000L)
        assertEquals(hls.url, catalog.active?.url)

        assertTrue(catalog.select(mp4.url))
        assertEquals(mp4.url, catalog.active?.url)

        // Llenar más allá de MAX_DETECTED_VIDEOS con streams WebSocket de mayor prioridad no desaloja la selección manual
        for (i in 1..DetectedVideoCatalog.MAX_DETECTED_VIDEOS + 2) {
            catalog.onDetected(VideoUrl("wss://ws$i.example.com/stream", StreamType.WEBSOCKET), 3_000L + i)
        }
        assertEquals(DetectedVideoCatalog.MAX_DETECTED_VIDEOS, catalog.videos.size)
        assertEquals(mp4.url, catalog.active?.url)
        assertEquals(StreamType.WEBSOCKET, catalog.videos.first().type)

        // onAudioOnly / remove limpia la selección actual si correspondía
        assertTrue(catalog.remove(mp4.url))
        assertEquals(StreamType.WEBSOCKET, catalog.active?.type)

        // setResolved reemplaza todo con la URL resuelta del extractor
        val yt = VideoUrl("https://youtube.com/watch?v=abc", StreamType.HLS, pageUrl = "https://youtube.com/watch?v=abc")
        catalog.setResolved(yt, 10_000L)
        assertEquals(listOf(yt), catalog.videos)
        assertEquals(yt, catalog.active)

        catalog.clear()
        assertTrue(catalog.videos.isEmpty())
        assertNull(catalog.active)
    }

    @Test
    fun `master agrupa variantes en misma carpeta y subcarpetas incluso tras ocho segundos`() {
        val catalog = DetectedVideoCatalog()
        assertTrue(catalog.onDetected(VideoUrl("https://cdn.example.com/s1/master.m3u8", StreamType.HLS), 1_000L))

        // Pasados 60 s, variantes adaptativas de la misma carpeta o subcarpeta no se duplican
        assertFalse(catalog.onDetected(VideoUrl("https://cdn.example.com/s1/1080p.m3u8", StreamType.HLS), 61_000L))
        assertFalse(catalog.onDetected(VideoUrl("https://cdn.example.com/s1/720p/index.m3u8", StreamType.HLS), 62_000L))
        assertEquals(1, catalog.videos.size)

        // Si las variantes llegan antes que el master (incluso > 8 s entre sí), el master las reemplaza limpiamente
        val late = DetectedVideoCatalog()
        val v720 = VideoUrl("https://cdn.example.com/vod/720.m3u8", StreamType.HLS)
        val v360 = VideoUrl("https://cdn.example.com/vod/360/index.m3u8", StreamType.HLS)
        assertTrue(late.onDetected(v720, 1_000L))
        assertTrue(late.onDetected(v360, 12_000L))
        assertTrue(late.select(v360.url))
        assertTrue(late.onDetected(VideoUrl("https://cdn.example.com/vod/master.m3u8", StreamType.HLS), 20_000L))
        assertEquals(1, late.videos.size)
        assertEquals("https://cdn.example.com/vod/master.m3u8", late.active?.url)

        // Dos canales distintos no-master en misma carpeta con > 8 s de diferencia siguen coexistiendo
        val multi = DetectedVideoCatalog()
        assertTrue(multi.onDetected(VideoUrl("https://cdn.example.com/live/ch1.m3u8", StreamType.HLS), 1_000L))
        assertTrue(multi.onDetected(VideoUrl("https://cdn.example.com/live/ch2.m3u8", StreamType.HLS), 15_000L))
        assertEquals(2, multi.videos.size)
    }

    @Test
    fun `master absorbe subvariantes en subcarpetas aunque el archivo incluya playlist en el nombre`() {
        val base = "https://encoders.example.tv/b9fd370e"
        val master = "$base/master-live.m3u8"
        val audio = "$base/4c5f34fa/audio/streamPlaylist-live.m3u8"
        val v0 = "$base/4c5f34fa/0/streamPlaylist-live.m3u8"
        val v2 = "$base/4c5f34fa/2/streamPlaylist-live.m3u8"

        // Caso 1: llega master primero y luego las pistas de audio/video
        val catalog = DetectedVideoCatalog()
        assertTrue(catalog.onDetected(VideoUrl(master, StreamType.HLS), 1_000L))
        assertFalse(catalog.onDetected(VideoUrl(audio, StreamType.HLS), 2_000L))
        assertFalse(catalog.onDetected(VideoUrl(v0, StreamType.HLS), 2_100L))
        assertFalse(catalog.onDetected(VideoUrl(v2, StreamType.HLS), 2_200L))
        assertEquals(1, catalog.videos.size)
        assertEquals(master, catalog.active?.url)

        // Caso 2: llegan las pistas primero y el master después
        val late = DetectedVideoCatalog()
        assertTrue(late.onDetected(VideoUrl(audio, StreamType.HLS), 1_000L))
        assertTrue(late.onDetected(VideoUrl(v2, StreamType.HLS), 1_100L))
        assertTrue(late.onDetected(VideoUrl(master, StreamType.HLS), 2_000L))
        assertEquals(1, late.videos.size)
        assertEquals(master, late.active?.url)
    }

    @Test
    fun `master confirmado por contenido absorbe subvariantes y gana sobre variante de otro CDN`() {
        val masterUrl = "https://site-a.example/v/abc123.m3u8"
        val subVideo = "https://site-a.example/v/720p/stream.m3u8"
        val subAudio = "https://site-a.example/v/audio/es.m3u8"
        val otherCdnVariant = "https://cdn-b.example/media/1080p.m3u8"

        val catalog = DetectedVideoCatalog()
        // Llega primero la URL genérica (sin "master" ni "playlist") y sus subvariantes
        assertTrue(catalog.onDetected(VideoUrl(masterUrl, StreamType.HLS), 1_000L))
        assertTrue(catalog.onDetected(VideoUrl(subVideo, StreamType.HLS), 1_100L))
        assertTrue(catalog.onDetected(VideoUrl(subAudio, StreamType.HLS), 1_200L))
        // Luego el sniffer confirma por contenido (#EXT-X-STREAM-INF) que abc123.m3u8 es master
        assertTrue(catalog.onDetected(VideoUrl(masterUrl, StreamType.HLS, isMasterPlaylist = true), 1_300L))
        assertEquals(1, catalog.videos.size)
        assertTrue(catalog.active!!.isMasterPlaylist)
        assertEquals(masterUrl, catalog.active?.url)

        // Aunque llegue después una variante suelta desde otro CDN, el master confirmado sigue activo #1
        assertTrue(catalog.onDetected(VideoUrl(otherCdnVariant, StreamType.HLS), 2_000L))
        assertEquals(2, catalog.videos.size)
        assertEquals(masterUrl, catalog.active?.url)
    }

    @Test
    fun `shouldClearCatalogOnNavigation limpia en SPA y reload sin romper hash ni stream directo`() {
        // Cambio real de ruta o query en SPA: limpia
        assertTrue(
            shouldClearCatalogOnNavigation(
                previousUrl = "https://sitio.example/ver/pelicula-1",
                nextUrl = "https://sitio.example/ver/pelicula-2",
                isReload = false,
                hasDirectVideoMatch = false
            )
        )
        assertTrue(
            shouldClearCatalogOnNavigation(
                previousUrl = "https://sitio.example/watch?v=uno",
                nextUrl = "https://sitio.example/watch?v=dos",
                isReload = false,
                hasDirectVideoMatch = false
            )
        )

        // Cambio solo de fragmento (#): conserva
        assertFalse(
            shouldClearCatalogOnNavigation(
                previousUrl = "https://sitio.example/ver/pelicula-1#player",
                nextUrl = "https://sitio.example/ver/pelicula-1#comentarios",
                isReload = false,
                hasDirectVideoMatch = false
            )
        )

        // Recarga explícita en misma URL: limpia
        assertTrue(
            shouldClearCatalogOnNavigation(
                previousUrl = "https://sitio.example/ver/pelicula-1",
                nextUrl = "https://sitio.example/ver/pelicula-1",
                isReload = true,
                hasDirectVideoMatch = false
            )
        )

        // Stream directo ya detectado (C-3) o URL inicial vacía: conserva
        assertFalse(
            shouldClearCatalogOnNavigation(
                previousUrl = "https://sitio.example/",
                nextUrl = "https://cdn.example/video.m3u8",
                isReload = false,
                hasDirectVideoMatch = true
            )
        )
        assertFalse(
            shouldClearCatalogOnNavigation(
                previousUrl = "",
                nextUrl = "https://sitio.example/",
                isReload = false,
                hasDirectVideoMatch = false
            )
        )
    }

    @Test
    fun `los pedazos de un DASH o de un playlist no se listan como videos`() {
        val catalog = DetectedVideoCatalog()
        fun video(path: String, type: StreamType) = VideoUrl("https://cdn.example/$path", type)
        catalog.onDetected(video("a/v1/s1.mp4", StreamType.MP4), 0)
        catalog.onDetected(video("otra/peli.mp4", StreamType.MP4), 1)
        catalog.onDetected(video("a/m.mpd", StreamType.DASH), 2)
        assertFalse(catalog.onDetected(video("a/v1/s2.mp4", StreamType.MP4), 3))
        assertEquals(listOf("https://cdn.example/a/m.mpd", "https://cdn.example/otra/peli.mp4"), catalog.videos.map { it.url })
        catalog.select("https://cdn.example/otra/peli.mp4")
        assertTrue(catalog.removeAll(setOf("https://cdn.example/otra/peli.mp4", "https://cdn.example/x")))
        assertEquals("https://cdn.example/a/m.mpd", catalog.active?.url)
    }
}
