package com.personal.castly.core.stream

import com.personal.castly.core.stream.lab.FixtureServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Las rutas relativas de un playlist se resuelven contra la URL a la que redirigió, como en el navegador. */
class PlaylistRedirectTest {

    private val root: File = Files.createTempDirectory("redirect").toFile()
    private val cdn = FixtureServer(root)
    private val streamer = HlsStreamer(UpstreamClient())

    @After
    fun tearDown() {
        cdn.close()
        root.deleteRecursively()
    }

    private fun playlist(text: String) =
        FixtureServer.Response(200, text.trimIndent().toByteArray(), "application/vnd.apple.mpegurl")

    private fun redirect(to: String) = FixtureServer.Response(302, ByteArray(0), location = to)

    /** AngulismoTV (ESPN): global/espn/index.m3u8 redirige a espn/index.m3u8, que lista "tracks-v1a1/mono.m3u8". */
    @Test
    fun masterBehindARedirect() {
        cdn.override = { path ->
            when (path) {
                "global/espn/index.m3u8" -> redirect("/espn/index.m3u8?token=abc")
                "espn/index.m3u8" -> playlist(
                    """
                    #EXTM3U
                    #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
                    tracks-v1a1/mono.m3u8
                    """
                )
                "espn/tracks-v1a1/mono.m3u8" -> playlist(
                    """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:6
                    #EXT-X-MEDIA-SEQUENCE:100
                    #EXTINF:6.0,
                    seg-100.ts
                    """
                )
                else -> null
            }
        }
        val prepared = streamer.prepare("${cdn.baseUrl}global/espn/index.m3u8?token=abc", emptyMap())
        assertEquals("${cdn.baseUrl}espn/tracks-v1a1/mono.m3u8", prepared.mediaPlaylistUrl)
        assertEquals("${cdn.baseUrl}espn/tracks-v1a1/seg-100.ts", prepared.playlist.segments.single().url)
        assertEquals(listOf("global/espn/index.m3u8", "espn/index.m3u8", "espn/tracks-v1a1/mono.m3u8"), cdn.requests)
    }

    /** El playlist de un vivo redirige a otro servidor: los segmentos están en ese servidor. */
    @Test
    fun mediaPlaylistBehindARedirect() {
        cdn.override = { path ->
            when (path) {
                "canal.m3u8" -> redirect("/servidor2/vivo/index.m3u8")
                "servidor2/vivo/index.m3u8" -> playlist(
                    """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:4
                    #EXTINF:4.0,
                    s1.ts
                    #EXTINF:4.0,
                    ../claves/s2.ts
                    """
                )
                else -> null
            }
        }
        val prepared = streamer.prepare("${cdn.baseUrl}canal.m3u8", emptyMap())
        assertEquals(
            listOf("${cdn.baseUrl}servidor2/vivo/s1.ts", "${cdn.baseUrl}servidor2/claves/s2.ts"),
            prepared.playlist.segments.map { it.url }
        )
        // Las recargas del vivo vuelven a la URL original: la redirección puede traer un token nuevo
        assertEquals("${cdn.baseUrl}canal.m3u8", prepared.mediaPlaylistUrl)
    }
}
