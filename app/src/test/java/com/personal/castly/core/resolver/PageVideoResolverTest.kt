package com.personal.castly.core.resolver

import com.personal.castly.core.resolver.PageVideoResolver.Site
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageVideoResolverTest {

    @Test
    fun reconoceLinksDeYoutube() {
        listOf(
            "https://www.youtube.com/watch?v=jNQXAC9IVRw",
            "https://m.youtube.com/watch?feature=share&v=jNQXAC9IVRw",
            "https://youtu.be/jNQXAC9IVRw?si=abc",
            "https://www.youtube.com/shorts/jNQXAC9IVRw",
            "https://www.youtube.com/live/jNQXAC9IVRw",
        ).forEach { assertEquals(it, "jNQXAC9IVRw", PageVideoResolver.youtubeId(it)) }
    }

    @Test
    fun ignoraPaginasDeYoutubeQueNoSonUnVideo() {
        listOf(
            "https://m.youtube.com/",
            "https://www.youtube.com/results?search_query=hola",
            "https://www.youtube.com/@canal",
            "https://www.youtube.com/watch?v=corto",
            "https://notyoutube.com/watch?v=jNQXAC9IVRw",
        ).forEach { assertNull(it, PageVideoResolver.siteOf(it)) }
    }

    @Test
    fun reconoceLinksDeVk() {
        assertEquals("-22822305" to "456239093", PageVideoResolver.vkVideo("https://vk.com/video-22822305_456239093"))
        assertEquals("-22822305" to "456239093", PageVideoResolver.vkVideo("https://m.vk.com/video?z=video-22822305_456239093%2Fpl_1"))
        assertEquals("123" to "456", PageVideoResolver.vkVideo("https://vkvideo.ru/video123_456"))
        assertEquals(Site.VK, PageVideoResolver.siteOf("https://vk.ru/video-1_2"))
        assertNull(PageVideoResolver.siteOf("https://vk.com/feed"))
        assertNull(PageVideoResolver.siteOf("https://vk.com/video"))
    }

    @Test
    fun vkElijeLaMejorCalidadYCaeAlHls() {
        val json = """{"mp4_360":"https:\/\/cdn\/a.mp4?x=1","mp4_720":"https:\/\/cdn\/b.mp4?x=2","hls_ondemand":"https:\/\/cdn\/c.m3u8"}"""
        assertEquals("https://cdn/b.mp4?x=2", VkResolver.extract(json))
        assertEquals("https://cdn/c.m3u8", VkResolver.extract("""{"hls_ondemand":"https:\/\/cdn\/c.m3u8"}"""))
        assertNull(VkResolver.extract("{}"))
    }

    @Test
    fun reconoceLinksDeDailymotionYVimeo() {
        assertEquals("x8abcd1", PageVideoResolver.dailymotionId("https://www.dailymotion.com/video/x8abcd1"))
        assertEquals("x8abcd1", PageVideoResolver.dailymotionId("https://www.dailymotion.com/video/x8abcd1_titulo-largo"))
        assertEquals("x8abcd1", PageVideoResolver.dailymotionId("https://dai.ly/x8abcd1"))
        assertEquals("x8abcd1", PageVideoResolver.dailymotionId("https://geo.dailymotion.com/player.html?video=x8abcd1"))
        assertNull(PageVideoResolver.siteOf("https://www.dailymotion.com/es"))
        assertEquals("76979871", PageVideoResolver.vimeoId("https://vimeo.com/76979871"))
        assertEquals("76979871", PageVideoResolver.vimeoId("https://vimeo.com/channels/staffpicks/76979871"))
        assertEquals("76979871", PageVideoResolver.vimeoId("https://player.vimeo.com/video/76979871?h=abc"))
        assertEquals(Site.VIMEO, PageVideoResolver.siteOf("https://vimeo.com/76979871"))
        assertNull(PageVideoResolver.siteOf("https://vimeo.com/watch"))
    }

    @Test
    fun dailymotionSacaElMasterYExplicaLosErrores() {
        val json = """{"title":"Un video","qualities":{"auto":[{"type":"application\/x-mpegURL","url":"https:\/\/cdn.dm\/v.m3u8?sec=1&x=2"}]}}"""
        assertEquals("https://cdn.dm/v.m3u8?sec=1&x=2", DailymotionResolver.extract(json))
        val error = runCatching { DailymotionResolver.extract("""{"error":{"code":"404","message":"Can't find object video"}}""") }
        assertTrue(error.exceptionOrNull()?.message.orEmpty().contains("Dailymotion"))
    }

    @Test
    fun vimeoPrefiereElMp4YAvisaElDrm() {
        val conMp4 = """{"request":{"files":{"progressive":[{"url":"https://v/360.mp4","quality":"360p"},{"url":"https://v/720.mp4","quality":"720p"}],"hls":{"default_cdn":"a","cdns":{"a":{"url":"https://v/m.m3u8"}}}}}}"""
        assertEquals("https://v/720.mp4", VimeoResolver.extract(conMp4))
        val soloHls = """{"request":{"files":{"progressive":[],"hls":{"default_cdn":"b","cdns":{"a":{"url":"https://a/m.m3u8"},"b":{"url":"https://b/m.m3u8"}}}}}}"""
        assertEquals("https://b/m.m3u8", VimeoResolver.extract(soloHls))
        val drm = """{"request":{"files":{"hls":{"default_cdn":"a","cdns":{"a":{"url":"https://v/x/playlist/drm/cenc/m.m3u8"}}}}}}"""
        assertTrue(runCatching { VimeoResolver.extract(drm) }.exceptionOrNull()?.message.orEmpty().contains("DRM"))
    }

    @Test
    fun losErroresSeExplicanEnCastellano() {
        assertTrue(PageVideoResolver.explain(Site.YOUTUBE, java.io.IOException("timeout")).contains("conectar"))
        assertTrue(PageVideoResolver.explain(Site.VK, IllegalStateException("?")).contains("actualizar la app"))
    }

    @Test
    fun aceptaEsquemaEnMayusculasYCaracteresNoEscapadosEnQuery() {
        assertEquals("jNQXAC9IVRw", PageVideoResolver.youtubeId("HTTPS://WWW.YOUTUBE.COM/watch?v=jNQXAC9IVRw&x=1|2&y=[3]^{4}"))
        assertEquals("x8abcd1", PageVideoResolver.dailymotionId("https://www.dailymotion.com/video/x8abcd1?tag={a}|[b]^1"))
        val encodedReferer = VimeoResolver.safeReferer("https://sitio.example.com/película/año?q=hola mundo")
        assertTrue("Referer debe ser ASCII válido: $encodedReferer", encodedReferer.all { it.code in 0x20..0x7E })
        assertEquals("https://vimeo.com/", VimeoResolver.safeReferer("https://player.vimeo.com/video/123"))
    }

    @Test
    fun claveDeVimeoNoListado() {
        assertEquals("abcdef0123", PageVideoResolver.vimeoHash("https://vimeo.com/76979871/abcdef0123"))
        assertEquals("abcdef0123", PageVideoResolver.vimeoHash("https://player.vimeo.com/video/76979871?h=abcdef0123"))
        assertNull(PageVideoResolver.vimeoHash("https://vimeo.com/76979871"))
        assertNull(PageVideoResolver.vimeoHash("https://vimeo.com/channels/staffpicks/76979871"))
    }

    @Test
    fun elNumeroDeUnaColeccionDeVimeoNoEsUnVideo() {
        for (kind in listOf("showcase", "album", "event", "groups")) {
            assertNull(kind, PageVideoResolver.vimeoId("https://vimeo.com/$kind/1234567"))
        }
        assertEquals("76979871", PageVideoResolver.vimeoId("https://vimeo.com/showcase/1234567/video/76979871"))
    }
}
