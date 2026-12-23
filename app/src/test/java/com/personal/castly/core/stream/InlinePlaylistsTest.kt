package com.personal.castly.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Playlists que la página arma en memoria y el celular guarda con una dirección propia. */
class InlinePlaylistsTest {

    private fun media(segment: String) = "\uFEFF#EXTM3U\n#EXTINF:4,\n$segment\n#EXT-X-ENDLIST"

    @Test
    fun `se guarda y se lee con cualquiera de los clientes`() {
        val url = InlinePlaylists.register(media("https://cdn.example.com/s0.ts"))!!
        assertTrue(InlinePlaylists.isInline(url))
        for (publicOnly in listOf(true, false)) {
            val text = UpstreamClient(publicOnly = publicOnly).fetchText(url, mapOf("Referer" to "https://sitio.example/"))
            assertEquals("https://cdn.example.com/s0.ts", HlsPlaylist.parseMedia(text.body, text.finalUrl).segments.single().url)
        }
    }

    @Test
    fun `lo que no se puede bajar desde el celular se rechaza`() {
        assertNull(InlinePlaylists.register(media("s0.ts")))
        assertNull(InlinePlaylists.register(media("blob:https://sitio.example/1")))
        assertNull(InlinePlaylists.register("<html></html>"))
        assertThrows(IOException::class.java) {
            UpstreamClient().fetchText("https://playlist.castly.invalid/otro.m3u8", emptyMap())
        }
    }

    /** S-2: una página no puede usar un playlist propio para que el celular lea la red local. */
    @Test
    fun `los segmentos de la red local se siguen rechazando`() {
        val url = InlinePlaylists.register(media("http://127.0.0.1:9/router"))!!
        val client = UpstreamClient(publicOnly = true)
        val segment = HlsPlaylist.parseMedia(client.fetchText(url, emptyMap()).body, url).segments.single().url
        assertThrows(IOException::class.java) { client.fetchBytes(segment, emptyMap()) }
    }
}
