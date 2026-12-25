package com.personal.castly.core.stream

import com.personal.castly.cast.WebReceiverController
import com.personal.castly.core.stream.WebReceiverJson.bool
import com.personal.castly.core.stream.WebReceiverJson.str
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class WebReceiverServerIntegrationTest {

    private var port: Int = 0

    @Before
    fun setUp() {
        WebReceiverHub.onServerStopped()
        MediaStreamServer.allowedClient = null
        MediaStreamServer.assetProvider = { name ->
            when (name) {
                "index.html" -> "<!doctype html><html><body>Castly Web</body></html>".toByteArray(Charsets.UTF_8)
                "style.css" -> "body { background: #000; }".toByteArray(Charsets.UTF_8)
                "receiver.js" -> "console.log('ok');".toByteArray(Charsets.UTF_8)
                "mpegts.js" -> "window.mpegts={isSupported:function(){return true;}};".toByteArray(Charsets.UTF_8)
                else -> null
            }
        }
        port = MediaStreamServer.start(UpstreamClient())
    }

    @After
    fun tearDown() {
        WebReceiverHub.onAutoIdle = null
        WebReceiverHub.onServerStopped()
        MediaStreamServer.allowedClient = null
        MediaStreamServer.assetProvider = null
        MediaStreamServer.stop()
    }

    @Test
    fun `flujo HTTP completo pairing poll state WebVTT S-1 payload-413 y disconnect`() {
        // 1. Con vinculación cerrada nadie puede pedir / ni assets
        assertEquals(403, rawHttp("GET", "/").code)
        assertEquals(403, rawHttp("GET", "/tv/assets/receiver.js").code)

        // 2. Se abre la vinculación en el servidor
        val pairing = WebReceiverHub.openPairing("127.0.0.1", port)
        val indexResp = rawHttp("GET", "/")
        assertEquals(200, indexResp.code)
        assertTrue(indexResp.headers["content-type"].orEmpty().startsWith("text/html"))
        assertTrue(indexResp.bodyText.contains("Castly Web"))

        val mpegtsResp = rawHttp("GET", "/tv/assets/mpegts.js")
        assertEquals(200, mpegtsResp.code)
        assertTrue(mpegtsResp.headers["content-type"].orEmpty().startsWith("application/javascript"))

        // Ruta fuera de allowlist -> 404
        assertEquals(404, rawHttp("GET", "/tv/assets/secret.txt").code)

        // S-1 intacto: aunque el pairing esté abierto, otra IP LAN sigue sin acceso al media server
        val progSession = MediaStreamServer.prepareProgressive("https://cdn.example.com/v.mp4", emptyMap())
        val tracked = MediaStreamServer.withSubtitles(
            progSession,
            Subtitles.Track(listOf(Subtitles.Cue(1_000L, 2_500L, "Hola Web")), "test", "es")
        )
        assertFalse(MediaStreamServer.isAllowed("192.168.0.77"))

        // Body > 16 KB en POST /tv/pair -> 413
        val oversized = "{\"pin\":\"" + "a".repeat(20_000) + "\"}"
        assertEquals(413, rawHttp("POST", "/tv/pair", body = oversized).code)

        // PIN incorrecto -> 401
        val wrongPin = if (pairing.pin == "1111") "2222" else "1111"
        val badPair = rawHttp("POST", "/tv/pair", body = """{"pin":"$wrongPin"}""")
        assertEquals(401, badPair.code)

        // PIN correcto -> 200 con clientToken y cierre automático de ventana
        val okPair = rawHttp(
            "POST",
            "/tv/pair",
            headers = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0) Chrome/130.0.0.0"),
            body = """{"pin":"${pairing.pin}"}"""
        )
        assertEquals(200, okPair.code)
        val okJson = WebReceiverJson.parseObject(okPair.bodyText)
        assertEquals(true, okJson.bool("ok"))
        assertEquals("Chrome · Windows", okJson.str("deviceName"))
        val token = okJson.str("token")
        assertNotNull(token)
        assertFalse(WebReceiverHub.isPairingOpen())
        assertEquals(403, rawHttp("POST", "/tv/pair", body = """{"pin":"${pairing.pin}"}""").code)

        // 3. Long-poll despierta al instante al encolar Load desde Castly
        val pool = Executors.newSingleThreadExecutor()
        try {
            val pollFuture = pool.submit<HttpResp> {
                rawHttp("GET", "/tv/poll?since=0", headers = mapOf("X-Castly-Token" to token!!))
            }
            Thread.sleep(80)
            WebReceiverHub.enqueue(
                WebReceiverCommand.Load(
                    url = "/${tracked.id}/video.mp4",
                    trackUri = "http://127.0.0.1:$port/${tracked.id}/video.mp4",
                    title = "Video Demo",
                    mimeType = "video/mp4",
                    mode = "native",
                    seekable = true,
                    durationMs = 60_000L,
                    startOffsetMs = 0L,
                    subtitlesUrl = "/${tracked.id}/sub.vtt",
                    isScreenMirror = false
                )
            )
            val pollResp = pollFuture.get(3, TimeUnit.SECONDS)
            assertEquals(200, pollResp.code)
            assertTrue(pollResp.bodyText.contains("Video Demo"))
            assertEquals(pollResp.bodyBytes.size.toString(), pollResp.headers["content-length"])
        } finally {
            pool.shutdownNow()
        }

        // 4. Telemetría POST /tv/state visible vía WebReceiverController
        val stateResp = rawHttp(
            "POST",
            "/tv/state",
            headers = mapOf("X-Castly-Token" to token!!),
            body = """{"state":"PLAYING","status":"OK","positionMs":12500,"durationMs":60000,"volume":65,"muted":false,"trackUri":"http://127.0.0.1:$port/${tracked.id}/video.mp4","mse":true}"""
        )
        assertEquals(200, stateResp.code)
        assertFalse(stateResp.headers.containsKey("access-control-allow-origin"))
        assertEquals("PLAYING", WebReceiverController.getTransportInfo()?.state)
        assertEquals(12_500L, WebReceiverController.getPositionInfo()?.positionMs)
        assertEquals(65, WebReceiverController.getVolume())
        assertEquals(false, WebReceiverController.getMute())

        // 5. Subtítulos WebVTT /<id>/sub.vtt
        val vttResp = rawHttp("GET", "/${tracked.id}/sub.vtt")
        assertEquals(200, vttResp.code)
        assertEquals("*", vttResp.headers["access-control-allow-origin"])
        assertEquals("text/vtt; charset=utf-8", vttResp.headers["content-type"])
        assertTrue(vttResp.bodyText.startsWith("WEBVTT"))
        assertTrue(vttResp.bodyText.contains("00:00:01.000 --> 00:00:02.500"))
        assertTrue(vttResp.bodyText.contains("Hola Web"))

        // S-1 en serio: con el receptor web activo entra cualquier IP, pero el video sigue siendo solo del TV
        val realAddress = MediaStreamServer.remoteAddressOf
        MediaStreamServer.remoteAddressOf = { InetAddress.getByName("203.0.113.7") }
        try {
            assertEquals(403, rawHttp("GET", "/${tracked.id}/video.mp4").code)
            assertEquals(403, rawHttp("GET", "/${tracked.id}/sub.vtt").code)
        } finally {
            MediaStreamServer.remoteAddressOf = realAddress
        }

        // 6. Disconnect cierra la sesión y el siguiente poll devuelve 401
        val discResp = rawHttp("POST", "/tv/disconnect?token=$token", body = "")
        assertEquals(200, discResp.code)
        assertEquals(401, rawHttp("GET", "/tv/poll?since=1", headers = mapOf("X-Castly-Token" to token)).code)
    }

    @Test
    fun `proxy HLS nativo sirve master media y segmentos con Range respetando S-1`() {
        val seg0 = ByteArray(376) { i -> if (i % 188 == 0) 0x47.toByte() else (i and 0x7F).toByte() }
        val seg1 = ByteArray(376) { i -> if (i % 188 == 0) 0x47.toByte() else ((i + 33) and 0x7F).toByte() }
        val playlistBody = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:4
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:4.0,
            seg0.ts
            #EXTINF:4.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent() + "\n"
        val lastReferer = AtomicReference<String?>(null)
        val upstream = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val serverThread = thread(isDaemon = true, name = "test-hls-upstream") {
            while (!upstream.isClosed) {
                val sock = runCatching { upstream.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use { s ->
                        val reader = BufferedInputStream(s.getInputStream())
                        val reqLine = readAsciiLine(reader) ?: return@use
                        val reqPath = reqLine.split(' ').getOrNull(1).orEmpty()
                        while (true) {
                            val h = readAsciiLine(reader) ?: break
                            if (h.isEmpty()) break
                            if (h.startsWith("Referer:", ignoreCase = true)) {
                                lastReferer.set(h.substringAfter(':').trim())
                            }
                        }
                        val (mime, body) = when (reqPath) {
                            "/video.m3u8" -> "application/vnd.apple.mpegurl" to playlistBody.toByteArray(Charsets.UTF_8)
                            "/seg0.ts" -> "video/mp2t" to seg0
                            "/seg1.ts" -> "video/mp2t" to seg1
                            else -> "text/plain" to ByteArray(0)
                        }
                        val status = if (body.isEmpty()) "404 Not Found" else "200 OK"
                        val head = "HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().apply {
                            write(head.toByteArray(Charsets.ISO_8859_1))
                            write(body)
                            flush()
                        }
                    }
                }
            }
        }
        try {
            val baseSession = MediaStreamServer.prepareHls(
                sourceUrl = "http://127.0.0.1:${upstream.localPort}/video.m3u8",
                headers = mapOf("Referer" to "https://origen.test/")
            )
            val hlsSession = MediaStreamServer.seekHls(baseSession, 4.5)
            val playlistPath = MediaStreamServer.hlsPlaylistUrlFor(hlsSession)!!
            assertEquals("/${hlsSession.id}/playlist.m3u8", playlistPath)

            // S-1: otro TV permitido, web receiver desconectado -> IP LAN ajena rechazada
            MediaStreamServer.allowedClient = "192.168.0.99"
            assertFalse(MediaStreamServer.isAllowed("192.168.0.77"))
            assertTrue(MediaStreamServer.isAllowed("192.168.0.99"))

            // Emparejar web receiver Safari (nativeHls = true, mse = false)
            val pairing = WebReceiverHub.openPairing("127.0.0.1", port)
            val pairResp = rawHttp(
                "POST",
                "/tv/pair",
                headers = mapOf("User-Agent" to "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0) Safari/604.1"),
                body = """{"pin":"${pairing.pin}"}"""
            )
            assertEquals(200, pairResp.code)
            val token = WebReceiverJson.parseObject(pairResp.bodyText).str("token")!!

            val stateResp = rawHttp(
                "POST",
                "/tv/state",
                headers = mapOf("X-Castly-Token" to token),
                body = """{"state":"STOPPED","status":"OK","mse":false,"nativeHls":true}"""
            )
            assertEquals(200, stateResp.code)
            assertEquals(true, WebReceiverHub.state.value.connected?.nativeHlsSupported)

            val optionsResp = rawHttp("OPTIONS", playlistPath)
            assertEquals(204, optionsResp.code)
            assertEquals("*", optionsResp.headers["access-control-allow-origin"])
            assertTrue(optionsResp.headers["access-control-allow-methods"].orEmpty().contains("GET"))
            assertTrue(optionsResp.headers["access-control-allow-headers"].orEmpty().contains("Range"))

            val master = rawHttp("GET", playlistPath)
            assertEquals(200, master.code)
            assertEquals("*", master.headers["access-control-allow-origin"])
            assertTrue(master.headers["content-type"].orEmpty().startsWith("application/vnd.apple.mpegurl"))
            assertTrue(master.bodyText.contains("video.m3u8"))

            val media = rawHttp("GET", "/${hlsSession.id}/video.m3u8")
            assertEquals(200, media.code)
            assertEquals("*", media.headers["access-control-allow-origin"])
            assertTrue(media.headers["content-type"].orEmpty().startsWith("application/vnd.apple.mpegurl"))
            assertTrue(media.bodyText.contains("seg_1.ts"))
            assertFalse(media.bodyText.contains("seg_0.ts"))
            assertTrue(media.bodyText.contains("#EXT-X-ENDLIST"))

            val seg = rawHttp("GET", "/${hlsSession.id}/seg_1.ts")
            assertEquals(200, seg.code)
            assertEquals("*", seg.headers["access-control-allow-origin"])
            assertEquals("video/mp2t", seg.headers["content-type"])
            assertTrue(seg.bodyBytes.contentEquals(seg1))
            assertEquals("https://origen.test/", lastReferer.get())

            val ranged = rawHttp(
                "GET",
                "/${hlsSession.id}/seg_1.ts",
                headers = mapOf("Range" to "bytes=2-9")
            )
            assertEquals(206, ranged.code)
            assertEquals("bytes 2-9/${seg1.size}", ranged.headers["content-range"])
            assertTrue(ranged.bodyBytes.contentEquals(seg1.copyOfRange(2, 10)))
        } finally {
            runCatching { upstream.close() }
            serverThread.interrupt()
        }
    }

    private data class HttpResp(val code: Int, val headers: Map<String, String>, val bodyBytes: ByteArray) {
        val bodyText: String get() = String(bodyBytes, Charsets.UTF_8)
    }

    private fun rawHttp(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): HttpResp {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            val req = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                for ((k, v) in headers) append("$k: $v\r\n")
                if (method == "POST") {
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    append("Content-Type: application/json; charset=utf-8\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
            out.flush()

            val input = BufferedInputStream(s.getInputStream())
            val statusLine = readAsciiLine(input) ?: error("Sin status line HTTP")
            val code = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: error("Status inválido: $statusLine")
            val respHeaders = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    respHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val contentLength = respHeaders["content-length"]?.toIntOrNull()
            val outBytes = ByteArrayOutputStream()
            if (contentLength != null) {
                val buf = ByteArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = input.read(buf, readTotal, contentLength - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                outBytes.write(buf, 0, readTotal)
            } else {
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    outBytes.write(buf, 0, n)
                }
            }
            return HttpResp(code, respHeaders, outBytes.toByteArray())
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }
}
