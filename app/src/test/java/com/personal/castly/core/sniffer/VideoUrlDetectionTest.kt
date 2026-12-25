package com.personal.castly.core.sniffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Qué pedidos de la página se toman como video. Casos reales del modo diagnóstico. */
class VideoUrlDetectionTest {

    private fun detected(url: String) = VideoSnifferClient.isVideoUrl(url)
    private fun type(url: String) = VideoSnifferClient.detectStreamType(url)

    @Test
    fun streamsWithTokens() {
        val espn = "https://s2.envivoslatam99.sbs/espn/tracks-v1a1/mono.m3u8?ip=190.246.87.225&token=594f711c-f1-1791437927"
        assertTrue(detected(espn))
        assertEquals(StreamType.HLS, type(espn))
        assertTrue(detected("https://cdn.example.com/peli/video.MP4?expires=1&sig=x"))
        assertEquals(StreamType.MP4, type("https://cdn.example.com/peli/video.mp4?expires=1"))
        assertEquals(StreamType.DASH, type("https://cdn.example.com/live/manifest.mpd"))
        assertTrue(detected("https://cdn.example.com/hls/canal7/chunklist"))
    }

    /** Ping de errores de JW Player en AngulismoTV: lleva el .mpd del player en el query, es un gif. */
    @Test
    fun trackingPixelWithAnMpdInTheQuery() {
        val ping = "https://prd.jwpltx.com/v1/error/ping.gif?h=-2038434748&e=err&n=7132459853015890" +
            "&pii=false&mu=https%3A%2F%2Fcdn.example.com%2Fespn%2Fmanifest.mpd&tv=8.33.2"
        assertFalse(detected(ping))
        assertEquals(StreamType.UNKNOWN, type(ping))
    }

    /** La página del player de AngulismoTV recibe el m3u8 por parámetro: es HTML, no el video. */
    @Test
    fun playerPageWithTheStreamInTheQuery() {
        assertFalse(detected("https://angulismotv.pages.dev/player-m3u8.html?url=https%3A%2F%2Fcdn.example.com%2Fespn.m3u8&autoplay=1"))
        assertFalse(detected("https://embed.example.com/player?file=https://cdn.example.com/video.mp4"))
    }

    /** En las carpetas /hls/ y /dash/ también viven la librería del player, imágenes y paneles. */
    @Test
    fun filesInsideStreamFolders() {
        listOf("libs/hls/hls.min.js", "hls/poster.jpg", "assets/dash/main.css", "dash/config.json", "dash/").forEach {
            assertFalse(it, detected("https://cdn.example.com/$it"))
        }
        assertTrue(detected("https://cdn.example.com/hls/v1.2/master"))
        assertTrue(detected("https://cdn.example.com/hls/v1/master.m3u8"))
    }

    /** Los pedazos de un MP4 cortado no son el video: lo es el manifiesto. */
    @Test
    fun fragmentedMp4PiecesAreNotTheVideo() {
        listOf("init.mp4", "init-v1.mp4", "init_0.mp4", "init-stream0.mp4", "seg-12-v1-a1.mp4", "chunk_7.mp4", "segment3.mp4").forEach {
            assertFalse(it, detected("https://cdn.example.com/peli/$it"))
        }
        listOf("peli.mp4", "segmento-final.mp4", "initiative.mp4", "chunky.mp4", "fragmentos.mp4").forEach {
            assertTrue(it, detected("https://cdn.example.com/peli/$it"))
        }
    }

    @Test
    fun subtitleFiles() {
        assertTrue(VideoSnifferClient.isSubtitleUrl("https://cdn.example.com/es.ass?x=1"))
        assertTrue(VideoSnifferClient.isSubtitleUrl("https://cdn.example.com/es.ttml"))
        assertFalse(VideoSnifferClient.isSubtitleUrl("https://cdn.example.com/thumbnails.vtt"))
    }

    @Test
    fun thumbnailsAndPagesAreNotVideo() {
        assertFalse(detected("https://cdn.example.com/thumbs/video.mp4.jpg"))
        assertFalse(detected("https://angulismotv.pages.dev/"))
        assertFalse(detected("https://mp4.example.com"))
        assertTrue(detected("https://cdn.example.com/video.mp4/index.m3u8"))
        assertEquals(StreamType.HLS, type("https://cdn.example.com/video.mp4/index.m3u8"))
    }

    @Test
    fun subtitlePiecesAreNotLooseSubtitles() {
        assertTrue(VideoSnifferClient.isSubtitleUrl("https://cdn.example.com/perseguidos.srt"))
        assertFalse(VideoSnifferClient.isSubtitleUrl("https://cdn.example.com/seg12.vtt"))
    }
}
