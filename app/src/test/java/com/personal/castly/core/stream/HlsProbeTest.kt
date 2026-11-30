package com.personal.castly.core.stream

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * URLs sin extensión (el src de un <video> que pasa por un PHP): antes de castear hay que saber si
 * son un playlist HLS o un archivo. Caso real: pelisserieshoy "Player+" pone en el <video>
 * /p.php?v=…, que redirige (solo con Referer) a un MP4 de MediaFire con extensión .bin.
 */
class HlsProbeTest {

    private class Reply(val status: Int, val contentType: String? = null, val body: ByteArray = ByteArray(0), val location: String? = null)

    private val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nseg0.ts\n#EXT-X-ENDLIST\n".toByteArray()
    private val mp4 = byteArrayOf(0, 0, 0, 0x20) + "ftypmp42".toByteArray() + ByteArray(4096)
    private val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), '\n'.code.toByte())

    private val routes = mapOf(
        "/p.php" to Reply(302, location = "/pelicula.bin"),
        "/pelicula.bin" to Reply(200, "video/mp4", mp4),
        "/hls.php" to Reply(302, location = "/master.txt"),
        "/master.txt" to Reply(200, "text/plain", playlist),
        "/mpegurl" to Reply(200, "application/vnd.apple.mpegurl", playlist),
        "/bom" to Reply(200, "application/octet-stream", bom + playlist)
    )

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val base = "http://127.0.0.1:${server.localPort}"
    private val headers = mapOf("Referer" to "https://player.example/f/tt1")

    @Before
    fun setUp() {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val path = reader.readLine().orEmpty().split(' ').getOrElse(1) { "/" }.substringBefore('?')
                        val lines = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                        // Como p.php: sin Referer no entrega nada
                        val reply = if (lines.none { it.startsWith("Referer:", ignoreCase = true) }) Reply(403)
                            else routes[path] ?: Reply(404)
                        val head = listOfNotNull(
                            "HTTP/1.1 ${reply.status} X",
                            reply.contentType?.let { "Content-Type: $it" },
                            reply.location?.let { "Location: $it" },
                            "Content-Length: ${reply.body.size}",
                            "Connection: close", "", ""
                        ).joinToString("\r\n")
                        runCatching { s.getOutputStream().apply { write(head.toByteArray()); write(reply.body); flush() } }
                    }
                }
            }
        }
        MediaStreamServer.start(UpstreamClient())
    }

    @After
    fun tearDown() {
        server.close()
        MediaStreamServer.stop()
    }

    @Test
    fun phpRedirectingToMp4IsNotHls() = assertFalse(MediaStreamServer.isHlsPlaylist("$base/p.php?v=abc", headers))

    @Test
    fun phpRedirectingToDisguisedPlaylistIsHls() = assertTrue(MediaStreamServer.isHlsPlaylist("$base/hls.php?u=x", headers))

    @Test
    fun mpegurlContentTypeIsHls() = assertTrue(MediaStreamServer.isHlsPlaylist("$base/mpegurl", headers))

    @Test
    fun playlistWithBomIsHls() = assertTrue(MediaStreamServer.isHlsPlaylist("$base/bom", headers))

    @Test(expected = IOException::class)
    fun upstreamErrorIsReported() {
        MediaStreamServer.isHlsPlaylist("$base/p.php?v=abc", emptyMap())
    }
}
